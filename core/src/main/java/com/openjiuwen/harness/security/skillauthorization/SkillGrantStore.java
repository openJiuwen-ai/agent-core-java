/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, in-process store of skill grants, keyed by {@code (session_id, agent_scope_id, skill_name)}.
 *
 * <p>The store holds three things: the grants, the root-skill execution window of each scope, and the scopes whose
 * overlay was invalidated. The execution window is kept apart from the grants on purpose: a skill that was loaded
 * without a grant still runs under the base permission engine. Grants live in the process only; they are all lost
 * on restart unless the host installs a persistent subclass through
 * {@link SkillGrantStores#set(SkillGrantStore)}.</p>
 *
 * <p>Deleted sessions leave a tombstone in a fixed-memory filter. The filter may refuse a session that was never
 * deleted, but never admits a deleted one, so an in-flight call cannot rebuild authorization for a deleted session
 * id.</p>
 *
 * <p>Mirrors {@code SkillGrantStore} in {@code openjiuwen/harness/security/skill_authorization/grant_store.py}.</p>
 *
 * @since 2026-12-26
 */
public class SkillGrantStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillGrantStore.class);

    private static final int RETIRED_SESSION_FILTER_BYTES = 1024 * 1024;
    private static final int RETIRED_SESSION_HASH_COUNT = 7;

    /**
     * Guards every field below; reentrant because public methods call each other.
     */
    protected final ReentrantLock lock = new ReentrantLock();

    /**
     * Grants per scope, in insertion order.
     */
    protected final Map<ScopeKey, Map<String, SkillGrant>> grants = new LinkedHashMap<>();

    /**
     * Root skill currently executing in each scope.
     */
    protected final Map<ScopeKey, String> skillExecutions = new LinkedHashMap<>();

    /**
     * Scopes whose active overlay was switched off by a failed retirement.
     */
    protected final Set<ScopeKey> invalidatedScopes = new LinkedHashSet<>();

    /**
     * Deleted sessions.
     */
    protected SessionTombstones retiredSessions = new RetiredSessionFilter();

    /**
     * Authorization scope: one agent scope inside one session. The main agent uses {@code main}.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     */
    public record ScopeKey(String sessionId, String agentScopeId) {
    }

    /**
     * Session tombstones. A persistent store may replace the default filter with an exact set.
     */
    protected interface SessionTombstones {
        /**
         * Records a permanently deleted session.
         *
         * @param sessionId session id
         */
        void add(String sessionId);

        /**
         * Returns {@code true} when the session may have been deleted.
         *
         * @param sessionId session id
         * @return {@code true} when the session may have been deleted
         */
        boolean contains(String sessionId);

        /**
         * Returns bytes the tombstones hold, for runtime observation.
         *
         * @return bytes the tombstones hold, for runtime observation
         */
        long memoryBytes();
    }

    /**
     * Fixed-memory Bloom filter of deleted sessions: false positives are allowed, false negatives are not.
     */
    protected static final class RetiredSessionFilter implements SessionTombstones {
        private final byte[] bits = new byte[RETIRED_SESSION_FILTER_BYTES];

        @Override
        public void add(String sessionId) {
            for (long index : indexes(sessionId)) {
                bits[(int) (index / 8)] |= (byte) (1 << (index % 8));
            }
        }

        @Override
        public boolean contains(String sessionId) {
            for (long index : indexes(sessionId)) {
                if ((bits[(int) (index / 8)] & (1 << (index % 8))) == 0) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public long memoryBytes() {
            return bits.length;
        }

        private static long[] indexes(String sessionId) {
            long bitCount = (long) RETIRED_SESSION_FILTER_BYTES * 8;
            long[] indexes = new long[RETIRED_SESSION_HASH_COUNT];
            byte[] digest = sha256(sessionId.getBytes(StandardCharsets.UTF_8));
            for (int hash = 0; hash < RETIRED_SESSION_HASH_COUNT; hash++) {
                int offset = hash * 4;
                long value = ((digest[offset] & 0xffL) << 24) | ((digest[offset + 1] & 0xffL) << 16)
                        | ((digest[offset + 2] & 0xffL) << 8) | (digest[offset + 3] & 0xffL);
                indexes[hash] = value % bitCount;
            }
            return indexes;
        }

        private static byte[] sha256(byte[] content) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(content);
            } catch (NoSuchAlgorithmException error) {
                throw new IllegalStateException("SHA-256 is not available", error);
            }
        }
    }

    /**
     * Returns the authorization revocation generation; a shared store overrides this with a persisted one.
     *
     * @return the authorization revocation generation; a shared store overrides this with a persisted one
     */
    public long authorizationGeneration() {
        return SkillGrantStores.globalAuthorizationGeneration();
    }

    /**
     * A store that keeps its state per session reads the generation of that session.
     *
     * @param sessionId session the generation is read for, or {@code null} when the caller has none
     * @return the authorization revocation generation the session sees
     */
    public long authorizationGeneration(String sessionId) {
        return authorizationGeneration();
    }

    /**
     * Returns bytes held by the session tombstones.
     *
     * @return bytes held by the session tombstones
     */
    public long retiredSessionMemoryBytes() {
        lock.lock();
        try {
            return retiredSessions.memoryBytes();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks that the root skill of a scope loaded, which opens the permission window for tool calls in that scope.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param skillName name of the root skill
     * @throws IllegalArgumentException when a key part is blank
     * @throws IllegalStateException when the session was permanently deleted
     */
    public void enterSkillExecution(String sessionId, String agentScopeId, String skillName) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        String name = skillName == null ? "" : skillName.strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("skill_name 不能为空");
        }
        lock.lock();
        try {
            if (retiredSessions.contains(key.sessionId())) {
                throw new IllegalStateException("session 已永久删除，不能进入 Skill 执行窗口: session_id="
                        + SkillJson.pythonRepr(key.sessionId()));
            }
            skillExecutions.put(key, name);
        } finally {
            lock.unlock();
        }
        LOGGER.info("[skill_authorization] skill_execution.enter session={} scope={} skill={}", key.sessionId(),
                key.agentScopeId(), name);
    }

    /**
     * Closes the root skill execution window of a scope.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     */
    public void exitSkillExecution(String sessionId, String agentScopeId) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        String name;
        lock.lock();
        try {
            name = skillExecutions.remove(key);
        } finally {
            lock.unlock();
        }
        if (name != null && !name.isEmpty()) {
            LOGGER.info("[skill_authorization] skill_execution.exit session={} scope={} skill={}", key.sessionId(),
                    key.agentScopeId(), name);
        }
    }

    /**
     * Reads the root skill executing in a scope.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @return the skill name, or {@code null} when no window is open
     */
    public String getActiveSkillExecution(String sessionId, String agentScopeId) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        lock.lock();
        try {
            return skillExecutions.get(key);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes a {@link GrantStatus#PENDING_ACTIVATION} grant after the user approved a skill. Approving the same
     * skill again replaces the pending candidate.
     *
     * @param scope session and agent scope that own the grant
     * @param manifest manifest the user approved
     * @param decision scope of the approval
     * @param approvalToolCallId tool call that carried the approval, or {@code null}
     * @param authorizationGeneration generation observed when the approval started, or {@code null} to skip the
     *        check; a late answer to an approval that was revoked in the meantime is refused
     * @return a copy of the stored grant
     * @throws IllegalArgumentException when the manifest cannot be authorized or has no {@code SKILL.md} digest
     * @throws IllegalStateException when the authorization generation changed or the session was deleted
     */
    public SkillGrant createPendingGrant(ScopeKey scope, SkillManifest manifest, GrantDecision decision,
            String approvalToolCallId, Long authorizationGeneration) {
        if (!manifest.isAuthorizable()) {
            throw new IllegalArgumentException("不可授权的 SkillManifest 不能创建 Grant: skill="
                    + SkillJson.pythonRepr(manifest.skillName()) + " errors="
                    + SkillJson.pythonRepr(manifest.errors()));
        }
        if (manifest.skillMdHash().isEmpty()) {
            throw new IllegalArgumentException("SKILL.md 摘要缺失，不能创建 Grant: skill="
                    + SkillJson.pythonRepr(manifest.skillName()));
        }
        SkillGrant grant = new SkillGrant(manifest.skillName(), manifest.source(), manifest.version(),
                manifest.permissionsHash(), manifest.skillMdHash(), manifest.overlay(), decision,
                GrantStatus.PENDING_ACTIVATION, approvalToolCallId);
        ScopeKey key = normalizeScope(scope.sessionId(), scope.agentScopeId());
        lock.lock();
        try {
            if (authorizationGeneration != null && authorizationGeneration.longValue() != authorizationGeneration()) {
                throw new IllegalStateException("Skill authorization changed while approval was pending");
            }
            if (retiredSessions.contains(key.sessionId())) {
                throw new IllegalStateException("session 已永久删除，不能创建 Grant: session_id="
                        + SkillJson.pythonRepr(key.sessionId()));
            }
            grants.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).put(manifest.skillName(), grant);
        } finally {
            lock.unlock();
        }
        LOGGER.info("[skill_authorization] grant.pending_created session={} scope={} skill={} decision={} "
                + "permissions_hash={} tool_call_id={}", key.sessionId(), key.agentScopeId(), manifest.skillName(),
                decision.value(), manifest.permissionsHash(), approvalToolCallId);
        return grant.copy();
    }

    /**
     * Activates the pending grant of a skill once its body loaded, and retires the grant that was active before.
     *
     * <p>The grant activates only when the manifest identity matches the one approved and, when the approval
     * recorded a tool call id, when the same tool call id is presented. Otherwise the candidate is dropped and
     * an empty result is returned; the caller switches the scope off. A grant with a {@code local} decision is
     * deleted
     * when superseded; one with a {@code session} decision becomes {@link GrantStatus#APPROVED_INACTIVE}.</p>
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param skillName name of the skill
     * @param manifest manifest re-read after the body loaded
     * @param approvalToolCallId tool call that loads the body, or {@code null}
     * @return a copy of the activated grant, or an empty optional when nothing activated
     */
    public Optional<SkillGrant> activatePending(String sessionId, String agentScopeId, String skillName,
            SkillManifest manifest, String approvalToolCallId) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        String name = skillName == null ? "" : skillName.strip();
        lock.lock();
        try {
            Map<String, SkillGrant> scopeGrants = grants.get(key);
            if (scopeGrants == null || scopeGrants.isEmpty()) {
                return Optional.empty();
            }
            SkillGrant candidate = scopeGrants.get(name);
            if (candidate == null || candidate.getStatus() != GrantStatus.PENDING_ACTIVATION) {
                return Optional.empty();
            }
            boolean isMatched = candidate.matchesIdentity(manifest);
            if (isMatched && candidate.getApprovalToolCallId() != null
                    && !candidate.getApprovalToolCallId().isEmpty()) {
                isMatched = approvalToolCallId != null
                        && candidate.getApprovalToolCallId().equals(approvalToolCallId);
            }
            if (!isMatched) {
                scopeGrants.remove(name);
                dropEmptyScope(key);
                LOGGER.warn("[skill_authorization] grant.activate_rejected session={} scope={} skill={} "
                        + "reason=identity_or_tool_call_mismatch", key.sessionId(), key.agentScopeId(), name);
                return Optional.empty();
            }

            for (Map.Entry<String, SkillGrant> other : new ArrayList<>(scopeGrants.entrySet())) {
                if (other.getKey().equals(name) || other.getValue().getStatus() != GrantStatus.ACTIVE) {
                    continue;
                }
                if (other.getValue().getDecision() == GrantDecision.SESSION) {
                    other.getValue().touch(GrantStatus.APPROVED_INACTIVE);
                    LOGGER.info("[skill_authorization] grant.active_superseded session={} scope={} skill={} "
                            + "action=to_approved_inactive", key.sessionId(), key.agentScopeId(), other.getKey());
                } else {
                    scopeGrants.remove(other.getKey());
                    LOGGER.info("[skill_authorization] grant.active_superseded session={} scope={} skill={} "
                            + "action=deleted", key.sessionId(), key.agentScopeId(), other.getKey());
                }
            }

            candidate.touch(GrantStatus.ACTIVE);
            invalidatedScopes.remove(key);
            LOGGER.info("[skill_authorization] grant.activated session={} scope={} skill={} decision={} "
                    + "permissions_hash={}", key.sessionId(), key.agentScopeId(), name,
                    candidate.getDecision().value(), candidate.getPermissionsHash());
            return Optional.of(candidate.copy());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reads one grant.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param skillName name of the skill
     * @return a copy of the grant, or an empty optional when the scope holds none for the skill
     */
    public Optional<SkillGrant> getGrant(String sessionId, String agentScopeId, String skillName) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        String name = skillName == null ? "" : skillName.strip();
        lock.lock();
        try {
            SkillGrant grant = grants.getOrDefault(key, Map.of()).get(name);
            return grant == null ? Optional.empty() : Optional.of(grant.copy());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reads the single active grant of a scope.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @return a copy of the active grant, or an empty optional when the scope has none or was switched off
     */
    public Optional<SkillGrant> getActive(String sessionId, String agentScopeId) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        lock.lock();
        try {
            if (invalidatedScopes.contains(key)) {
                return Optional.empty();
            }
            for (SkillGrant grant : grants.getOrDefault(key, Map.of()).values()) {
                if (grant.getStatus() == GrantStatus.ACTIVE) {
                    return Optional.of(grant.copy());
                }
            }
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Lists the grants of a session, or of one scope in it.
     *
     * @param sessionId session to list
     * @param agentScopeId agent scope to restrict to, or {@code null} for the whole session
     * @return copies of the grants
     * @throws IllegalArgumentException when the session id is blank
     */
    public List<SkillGrant> listGrants(String sessionId, String agentScopeId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        if (sid.isEmpty()) {
            throw new IllegalArgumentException("session_id 不能为空");
        }
        List<SkillGrant> result = new ArrayList<>();
        lock.lock();
        try {
            for (Map.Entry<ScopeKey, Map<String, SkillGrant>> entry : grants.entrySet()) {
                if (!entry.getKey().sessionId().equals(sid)) {
                    continue;
                }
                if (agentScopeId != null && !entry.getKey().agentScopeId().equals(agentScopeId.strip())) {
                    continue;
                }
                entry.getValue().values().forEach(grant -> result.add(grant.copy()));
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Switches the active overlay of a scope off at once. This is independent of the grant states.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param reason why the scope is switched off
     */
    public void invalidateScope(String sessionId, String agentScopeId, String reason) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        lock.lock();
        try {
            invalidatedScopes.add(key);
        } finally {
            lock.unlock();
        }
        LOGGER.warn("[skill_authorization] grant.scope_invalidated session={} scope={} reason={}",
                key.sessionId(), key.agentScopeId(), reason);
    }

    /**
     * Drops a pending candidate, for example because the body failed to load or the identity changed. An active
     * grant and an inactive approval are left untouched, so the previous overlay stays as it is.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param skillName name of the skill
     * @param reason why the candidate is dropped
     * @return {@code true} when a pending grant was removed
     */
    public boolean dropPending(String sessionId, String agentScopeId, String skillName, String reason) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        String name = skillName == null ? "" : skillName.strip();
        if (name.isEmpty()) {
            return false;
        }
        lock.lock();
        try {
            Map<String, SkillGrant> scopeGrants = grants.get(key);
            if (scopeGrants == null || scopeGrants.isEmpty()) {
                return false;
            }
            SkillGrant candidate = scopeGrants.get(name);
            if (candidate == null || candidate.getStatus() != GrantStatus.PENDING_ACTIVATION) {
                return false;
            }
            scopeGrants.remove(name);
            dropEmptyScope(key);
        } finally {
            lock.unlock();
        }
        LOGGER.info("[skill_authorization] grant.pending_dropped session={} scope={} skill={} reason={}",
                key.sessionId(), key.agentScopeId(), name, reason);
        return true;
    }

    /**
     * Retires grants at the end of their life: the skill completed, deactivated or the task was cancelled.
     *
     * <p>A {@code local} grant is deleted. A {@code session} grant becomes {@link GrantStatus#APPROVED_INACTIVE},
     * which keeps only the approval record. The scope is switched off first, whatever the grants say.</p>
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param skillName skill to restrict to, or {@code null} for the whole scope
     * @param reason why the grants are retired
     */
    public void revokeGrants(String sessionId, String agentScopeId, String skillName, String reason) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        String requested = skillName == null ? "" : skillName.strip();
        String target = requested.isEmpty() ? null : requested;
        lock.lock();
        try {
            invalidatedScopes.add(key);
            Map<String, SkillGrant> scopeGrants = grants.get(key);
            if (scopeGrants == null || scopeGrants.isEmpty()) {
                return;
            }
            for (Map.Entry<String, SkillGrant> entry : new ArrayList<>(scopeGrants.entrySet())) {
                if (target != null && !entry.getKey().equals(target)) {
                    continue;
                }
                SkillGrant grant = entry.getValue();
                if (grant.getDecision() == GrantDecision.SESSION) {
                    if (grant.getStatus() != GrantStatus.APPROVED_INACTIVE) {
                        grant.touch(GrantStatus.APPROVED_INACTIVE);
                        LOGGER.info("[skill_authorization] grant.revoked session={} scope={} skill={} reason={} "
                                + "action=to_approved_inactive", key.sessionId(), key.agentScopeId(),
                                entry.getKey(), reason);
                    }
                } else {
                    scopeGrants.remove(entry.getKey());
                    LOGGER.info("[skill_authorization] grant.revoked session={} scope={} skill={} reason={} "
                            + "action=deleted", key.sessionId(), key.agentScopeId(), entry.getKey(), reason);
                }
            }
            dropEmptyScope(key);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Permanently deletes a session: its grants and execution windows go, and a tombstone stops an in-flight call
     * from rebuilding authorization under the same id.
     *
     * @param sessionId session to delete
     * @throws IllegalArgumentException when the session id is blank
     */
    public void clearSession(String sessionId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        if (sid.isEmpty()) {
            throw new IllegalArgumentException("session_id 不能为空");
        }
        lock.lock();
        try {
            retiredSessions.add(sid);
            for (ScopeKey key : new ArrayList<>(grants.keySet())) {
                if (!key.sessionId().equals(sid)) {
                    continue;
                }
                int count = grants.remove(key).size();
                LOGGER.info("[skill_authorization] grant.session_cleared session={} scope={} grants={}", sid,
                        key.agentScopeId(), count);
            }
            skillExecutions.keySet().removeIf(key -> key.sessionId().equals(sid));
            invalidatedScopes.removeIf(key -> key.sessionId().equals(sid));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Deletes everything stored for one scope, used when a child agent is destroyed.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     */
    public void clearScope(String sessionId, String agentScopeId) {
        ScopeKey key = normalizeScope(sessionId, agentScopeId);
        Map<String, SkillGrant> removed;
        lock.lock();
        try {
            removed = grants.remove(key);
            skillExecutions.remove(key);
            invalidatedScopes.remove(key);
        } finally {
            lock.unlock();
        }
        if (removed != null && !removed.isEmpty()) {
            LOGGER.info("[skill_authorization] grant.scope_cleared session={} scope={} grants={}",
                    key.sessionId(), key.agentScopeId(), removed.size());
        }
    }

    /**
     * Deletes every grant, for example when the feature is switched off while running.
     */
    public void clearAll() {
        int total;
        lock.lock();
        try {
            total = grants.values().stream().mapToInt(Map::size).sum();
            grants.clear();
            skillExecutions.clear();
            invalidatedScopes.clear();
        } finally {
            lock.unlock();
        }
        LOGGER.info("[skill_authorization] grant.all_cleared grants={}", total);
    }

    /**
     * Returns whether the store holds any grant or execution window; a host checks this before swapping stores.
     *
     * @return whether the store holds any grant or execution window; a host checks this before swapping stores
     */
    public boolean hasRuntimeState() {
        lock.lock();
        try {
            return !grants.isEmpty() || !skillExecutions.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Normalizes and validates the two parts of a scope key.
     *
     * @param sessionId session id, stripped
     * @param agentScopeId agent scope id, stripped
     * @return the scope key
     * @throws IllegalArgumentException when either part is blank
     */
    protected ScopeKey normalizeScope(String sessionId, String agentScopeId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        String scope = agentScopeId == null ? "" : agentScopeId.strip();
        if (sid.isEmpty() || scope.isEmpty()) {
            throw new IllegalArgumentException("session_id 与 agent_scope_id 均不能为空: session_id="
                    + SkillJson.pythonRepr(sessionId) + " agent_scope_id=" + SkillJson.pythonRepr(agentScopeId));
        }
        return new ScopeKey(sid, scope);
    }

    /**
     * Removes the grant map of a scope once its last grant was removed.
     *
     * @param key scope to drop when empty
     */
    protected void dropEmptyScope(ScopeKey key) {
        Map<String, SkillGrant> scopeGrants = grants.get(key);
        if (scopeGrants != null && scopeGrants.isEmpty()) {
            grants.remove(key);
        }
    }

    /**
     * Returns an unmodifiable live view of the scopes; for store implementations and diagnostics only.
     *
     * @return an unmodifiable live view of the scopes; for store implementations and diagnostics only
     */
    protected Set<ScopeKey> scopes() {
        return new LinkedHashSet<>(grants.keySet());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.kvcache.KVCacheMetadata;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.kvcache.KVCacheChildSession;
import com.openjiuwen.harness.kvcache.KVCacheSubagentLifecycle;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Builds the per-turn product session a subagent instance runs on.
 *
 * <p>Mirrors the session creation block of {@code SubagentSessionManager.create} in
 * {@code openjiuwen/harness/subagent_runtime/session_manager.py}, including the affinity path:</p>
 *
 * <ul>
 *   <li>affinity wired ({@link KVCacheChildSession#buildChildSessionKwargs} present): the child
 *       shares the parent's KV cache runtime and points its lineage at the parent cache id, so
 *       model calls carry the affinity hint under the same scheduler;</li>
 *   <li>otherwise: a plain self-keyed session carrying the merged envs, with the parent's tenant
 *       context copied over (aligned with {@code TaskTool.buildSubSession}).</li>
 * </ul>
 *
 * @since 0.1.19
 */
public final class SubagentSessions {

    private SubagentSessions() {
    }

    /**
     * Builds the session used by one subagent turn.
     *
     * @param parentSession parent product session, may be {@code null}
     * @param subSessionId subagent session id
     * @param card subagent agent card, may be {@code null}
     * @param envs extra envs merged over the parent envs, may be {@code null}
     * @return session for the turn, never {@code null}
     */
    public static AgentSessionApi buildTurnSession(AgentSessionApi parentSession, String subSessionId,
            Object card, Map<String, Object> envs) {
        Optional<KVCacheChildSession.ChildSessionKwargs> inheritance =
                KVCacheChildSession.buildChildSessionKwargs(parentSession);
        if (inheritance.isPresent()) {
            return KVCacheSubagentLifecycle.createSubagentSession(parentSession, subSessionId,
                    inheritance.get().parentSessionId(), card);
        }
        AgentSession child = AgentSession.createAgentSession(subSessionId,
                mergeEnvs(parentSession, envs), card);
        if (parentSession != null && parentSession.getTenantContext() != null) {
            child.withTenantContext(parentSession.getTenantContext());
        }
        return child;
    }

    /**
     * Builds the envs a subagent session carries.
     *
     * <p>The affinity marker is added only when the parent enables KV cache affinity, matching
     * Python's {@code envs[kv_cache_affinity_parent_session_id] = parent_session_id}.</p>
     *
     * @param parentSession parent product session, may be {@code null}
     * @param parentSessionId parent session id recorded as the affinity parent
     * @param affinityEnabled whether the parent enables KV cache affinity
     * @return new mutable env map
     */
    public static Map<String, Object> buildTurnEnvs(AgentSessionApi parentSession, String parentSessionId,
            boolean affinityEnabled) {
        Map<String, Object> envs = new LinkedHashMap<>();
        if (parentSession != null && parentSession.getEnvs() != null) {
            envs.putAll(parentSession.getEnvs());
        }
        if (affinityEnabled && parentSessionId != null && !parentSessionId.isBlank()) {
            envs.put(KVCacheMetadata.KV_CACHE_AFFINITY_PARENT_SESSION_ID_ENV, parentSessionId);
        }
        return envs;
    }

    private static Map<String, Object> mergeEnvs(AgentSessionApi parentSession, Map<String, Object> envs) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (parentSession != null && parentSession.getEnvs() != null) {
            merged.putAll(parentSession.getEnvs());
        }
        if (envs != null) {
            merged.putAll(envs);
        }
        return merged;
    }
}

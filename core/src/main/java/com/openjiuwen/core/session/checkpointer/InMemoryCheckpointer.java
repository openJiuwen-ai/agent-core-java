/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.session.checkpointer;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalCause;
import com.google.common.cache.RemovalNotification;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.graph.pregel.PregelConstants;
import com.openjiuwen.core.graph.store.InMemoryStore;
import com.openjiuwen.core.graph.store.Store;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.constants.SessionConstants;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.internal.AgentSession;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.checkpointer.step.StepCursor;
import com.openjiuwen.core.session.checkpointer.step.StepStatus;
import com.openjiuwen.core.session.state.AgentStateCollection;
import com.openjiuwen.core.session.state.SessionStateAccess;
import com.openjiuwen.core.session.state.WorkflowCommitState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * In-memory checkpointer implementation.
 *
 * <p>Checkpoints are kept per session so an interrupted execution can resume later.
 * To keep memory bounded in long-running processes, sessions are evicted with a
 * combined TTL + capacity policy backed by a Guava {@link Cache}: entries not
 * written within the TTL (default 7 days, aligned with the Redis checkpointer's
 * {@code default_ttl}) are expired, and when the number of tracked sessions
 * exceeds the capacity limit (default 1000) the least recently written sessions
 * are evicted first.</p>
 *
 * <p>Eviction is lazy: Guava expires entries during cache maintenance that runs
 * on read and write activity, not on a background timer.</p>
 *
 * <p>Mirrors Python's {@code InMemoryCheckpointer} in
 * {@code openjiuwen/core/session/checkpointer/inmemory.py}.</p>
 */
public class InMemoryCheckpointer extends Checkpointer {
    private static final Logger LOGGER = LoggerFactory.getLogger(InMemoryCheckpointer.class);

    /** Default TTL in milliseconds: 7 days, aligned with the Redis checkpointer default. */
    static final long DEFAULT_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000;

    /** Default maximum number of tracked sessions before least-recently-written eviction. */
    static final int DEFAULT_MAX_SESSIONS = 1000;

    private final Map<String, AgentStorage> agentStores = new ConcurrentHashMap<>();
    private final Map<String, AgentTeamStorage> agentTeamStores = new ConcurrentHashMap<>();
    private final Map<String, WorkflowStorage> workflowStores = new ConcurrentHashMap<>();
    private final Store graphStore = new InMemoryStore();
    private final Map<String, Set<String>> sessionToWorkflowIds = new ConcurrentHashMap<>();
    private final Map<String, Integer> inFlightSessions = new ConcurrentHashMap<>();

    private final long ttlMillis;
    private final int maxSessions;
    private final LongSupplier clock;
    private final Cache<String, Boolean> sessionRegistry;

    public InMemoryCheckpointer() {
        this(DEFAULT_TTL_MILLIS, DEFAULT_MAX_SESSIONS, System::currentTimeMillis);
    }

    /**
     * Create a checkpointer with a custom eviction policy.
     *
     * @param ttlMillis time-to-live per session in milliseconds; non-positive disables TTL eviction
     * @param maxSessions maximum number of tracked sessions; non-positive disables capacity eviction
     * @param clock wall-clock source in milliseconds
     */
    InMemoryCheckpointer(long ttlMillis, int maxSessions, LongSupplier clock) {
        this.ttlMillis = ttlMillis;
        this.maxSessions = maxSessions;
        this.clock = clock != null ? clock : System::currentTimeMillis;
        CacheBuilder<Object, Object> builder = CacheBuilder.newBuilder();
        if (ttlMillis > 0) {
            builder.expireAfterWrite(ttlMillis, TimeUnit.MILLISECONDS);
        }
        if (maxSessions > 0) {
            builder.maximumSize(maxSessions);
        }
        this.sessionRegistry = builder
                .ticker(new Ticker() {
                    @Override
                    public long read() {
                        return TimeUnit.MILLISECONDS.toNanos(InMemoryCheckpointer.this.clock.getAsLong());
                    }
                })
                .removalListener((RemovalNotification<String, Boolean> notification) -> {
                    if (notification.getCause() != RemovalCause.EXPLICIT
                            && notification.getCause() != RemovalCause.REPLACED) {
                        evictSession(notification.getKey());
                    }
                })
                .build();
    }

    String tenantAwareSessionId(String sessionId) {
        TenantContext ctx = TenantContextHolder.getCurrentTenant();
        if (ctx != null && ctx.isTenantAware()) {
            return ctx.safeTenantId() + ":" + sessionId;
        }
        return sessionId;
    }

    private String tenantScanPrefix() {
        TenantContext ctx = TenantContextHolder.getCurrentTenant();
        return ctx != null && ctx.isTenantAware() ? ctx.safeTenantId() + ":" : "";
    }

    @Override
    public void preAgentExecute(BaseSession session, Object inputs) {
        String sessionId = tenantAwareSessionId(session.sessionId());
        AgentStorage agentStorage = agentStores.computeIfAbsent(sessionId, ignored -> new AgentStorage());
        agentStorage.recover(session);
        touchSession(sessionId);
        if (inputs != null && session.state() != null) {
            session.state().update(mapOf(Constant.INTERACTIVE_INPUT, new ArrayList<>(List.of(inputs))));
        }
        // 装配成功后钉住：执行期间不得被 TTL / 容量策略回收
        pinSession(sessionId);
    }

    @Override
    public void interruptAgentExecute(BaseSession session) {
        String tid = tenantAwareSessionId(session.sessionId());
        try {
            AgentStorage agentStorage = agentStores.get(tid);
            if (agentStorage == null) {
                throw ErrorHelper.buildError(
                        StatusCode.CHECKPOINTER_INTERRUPT_AGENT_ERROR,
                        "session_id",
                        session.sessionId(),
                        "agent",
                        agentId(session),
                        "reason",
                        "agent store not found"
                );
            }
            touchSession(tid);
            agentStorage.save(session);
        } finally {
            unpinSession(tid);
        }
    }

    @Override
    public void postAgentExecute(BaseSession session) {
        String tid = tenantAwareSessionId(session.sessionId());
        AgentStorage agentStorage = agentStores.get(tid);
        if (agentStorage == null) {
            // 存储缺失（显式释放或策略淘汰）：重建空存储保存——宁可丢历史 checkpoint，
            // 也不让执行线程抛未捕获异常
            LOGGER.warn("checkpointer agent store missing at post execute, recreating: sessionId={}",
                    session.sessionId());
            agentStorage = agentStores.computeIfAbsent(tid, ignored -> new AgentStorage());
        }
        // 这里不解钉：step 边界的中途持久化也走本方法，解钉会让在途会话提前失去保护
        touchSession(tid);
        agentStorage.save(session);
    }

    @Override
    public void agentExecutionFinished(BaseSession session) {
        unpinSession(tenantAwareSessionId(session.sessionId()));
    }

    @Override
    public void preAgentTeamExecute(BaseSession session, Object inputs) {
        String sessionId = tenantAwareSessionId(session.sessionId());
        AgentTeamStorage teamStorage = agentTeamStores.computeIfAbsent(sessionId, ignored -> new AgentTeamStorage());
        teamStorage.recover(session);
        touchSession(sessionId);
        if (inputs != null && session.state() != null) {
            session.state().updateGlobal(mapOf(Constant.INTERACTIVE_INPUT, new ArrayList<>(List.of(inputs))));
        }
    }

    @Override
    public void postAgentTeamExecute(BaseSession session) {
        AgentTeamStorage teamStorage = agentTeamStores.get(tenantAwareSessionId(session.sessionId()));
        if (teamStorage == null) {
            throw ErrorHelper.buildError(
                    StatusCode.CHECKPOINTER_POST_AGENT_EXECUTION_ERROR,
                    "session_id",
                    session.sessionId(),
                    "agent",
                    teamId(session),
                    "reason",
                    "agent team store not found"
            );
        }
        touchSession(tenantAwareSessionId(session.sessionId()));
        teamStorage.save(session);
    }

    @Override
    public void preWorkflowExecute(BaseSession session, InteractiveInput inputs) {
        prepareWorkflowExecute(session, inputs);
    }

    @Override
    public void preWorkflowExecute(BaseSession session, Object inputs) {
        prepareWorkflowExecute(session, inputs instanceof InteractiveInput interactiveInput ? interactiveInput : null);
    }

    @Override
    public void postWorkflowExecute(BaseSession session, Object result, Exception exception) {
        String sessionId = tenantAwareSessionId(session.sessionId());
        String workflowId = Checkpointer.workflowId(session);
        WorkflowStorage workflowStorage = workflowStores.get(sessionId);
        if (exception != null) {
            if (workflowStorage == null) {
                throw ErrorHelper.buildError(
                        StatusCode.CHECKPOINTER_POST_WORKFLOW_EXECUTION_ERROR,
                        "session_id",
                        session.sessionId(),
                        "workflow",
                        workflowId,
                        "reason",
                        "workflow store not found"
                );
            }
            saveWorkflowCheckpoint(sessionId, workflowId, session);
            if (exception instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException(exception);
        }

        if (!containsInterrupt(result)) {
            clearWorkflowSession(sessionId, workflowId);
            if (!(parent(session) instanceof AgentSession)) {
                workflowStores.remove(sessionId);
                sessionToWorkflowIds.remove(sessionId);
            }
            return;
        }

        if (workflowStorage == null) {
            throw ErrorHelper.buildError(
                    StatusCode.CHECKPOINTER_POST_WORKFLOW_EXECUTION_ERROR,
                    "session_id",
                    session.sessionId(),
                    "workflow",
                    workflowId,
                    "reason",
                    "workflow store not found"
            );
        }
        saveWorkflowCheckpoint(sessionId, workflowId, session);
    }

    @Override
    public boolean sessionExists(String sessionId) {
        String tid = tenantAwareSessionId(sessionId);
        return agentStores.containsKey(tid)
                || agentTeamStores.containsKey(tid)
                || workflowStores.containsKey(tid);
    }

    /**
     * Scan in-memory agent stores for sessions whose last persisted step cursor
     * is still RUNNING.
     *
     * @return one RUNNING cursor per session that has one, empty when none
     */
    @Override
    public List<StepCursor> scanRunningSteps() {
        List<StepCursor> running = new ArrayList<>();
        String scanPrefix = tenantScanPrefix();
        for (Map.Entry<String, AgentStorage> entry : agentStores.entrySet()) {
            if (!scanPrefix.isEmpty() && !entry.getKey().startsWith(scanPrefix)) {
                continue;
            }
            List<StepCursor> paused = entry.getValue().pausedCursors(entry.getKey(), scanPrefix);
            for (StepCursor cursor : entry.getValue().runningCursors(entry.getKey(), scanPrefix)) {
                boolean hasPauseEvidence = paused.stream().anyMatch(p -> sameSession(p, cursor));
                if (!hasPauseEvidence) {
                    running.add(cursor);
                }
            }
        }
        return running;
    }

    /**
     * Scan in-memory agent stores for sessions holding a persisted paused-step
     * cursor, i.e. sessions a user explicitly suspended.
     *
     * @return one PAUSED cursor per paused session, empty when none
     */
    @Override
    public List<StepCursor> scanPausedSteps() {
        List<StepCursor> paused = new ArrayList<>();
        String scanPrefix = tenantScanPrefix();
        for (Map.Entry<String, AgentStorage> entry : agentStores.entrySet()) {
            if (!scanPrefix.isEmpty() && !entry.getKey().startsWith(scanPrefix)) {
                continue;
            }
            paused.addAll(entry.getValue().pausedCursors(entry.getKey(), scanPrefix));
        }
        return paused;
    }

    /**
     * Return the persisted paused-step cursor of one session looked up by id.
     *
     * @param sessionId id of the session to inspect, never null or blank
     * @return the paused cursor, or null when the session has none
     */
    @Override
    public StepCursor lastPausedStep(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        AgentStorage agentStorage = agentStores.get(tenantAwareSessionId(sessionId));
        if (agentStorage == null) {
            return null;
        }
        String scanPrefix = tenantScanPrefix();
        String sessionKey = tenantAwareSessionId(sessionId);
        for (StepCursor cursor : agentStorage.pausedCursors(sessionKey, scanPrefix)) {
            if (cursor.getStatus() == StepStatus.PAUSED) {
                return cursor;
            }
        }
        return null;
    }

    /**
     * Resume one user-paused session: locate the owning session store through
     * the session id carried by the paused cursor (seq and step name alone are
     * not unique across sessions), flip the main cursor back to RUNNING with
     * the paused seq, and clear the paused evidence from the persisted state.
     * A cursor without a session id is rejected: guessing the session from a
     * whole-store scan could resume the wrong user's session.
     *
     * @param cursor paused cursor of the session to resume, never null
     * @throws IllegalStateException when the cursor carries no session id or
     *         no paused session matches it
     */
    @Override
    public void resumePaused(StepCursor cursor) {
        Objects.requireNonNull(cursor, "cursor");
        if (cursor.getSessionId() == null || cursor.getSessionId().isEmpty()) {
            throw new IllegalStateException(
                    "Cannot resume by cursor without a session id; use resumePaused(sessionId) instead");
        }
        runWithOwner(cursor, () -> resumePaused(cursor.getSessionId()));
    }

    /**
     * Resume one user-paused session identified by id: flip the main cursor
     * back to RUNNING with the paused seq and clear the paused evidence from
     * the persisted state.
     *
     * @param sessionId id of the session to resume, never null or blank
     * @throws IllegalStateException when the session has no paused cursor
     */
    @Override
    public void resumePaused(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            throw new IllegalStateException("Cannot resume a blank session id");
        }
        String sessionKey = tenantAwareSessionId(sessionId);
        AgentStorage agentStorage = agentStores.get(sessionKey);
        if (agentStorage == null || agentStorage.lastPausedCursor() == null) {
            throw new IllegalStateException("No paused session found for session_id " + sessionId);
        }
        if (!agentStorage.applyResume(sessionKey, tenantScanPrefix())) {
            throw new IllegalStateException("No unambiguous paused session found for session_id " + sessionId);
        }
    }

    @Override
    public void release(String sessionId) {
        release(sessionId, null);
    }

    public void release(String sessionId, String agentId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        String tid = tenantAwareSessionId(sessionId);
        if (agentId != null) {
            AgentStorage agentStorage = agentStores.get(tid);
            if (agentStorage != null) {
                agentStorage.clear(agentId);
            }
            return;
        }
        unregisterSession(tid);
        inFlightSessions.remove(tid);

        Set<String> workflowIds = sessionToWorkflowIds.get(tid);
        if (workflowIds != null) {
            for (String workflowId : new ArrayList<>(workflowIds)) {
                graphStore.delete(tid, workflowId).toCompletableFuture().join();
            }
        }
        sessionToWorkflowIds.remove(tid);
        workflowStores.remove(tid);

        for (String storedSessionId : new ArrayList<>(agentStores.keySet())) {
            if (matchesSessionOrColonChild(storedSessionId, tid)) {
                agentStores.remove(storedSessionId);
            }
        }
        agentTeamStores.remove(tid);
    }

    @Override
    public Store graphStore() {
        return graphStore;
    }

    private void prepareWorkflowExecute(BaseSession session, InteractiveInput inputs) {
        String sessionId = tenantAwareSessionId(session.sessionId());
        String workflowId = Checkpointer.workflowId(session);
        WorkflowStorage workflowStorage = workflowStores.computeIfAbsent(sessionId, ignored -> new WorkflowStorage());
        sessionToWorkflowIds.computeIfAbsent(sessionId, ignored -> ConcurrentHashMap.newKeySet());
        touchSession(sessionId);

        if (inputs != null) {
            workflowStorage.recover(session, inputs);
            return;
        }
        if (!workflowStorage.exists(session)) {
            return;
        }
        if (Boolean.TRUE.equals(session.config().getEnv(SessionConstants.FORCE_DEL_WORKFLOW_STATE_KEY, false))) {
            graphStore.delete(sessionId, workflowId).toCompletableFuture().join();
            workflowStorage.clear(workflowId);
            sessionToWorkflowIds.getOrDefault(sessionId, Set.of()).remove(workflowId);
            return;
        }
        throw ErrorHelper.buildError(
                StatusCode.CHECKPOINTER_PRE_WORKFLOW_EXECUTION_ERROR,
                "session_id",
                session.sessionId(),
                "workflow",
                workflowId,
                "reason",
                "workflow state exists but non-interactive input and cleanup is disabled"
        );
    }

    private void saveWorkflowCheckpoint(String sessionId, String workflowId, BaseSession session) {
        touchSession(sessionId);
        WorkflowStorage workflowStorage = Objects.requireNonNull(workflowStores.get(sessionId), "workflowStorage");
        workflowStorage.save(session);
        sessionToWorkflowIds.computeIfAbsent(sessionId, ignored -> ConcurrentHashMap.newKeySet()).add(workflowId);
    }

    private void clearWorkflowSession(String sessionId, String workflowId) {
        graphStore.delete(sessionId, workflowId).toCompletableFuture().join();
        WorkflowStorage workflowStorage = workflowStores.get(sessionId);
        if (workflowStorage != null) {
            workflowStorage.clear(workflowId);
        }
        Set<String> workflowIds = sessionToWorkflowIds.get(sessionId);
        if (workflowIds != null) {
            workflowIds.remove(workflowId);
        }
    }

    /**
     * Record a write for the session. Expiration and capacity eviction are
     * applied lazily by the Guava cache. A read does not refresh the TTL.
     *
     * @param tid tenant-aware session id
     */
    private void touchSession(String tid) {
        sessionRegistry.put(tid, Boolean.TRUE);
    }

    // 在途会话引用计数：pre 到 post/interrupt 之间不得被 TTL / 容量策略回收
    private void pinSession(String tid) {
        inFlightSessions.merge(tid, 1, Integer::sum);
    }

    private void unpinSession(String tid) {
        AtomicBoolean lastExecution = new AtomicBoolean();
        inFlightSessions.computeIfPresent(tid, (key, count) -> {
            if (count > 1) {
                return count - 1;
            }
            lastExecution.set(true);
            return null;
        });
        // Eviction can race with the interval between the last save and the terminal hook.
        if (lastExecution.get() && !sessionRegistry.asMap().containsKey(tid) && agentStores.containsKey(tid)) {
            evictSession(tid);
        }
    }

    private boolean isSessionInFlight(String tid) {
        return inFlightSessions.containsKey(tid);
    }

    /**
     * Run pending cache maintenance immediately. Tests call it to make eviction deterministic.
     */
    void cleanUpRegistry() {
        sessionRegistry.cleanUp();
    }

    /**
     * Stop tracking a session without touching its checkpoints.
     *
     * @param tid tenant-aware session id
     */
    private void unregisterSession(String tid) {
        sessionRegistry.invalidate(tid);
    }

    /**
     * Remove all checkpoint state for a session evicted by the TTL or capacity policy.
     *
     * @param tid tenant-aware session id
     */
    private void evictSession(String tid) {
        if (isSessionInFlight(tid)) {
            // 在途会话保留存储；收尾时 post / interrupt 会重新登记进注册表
            LOGGER.warn("checkpointer eviction skipped for in-flight session: sessionId={}", tid);
            return;
        }
        LOGGER.debug("checkpointer session evicted: sessionId={}", tid);
        sessionToWorkflowIds.remove(tid);
        graphStore.delete(tid, null).toCompletableFuture().join();
        String rawSessionId = stripTenantPrefix(tid);
        if (rawSessionId != null && !rawSessionId.equals(tid)) {
            graphStore.delete(rawSessionId, null).toCompletableFuture().join();
        }
        for (String storedSessionId : new ArrayList<>(agentStores.keySet())) {
            if (matchesSessionOrColonChild(storedSessionId, tid) && !isSessionInFlight(storedSessionId)) {
                agentStores.remove(storedSessionId);
            }
        }
        agentTeamStores.remove(tid);
        workflowStores.remove(tid);
    }

    /**
     * Match the exact session id or colon-delimited child ids only.
     *
     * <p>Mirrors Python's {@code sid == session_id or sid.startswith(session_id + ":")}.
     * Bare {@code startsWith(tid)} would delete {@code chat-10} when releasing {@code chat-1}.</p>
     *
     * @param storedSessionId key currently in {@code agentStores}
     * @param tid tenant-aware session id being released or evicted
     * @return {@code true} when the store belongs to {@code tid} or a {@code tid:} child
     * @since 0.1.18
     */
    static boolean matchesSessionOrColonChild(String storedSessionId, String tid) {
        return storedSessionId.equals(tid) || storedSessionId.startsWith(tid + ":");
    }

    /**
     * Extract the raw sessionId from a tenant-prefixed tid.
     *
     * @param tid tenant-aware session id
     * @return session id without tenant prefix
     */
    private static String stripTenantPrefix(String tid) {
        if (tid == null) {
            return null;
        }
        int colon = tid.indexOf(':');
        return colon >= 0 ? tid.substring(colon + 1) : tid;
    }

    private static boolean containsInterrupt(Object result) {
        if (result instanceof Map<?, ?> map) {
            return map.get(PregelConstants.TASK_STATUS_INTERRUPT) != null;
        }
        return false;
    }

    private static Map<String, Object> mapOf(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    private static Map<String, Object> toMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        return (Map<String, Object>) deepCopy(source == null ? new LinkedHashMap<>() : source);
    }

    private static Object deepCopy(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        if (value instanceof Set<?> set) {
            Set<Object> copy = new LinkedHashSet<>();
            for (Object item : set) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }

    /**
     * Common in-memory storage for a single entity state.
     *
     * <p>Mirrors Python's {@code BaseSingleStateStorage} in
     * {@code openjiuwen/core/session/checkpointer/inmemory.py}.</p>
     */
    private abstract static class BaseSingleStateStorage {
        private final Map<String, Map<String, Object>> stateBlobs = new ConcurrentHashMap<>();

        abstract String entityId(BaseSession session);

        abstract Map<String, Object> stateToSave(BaseSession session);

        abstract void restoreState(BaseSession session, Map<String, Object> state);

        void save(BaseSession session) {
            stateBlobs.put(entityId(session), deepCopyMap(stateToSave(session)));
        }

        void recover(BaseSession session) {
            Map<String, Object> state = stateBlobs.get(entityId(session));
            if (state != null) {
                restoreState(session, deepCopyMap(state));
            }
        }

        void clear(String entityId) {
            stateBlobs.remove(entityId);
        }

        List<Map.Entry<String, Map<String, Object>>> snapshots() {
            return new ArrayList<>(stateBlobs.entrySet());
        }

        StepCursor lastPausedCursor() {
            for (Map<String, Object> state : stateBlobs.values()) {
                StepCursor cursor = StepCursor.pausedFromState(state);
                if (cursor != null) {
                    return cursor;
                }
            }
            return null;
        }

        /**
         * Flip the main cursor to RUNNING at the paused seq and clear the
         * paused evidence inside every persisted state blob of this store.
         * The mutated snapshot replaces the stored one instead of being
         * edited in place, so a concurrent recover deep-copying the blob
         * never iterates a map that changes under it.
         *
         * @param sessionKey tenant-aware key of the session being resumed
         * @param scanPrefix tenant prefix used to interpret persisted blob keys
         * @return true when at least one paused state blob was resumed
         */
        boolean applyResume(String sessionKey, String scanPrefix) {
            boolean isResumed = false;
            for (Map.Entry<String, Map<String, Object>> entry : stateBlobs.entrySet()) {
                Map<String, Object> state = entry.getValue();
                StepCursor paused = StepCursor.pausedFromState(state);
                if (paused == null) {
                    continue;
                }
                Optional<StepCursor> restored = Checkpointer.restoreOwner(paused,
                        sessionKey + ":agent:" + entry.getKey() + AGENT_STATE_BLOBS_SUFFIX, scanPrefix);
                if (restored.isEmpty()) {
                    continue;
                }
                Map<String, Object> resumedState = deepCopyMap(state);
                Checkpointer.applyResumeToState(resumedState, restored.get());
                stateBlobs.replace(entry.getKey(), state, resumedState);
                isResumed = true;
            }
            return isResumed;
        }
    }

    /**
     * Agent state storage.
     *
     * <p>Mirrors Python's {@code AgentStorage} in
     * {@code openjiuwen/core/session/checkpointer/inmemory.py}.</p>
     */
    private static final class AgentStorage extends BaseSingleStateStorage {
        List<StepCursor> runningCursors(String sessionKey, String scanPrefix) {
            List<StepCursor> cursors = new ArrayList<>();
            for (Map.Entry<String, Map<String, Object>> entry : snapshots()) {
                StepCursor cursor = StepCursor.fromState(entry.getValue());
                if (isRunningCursor(cursor) && StepCursor.pausedFromState(entry.getValue()) == null) {
                    Optional<StepCursor> restored = Checkpointer.restoreOwner(cursor,
                            sessionKey + ":agent:" + entry.getKey() + AGENT_STATE_BLOBS_SUFFIX, scanPrefix);
                    if (restored.isPresent()) {
                        cursors.add(restored.get());
                    }
                }
            }
            return cursors;
        }

        List<StepCursor> pausedCursors(String sessionKey, String scanPrefix) {
            List<StepCursor> cursors = new ArrayList<>();
            for (Map.Entry<String, Map<String, Object>> entry : snapshots()) {
                StepCursor cursor = StepCursor.pausedFromState(entry.getValue());
                if (cursor != null && cursor.getStatus() == StepStatus.PAUSED) {
                    Optional<StepCursor> restored = Checkpointer.restoreOwner(cursor,
                            sessionKey + ":agent:" + entry.getKey() + AGENT_STATE_BLOBS_SUFFIX, scanPrefix);
                    if (restored.isPresent()) {
                        cursors.add(restored.get());
                    }
                }
            }
            return cursors;
        }

        @Override
        String entityId(BaseSession session) {
            return agentId(session);
        }

        @Override
        Map<String, Object> stateToSave(BaseSession session) {
            return session.state() == null ? new LinkedHashMap<>() : session.state().getState();
        }

        @Override
        void restoreState(BaseSession session, Map<String, Object> state) {
            if (session.state() != null) {
                session.state().setState(state);
            }
        }
    }

    /**
     * Agent-team global state storage.
     *
     * <p>Mirrors Python's {@code AgentTeamStorage} in
     * {@code openjiuwen/core/session/checkpointer/inmemory.py}.</p>
     */
    private static final class AgentTeamStorage extends BaseSingleStateStorage {
        @Override
        String entityId(BaseSession session) {
            return teamId(session);
        }

        @Override
        Map<String, Object> stateToSave(BaseSession session) {
            return session.state() == null ? new LinkedHashMap<>() : toMap(session.state().getGlobal(null));
        }

        @Override
        void restoreState(BaseSession session, Map<String, Object> state) {
            SessionStateAccess stateAccess = session.state();
            if (stateAccess instanceof AgentStateCollection agentStateCollection) {
                agentStateCollection.getGlobalStateLike().setState(state);
                return;
            }
            if (stateAccess != null) {
                stateAccess.updateGlobal(state);
            }
        }
    }

    /**
     * Workflow state and update storage.
     *
     * <p>Mirrors Python's {@code WorkflowStorage} in
     * {@code openjiuwen/core/session/checkpointer/inmemory.py}.</p>
     */
    private static final class WorkflowStorage {
        private final Map<String, Map<String, Object>> stateBlobs = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> stateUpdatesBlobs = new ConcurrentHashMap<>();

        void save(BaseSession session) {
            if (session.state() == null) {
                return;
            }
            String workflowId = Checkpointer.workflowId(session);
            stateBlobs.put(workflowId, deepCopyMap(session.state().getState()));
            if (session.state() instanceof WorkflowCommitState workflowState) {
                stateUpdatesBlobs.put(workflowId, deepCopyMap(workflowState.getUpdates()));
            }
        }

        void recover(BaseSession session, InteractiveInput inputs) {
            if (session.state() == null) {
                return;
            }
            String workflowId = Checkpointer.workflowId(session);
            Map<String, Object> state = stateBlobs.get(workflowId);
            if (state != null) {
                session.state().setState(deepCopyMap(state));
            }
            if (inputs != null) {
                processInteractiveInputs(session, inputs);
            }
            Map<String, Object> updates = stateUpdatesBlobs.get(workflowId);
            if (updates != null && session.state() instanceof WorkflowCommitState workflowState) {
                workflowState.setUpdates(deepCopyMap(updates));
            }
        }

        void clear(String workflowId) {
            stateBlobs.remove(workflowId);
            stateUpdatesBlobs.remove(workflowId);
        }

        boolean exists(BaseSession session) {
            return stateBlobs.containsKey(Checkpointer.workflowId(session));
        }

        private void processInteractiveInputs(BaseSession session, InteractiveInput inputs) {
            if (inputs.getRawInputs() != null) {
                if (session.state() instanceof WorkflowCommitState workflowState) {
                    workflowState.updateAndCommitWorkflowState(mapOf(Constant.INTERACTIVE_INPUT, inputs.getRawInputs()));
                    return;
                }
                session.state().update(mapOf(Constant.INTERACTIVE_INPUT, inputs.getRawInputs()));
                return;
            }

            Map<String, Object> userInputs = inputs.getUserInputs();
            if (userInputs == null || userInputs.isEmpty()) {
                return;
            }
            for (Map.Entry<String, Object> entry : userInputs.entrySet()) {
                NodeSession nodeSession = new NodeSession(session, entry.getKey());
                if (nodeSession.state() == null) {
                    continue;
                }
                Object existing = nodeSession.state().get(Constant.INTERACTIVE_INPUT);
                List<Object> values = existing instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
                values.add(entry.getValue());
                nodeSession.state().update(mapOf(Constant.INTERACTIVE_INPUT, values));
            }
            if (session.state() instanceof WorkflowCommitState workflowState) {
                workflowState.commit();
            }
        }
    }
}

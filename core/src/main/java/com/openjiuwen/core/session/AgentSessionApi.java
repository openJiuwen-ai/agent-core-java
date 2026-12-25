/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.session;

import com.openjiuwen.core.multitenant.TenantContext;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;

/**
 * Agent-facing product session.
 *
 * <p>Mirrors Python's {@code Controller} session dependency in
 * {@code openjiuwen/core/controller/base.py}.</p>
 *
 * <p>Tenant and lifecycle methods are defaults so lightweight test mocks need
 * not implement them; production sessions ({@link AgentSession},
 * {@link AgentGroupSession}, {@link WorkflowSession}, DeepAgentSession)
 * override as needed.</p>
 */
public interface AgentSessionApi {

    /** Built-in sessions whose stream producer owns checkpointing and stream completion. */
    interface Streaming extends AgentSessionApi {
        /**
         * Returns the session that owns the stream writer.
         *
         * @return backing session
         */
        BaseSession getInner();

        /**
         * Commit once per run. Stream producers publish pending results before closing the stream.
         */
        default void commitPostRun() {
            if (!isPostRunDone()) {
                commit();
                markPostRunDone();
            }
        }
    }

    String getSessionId();

    Object getState(String key);

    void updateState(Map<String, Object> data);

    void writeStream(Object data);

    /**
     * Publish a progress frame immediately.
     *
     * @param data progress frame
     */
    default void writeProgress(Object data) {
        writeStream(data);
    }

    /**
     * Publish a completed round after its checkpoint boundary.
     *
     * @param data completed round output
     */
    default void writeRoundResult(Object data) {
        writeStream(data);
    }

    /**
     * Publish a final result after the stream checkpoint succeeds.
     *
     * @param data final output
     */
    default void writeFinalResult(Object data) {
        writeStream(data);
    }

    /**
     * Release the producer's completed round outputs.
     */
    default void publishCompletedRound() {
    }

    Iterator<Object> streamIterator();

    /**
     * Return buffered output from a failed producer, followed by its failure.
     * Sessions without buffered failure support retain immediate failure behavior.
     *
     * @param failure original producer failure
     * @return buffered failure iterator
     */
    default Iterator<Object> streamIterator(RuntimeException failure) {
        throw failure;
    }

    default AgentSessionApi preRun(Map<String, Object> kwargs) {
        return this;
    }

    /**
     * Bind the logical execution identity used for request-scoped tool pending state.
     *
     * <p>Clearing the binding is a compatible no-op. Custom sessions that do not implement
     * request-scoped state reject an explicit identity instead of silently sharing state.</p>
     *
     * @param executionId execution identity, or {@code null} to clear the current binding
     * @return this session
     * @throws UnsupportedOperationException when this session cannot bind an execution identity
     */
    default AgentSessionApi withExecutionScope(String executionId) {
        if (executionId != null) {
            throw new UnsupportedOperationException("Execution scope is not supported by this session");
        }
        return this;
    }

    /**
     * Return the logical execution identity bound to the current request.
     *
     * @return execution identity, or empty for the unscoped behavior
     */
    default Optional<String> executionScope() {
        return Optional.empty();
    }

    /**
     * Mark that this session has already completed {@code preRun} for the current invocation.
     */
    default void markPreRunDone() {
    }

    /**
     * Mark that this session has already completed {@code postRun} for the current invocation.
     */
    default void markPostRunDone() {
    }

    /**
     * Whether {@code preRun} has already completed for the current invocation.
     *
     * @return {@code true} if pre-run already completed
     * @since 0.1.15
     */
    default boolean isPreRunDone() {
        return false;
    }

    /**
     * Whether {@code postRun} has already completed for the current invocation.
     *
     * @return {@code true} if post-run already completed
     * @since 0.1.15
     */
    default boolean isPostRunDone() {
        return false;
    }

    /**
     * Copy only the pre-run flag from {@code source}. Leaves any post-run flag
     * on this session untouched so a reused upstream session cannot skip
     * {@code postRun} on the downstream/effective session.
     *
     * @param source the session whose pre-run flag to copy; ignored when null
     * @since 0.1.15
     */
    default void copyPreRunState(AgentSessionApi source) {
        if (source != null && source.isPreRunDone()) {
            markPreRunDone();
        }
    }

    /**
     * Copy pre-run and post-run flags from {@code source}. Used after
     * {@code postRun} so the upstream session skips a second checkpoint.
     *
     * @param source the session whose run-state to copy; ignored when null
     * @since 0.1.15
     */
    default void copyRunState(AgentSessionApi source) {
        if (source == null) {
            return;
        }
        if (source.isPreRunDone()) {
            markPreRunDone();
        }
        if (source.isPostRunDone()) {
            markPostRunDone();
        }
    }

    /**
     * Clear the post-run flag so a reused session still runs {@code postRun}
     * on the next invocation. Copying a stale POST-done flag into the next
     * run skips stream close and checkpoint commit.
     */
    default void resetPostRunState() {
    }

    /**
     * Renew the subsequent-frame wait window for one model call.
     *
     * <p>The first renewal uses {@code leaseId=0}. A supporting implementation returns a positive
     * lease id and extends that independent lease to the current monotonic time plus
     * {@code delayMs}, {@code idleTimeoutMs}, and its grace period. Later renewals must reuse the
     * same id. When several leases are active, the latest deadline applies. Implementations that
     * support leases must make id generation and lease access thread-safe.</p>
     *
     * @implSpec The default implementation returns {@code 0} and performs no coordination, so
     * existing custom sessions retain their previous behavior.
     *
     * @param leaseId zero to allocate a lease, or a positive id returned by an earlier renewal
     * @param idleTimeoutMs model idle timeout in milliseconds; must be positive
     * @param delayMs additional delay before the model call in milliseconds; must be non-negative
     * @return the positive renewed lease id, or {@code 0} when coordination is unsupported
     * @throws IllegalArgumentException when a duration is invalid or a positive lease id is unknown
     */
    default long renewModelCallTimeout(long leaseId, long idleTimeoutMs, long delayMs) {
        return 0L;
    }

    /**
     * End one model-call wait lease without affecting any other lease.
     *
     * <p>Lease id {@code 0} and unknown ids are no-ops. Supporting implementations must make this
     * operation thread-safe and must not change the model call result.</p>
     *
     * @implSpec The default implementation is a no-op for compatibility with custom sessions.
     *
     * @param leaseId positive lease id to release, or {@code 0}/an unknown id for no action
     */
    default void endModelCallTimeout(long leaseId) {
    }

    default void closeStream() {
    }

    default void commit() {
    }

    /**
     * Record a checkpoint failure for propagation through the stream.
     *
     * @param failure failure to propagate
     */
    default void recordCheckpointFailure(RuntimeException failure) {
    }

    /**
     * Return a checkpoint failure recorded by an inner producer, if any.
     *
     * @return recorded failure, or {@code null} if none was recorded
     */
    default RuntimeException checkpointFailure() {
        return null;
    }

    /**
     * Whether this session has an active checkpoint store for this run.
     *
     * @return true when checkpointing is enabled
     */
    default boolean isCheckpointEnabled() {
        return false;
    }

    /**
     * Get the tenant context associated with this session.
     *
     * @return the tenant context, or null if not set
     * @since 0.1.7
     */
    default TenantContext getTenantContext() {
        return null;
    }

    /**
     * Set the tenant context for this session (chain-style).
     *
     * @param ctx the tenant context to associate (nullable)
     * @return this session for chaining
     * @since 0.1.7
     */
    default AgentSessionApi withTenantContext(TenantContext ctx) {
        return this;
    }

    /**
     * Return the provider-facing KV cache identity owned by this session.
     *
     * <p>Mirrors Python's {@code Session.get_cache_identity}. The default
     * derives a self-pointing identity from the runtime session id.</p>
     *
     * @return lineage identity, never {@code null}
     * @since 0.1.16
     */
    default com.openjiuwen.core.kvcache.KVCacheIdentity getCacheIdentity() {
        return new com.openjiuwen.core.kvcache.KVCacheIdentity(getSessionId(), getSessionId());
    }

    /**
     * Return the session envs snapshot.
     *
     * <p>Mirrors Python's {@code Session.get_envs}. Defaults to an empty map
     * so lightweight sessions need not implement it.</p>
     *
     * @return envs map, never {@code null}
     * @since 0.1.16
     */
    default Map<String, Object> getEnvs() {
        return Map.of();
    }

    /**
     * Return the process-local KV cache runtime while this session is live.
     *
     * <p>Mirrors Python's {@code Session.get_kv_cache_runtime}.</p>
     *
     * @return runtime, empty when affinity is not wired
     * @since 0.1.16
     */
    default java.util.Optional<com.openjiuwen.core.kvcache.KVCacheTypes.KVCacheRuntimeProtocol> getKvCacheRuntime() {
        return java.util.Optional.empty();
    }

    /**
     * Start best-effort cache preparation for this session.
     *
     * <p>Mirrors Python's {@code Session.prepare_kvc}: never throws.</p>
     *
     * @return completion with whether preparation succeeded
     * @since 0.1.16
     */
    default java.util.concurrent.CompletableFuture<Boolean> prepareKvc() {
        return java.util.concurrent.CompletableFuture.completedFuture(false);
    }

    /**
     * Start best-effort cache offload for this session.
     *
     * <p>Mirrors Python's {@code Session.suspend_kvc}: never throws.</p>
     *
     * @return completion with whether offload was scheduled
     * @since 0.1.16
     */
    default java.util.concurrent.CompletableFuture<Boolean> suspendKvc() {
        return java.util.concurrent.CompletableFuture.completedFuture(false);
    }

    /**
     * Permanently release this session's remote cache only.
     *
     * <p>Mirrors Python's {@code Session.release_kvc}: idempotent and
     * never throws.</p>
     *
     * @return completion with whether any eviction succeeded
     * @since 0.1.16
     */
    default java.util.concurrent.CompletableFuture<Boolean> releaseKvc() {
        return java.util.concurrent.CompletableFuture.completedFuture(false);
    }
}

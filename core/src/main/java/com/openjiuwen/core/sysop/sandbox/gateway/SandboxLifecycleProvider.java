/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import com.openjiuwen.core.sysop.sandbox.model.SandboxInfo;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Provider contract for lifecycle operations on provider-managed sandboxes.
 *
 * @since 0.1.17
 */
public interface SandboxLifecycleProvider {
    /**
     * Internal gateway parameter carrying the isolation scope.
     *
     * @since 0.1.17
     */
    String ISOLATION_KEY_PARAM = "_ojw_sandbox_isolation_key";

    /**
     * Internal gateway parameter carrying a {@code Consumer<String>} ID callback.
     *
     * @since 0.1.17
     */
    String SANDBOX_ID_CALLBACK_PARAM = "_ojw_sandbox_id_callback";

    /**
     * Internal gateway parameter carrying a {@link ProviderGenerationContext} for managed publish coordination.
     *
     * @since 0.1.18
     */
    String MANAGED_COORDINATOR_PARAM = "_ojw_sandbox_managed_coordinator";

    /**
     * Outcome of an atomic Store-first managed sandbox publish attempt.
     *
     * @since 0.1.18
     */
    enum PublishOutcome {
        COMMITTED,
        REJECTED,
        FAILED_NOT_COMMITTED,
        FAILED_UNKNOWN
    }

    /**
     * Per-generation shared execution scope owned by a single {@link SandboxGateway} instance.
     * Replaced whenever the isolation key advances generation (release or KILLED removal);
     * object identity uniquely fences each generation without separate numeric epochs.
     *
     * @since 0.1.18
     */
    final class GenerationScope {
        private volatile String authoritativeSandboxId;
        private volatile boolean isInvalidated;
        private volatile Runnable evictionCleanup;

        /**
         * Creates a new active generation scope.
         */
        public GenerationScope() {
        }

        /**
         * Returns the latest authoritative physical sandbox ID committed in this generation.
         *
         * @return committed physical sandbox ID, or {@code null} if not yet published
         */
        public String authoritativeSandboxId() {
            return authoritativeSandboxId;
        }

        /**
         * Returns whether this generation has been invalidated by release, eviction, or replacement.
         *
         * @return {@code true} if invalidated
         */
        public boolean isInvalidated() {
            return isInvalidated;
        }

        /**
         * Updates the authoritative physical sandbox ID for this generation.
         *
         * @param sandboxId committed physical sandbox ID
         */
        void setAuthoritativeSandboxId(String sandboxId) {
            this.authoritativeSandboxId = sandboxId;
        }

        /**
         * Registers a pure in-memory cleanup hook invoked synchronously if this generation is
         * evicted (e.g. idle TTL expiry or stopped-record replacement), preventing a concurrent
         * cold request from reusing an expiring auxiliary cache entry while async deletion runs.
         *
         * @param evictionCleanup pure in-memory cleanup action, or {@code null} to clear
         * @since 0.1.18
         */
        void setEvictionCleanup(Runnable evictionCleanup) {
            this.evictionCleanup = evictionCleanup;
        }

        /**
         * Invalidates this generation and clears its authoritative sandbox ID and eviction hook.
         */
        void invalidate() {
            this.isInvalidated = true;
            this.authoritativeSandboxId = null;
            this.evictionCleanup = null;
        }

        Optional<Runnable> invalidateAndTakeEvictionCleanup() {
            Runnable cleanup = this.evictionCleanup;
            invalidate();
            return Optional.ofNullable(cleanup);
        }
    }

    /**
     * Immutable generation context injected into gateway-managed providers.
     *
     * @since 0.1.18
     */
    record ProviderGenerationContext(
            String isolationKey,
            GenerationScope generationScope,
            ManagedSandboxCoordinator coordinator) {
    }

    /**
     * Store-first atomic publish gate exposed by {@link SandboxGateway} to managed providers.
     *
     * @since 0.1.18
     */
    interface ManagedSandboxCoordinator {
        /**
         * Publishes a newly created or reused physical sandbox ID into the gateway Store first,
         * explicitly indicating whether {@code newSandboxId} was dynamically created by this
         * attempt and is therefore eligible for automatic orphan compensation if confirmed absent
         * from the Store later. The local in-memory commit runs inside the same persistence
         * critical section and must be pure, nonblocking and non-throwing.
         * <p>Only providers that have won installation in the gateway for an active generation may
         * publish; calls made during provider construction or from losing/discarded provider
         * candidates are rejected with {@link PublishOutcome#REJECTED}.</p>
         *
         * @param ctx                   generation and provider identity context
         * @param newSandboxId          candidate physical sandbox ID
         * @param isNewlyCreatedDynamic {@code true} only when this attempt dynamically created a new sandbox
         * @param localMemoryCommit     pure in-memory provider state updater
         * @return publish outcome
         */
        PublishOutcome publish(
                ProviderGenerationContext ctx,
                String newSandboxId,
                boolean isNewlyCreatedDynamic,
                Runnable localMemoryCommit);

        /**
         * Compatibility convenience for a non-dynamic candidate. This delegates to the
         * four-argument operation with {@code isNewlyCreatedDynamic=false}.
         *
         * @param ctx               generation and provider identity context
         * @param newSandboxId      candidate physical sandbox ID
         * @param localMemoryCommit pure in-memory provider state updater
         * @return publish outcome
         */
        default PublishOutcome publish(
                ProviderGenerationContext ctx,
                String newSandboxId,
                Runnable localMemoryCommit) {
            return publish(ctx, newSandboxId, false, localMemoryCommit);
        }

        /**
         * Returns whether the supplied context still identifies the installed provider's current
         * generation. A complete implementation checks the matching isolation key and scope,
         * installed/non-discarded provider state, current non-invalidated generation, and absence
         * of a pending release. This check must be pure, nonblocking and non-throwing on stale or
         * mismatched input.
         *
         * @param ctx generation and provider identity context
         * @return {@code true} only when the complete supplied generation is active
         */
        boolean isGenerationActive(ProviderGenerationContext ctx);

        /**
         * Registers or clears a pure in-memory eviction-cleanup hook for a currently valid
         * generation. A valid generation is sufficient; an already-COMMITTED publish is not
         * required, so confirmed read-back/local commit before FAILED_UNKNOWN advance is supported.
         * Null context/scope and mismatched or inactive contexts are side-effect-free no-ops; an
         * active null cleanup clears the prior hook. The activity check and registration are pure,
         * nonblocking and non-throwing on stale or mismatched input.
         * <p>The supported production path is managed local commit under the gateway's existing
         * scope-then-Store protocol. This default bridge performs its activity check before the
         * scope write and is not a general-purpose atomic external registration API.</p>
         *
         * @param ctx     generation and provider identity context
         * @param cleanup pure local in-memory cleanup, or {@code null} to clear the active hook
         */
        default void registerEvictionCleanup(ProviderGenerationContext ctx, Runnable cleanup) {
            if (ctx == null || ctx.generationScope() == null || !isGenerationActive(ctx)) {
                return;
            }
            ctx.generationScope().setEvictionCleanup(cleanup);
        }
    }

    /**
     * Returns the provider sandbox ID currently associated with this provider.
     *
     * @return the physical provider ID, or {@code null} if it has not been resolved
     * @since 0.1.17
     */
    String getSandboxId();

    /**
     * Returns the service base URL owning the current physical sandbox.
     *
     * @return service base URL
     * @since 0.1.17
     */
    String getSandboxBaseUrl();

    /**
     * Deletes the provider-managed sandbox with the supplied physical ID.
     *
     * @param sandboxId physical provider ID to delete
     * @return a future completed when deletion finishes
     * @since 0.1.17
     */
    CompletableFuture<Void> deleteSandbox(String sandboxId);

    /**
     * Describes the provider-managed sandbox with the supplied physical ID.
     *
     * @param sandboxId physical provider ID
     * @return a future completed with the current sandbox snapshot
     * @since 0.1.19
     */
    CompletableFuture<SandboxInfo> describeSandbox(String sandboxId);

    /**
     * Starts a stopped sandbox and waits until it is ready.
     *
     * @param sandboxId physical provider ID
     * @return a future completed with the ready sandbox snapshot
     * @since 0.1.19
     */
    CompletableFuture<SandboxInfo> startSandbox(String sandboxId);

    /**
     * Stops a running sandbox.
     *
     * @param sandboxId physical provider ID
     * @return a future completed with the stopped sandbox snapshot
     * @since 0.1.19
     */
    CompletableFuture<SandboxInfo> stopSandbox(String sandboxId);

    /**
     * Restarts an errored sandbox and waits until it is ready.
     *
     * @param sandboxId physical provider ID
     * @return a future completed with the ready sandbox snapshot
     * @since 0.1.19
     */
    CompletableFuture<SandboxInfo> restartSandbox(String sandboxId);
}

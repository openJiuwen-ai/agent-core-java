/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.SubmissionPublisher;

/**
 * Provider contract for lifecycle operations on provider-managed sandboxes.
 *
 * @since 0.1.17
 */
public interface SandboxLifecycleProvider {
    /** Signals that a sandbox producer has stopped, independently of downstream subscriptions. */
    final class Stream<T> extends SubmissionPublisher<T> {
        final CompletableFuture<Void> finished = new CompletableFuture<>();

        @Override
        public void close() {
            super.close();
            finished.complete(null);
        }

        @Override
        public void closeExceptionally(Throwable error) {
            super.closeExceptionally(error);
            finished.complete(null);
        }
    }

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
}

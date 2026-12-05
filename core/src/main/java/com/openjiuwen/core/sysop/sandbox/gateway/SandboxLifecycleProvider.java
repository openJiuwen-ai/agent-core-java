/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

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
     * Internal gateway parameter carrying a {@link SandboxPublicationHook}. It lets a provider
     * ask the gateway to atomically validate and publish a newly created physical sandbox before
     * any caller observes it. Directly constructed providers do not carry it and keep the default
     * shared-cache publication path.
     *
     * @since 0.1.19
     */
    String SANDBOX_PUBLICATION_HOOK_PARAM = "_ojw_sandbox_publication_hook";

    /**
     * Gate around publishing a newly created sandbox.
     *
     * <p>The gateway implementation validates, under the sandbox store lock, that no release is
     * pending and that the creating provider is still the cached provider for its scope. It then
     * runs {@code publishAction} (the shared-cache publication) and updates the stored record in
     * the same critical section. Returning {@code false} tells the provider that the publication
     * was rejected because a release detached its generation; the provider must discard the
     * physical sandbox and fail the operation instead of publishing it.</p>
     *
     * @since 0.1.19
     */
    @FunctionalInterface
    interface SandboxPublicationHook {
        /**
         * Validates and atomically publishes a newly created sandbox.
         *
         * @param sandboxId physical sandbox id that was just created
         * @param publishAction shared-cache publication to run only when the provider is current
         * @return {@code true} when published, {@code false} when the provider was released
         */
        boolean publish(String sandboxId, Runnable publishAction);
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
}

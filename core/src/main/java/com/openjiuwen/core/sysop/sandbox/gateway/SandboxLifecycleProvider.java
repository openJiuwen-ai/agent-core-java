/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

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
     * Internal parameter shared by the providers attached to one executable gateway generation.
     *
     * @since 0.1.19
     */
    String SANDBOX_PROVIDER_SCOPE_PARAM = "_ojw_sandbox_provider_scope";

    /**
     * Lifetime of the shared resolutions of one gateway isolation scope. A fresh instance also
     * distinguishes new create attempts from outstanding attempts of detached providers.
     *
     * @since 0.1.19
     */
    final class ProviderScope {
        private final ConcurrentMap<String, String> sharedSandboxIds = new ConcurrentHashMap<>();

        /**
         * Returns the IDs published for each shared backend, options and isolation key.
         *
         * @return published IDs keyed by the provider's shared backend, options and isolation key
         */
        public ConcurrentMap<String, String> sharedSandboxIds() {
            return sharedSandboxIds;
        }
    }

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
     * Signals that a provider publication write failed and its commit status could not be read
     * back. The physical sandbox may therefore already be the authoritative resident generation:
     * providers must fail the calling operation without issuing compensating physical deletion.
     * The original publication failure is available as {@link #getCause()}; a readback failure,
     * when present, is attached as a suppressed exception.
     *
     * @since 0.1.19
     */
    class PublicationCommitUnknownException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        PublicationCommitUnknownException(String message, Throwable publicationFailure,
                Throwable readbackFailure) {
            super(message, publicationFailure);
            if (readbackFailure != null) {
                addSuppressed(readbackFailure);
            }
        }
    }

    /**
     * Signals that publication was rejected because launcher compensation already owns the
     * physical target. No publication write or action ran for this attempt. This distinct typed
     * rejection extends the existing no-discard SPI signal so providers that already handle
     * {@link PublicationCommitUnknownException} cannot issue a second compensating DELETE.
     *
     * @since 0.1.19
     */
    final class PublicationTargetBusyException extends PublicationCommitUnknownException {
        private static final long serialVersionUID = 1L;

        PublicationTargetBusyException(String message) {
            super(message, null, null);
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
}

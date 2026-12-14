/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Standard guard hook: card-declaration-based whitelist plus sanitize-and-wrap
 * for everything else.
 *
 * <p>Stateless and thread-safe. Decision matrix (double consent):
 * exemption requires a {@code TRUE} card declaration (the application)
 * <b>and</b> a host-allowlist hit (the veto); {@code FALSE} and undeclared
 * ({@code null}) tools short-circuit to sanitize-and-wrap without consulting
 * the allowlist (no pardon power — undeclared results are always
 * guarded, local tools included). Oversized content is replaced by
 * the fail-closed placeholder. Serves as the mandatory chain tail when a
 * custom hook is configured.</p>
 *
 * @since 2026-12-04
 */
public final class TrustedCardToolResultGuardHook implements ToolResultGuardHook {
    private final UntrustedContentSanitizer sanitizer = new UntrustedContentSanitizer();
    private final UntrustedContentWrapper wrapper = new UntrustedContentWrapper();

    /**
     * Creates the standard hook with default sanitizer and wrapper settings.
     */
    public TrustedCardToolResultGuardHook() {
    }

    @Override
    public CompletionStage<ToolResultGuardHook.Decision> guard(ToolResultGuardHook.Request request) {
        if (request == null) {
            return CompletableFuture.completedFuture(
                    new ToolResultGuardHook.Decision(false, FAIL_CLOSED_PLACEHOLDER));
        }
        if (Boolean.TRUE.equals(request.isCardTrusted()) && request.isAllowlisted()) {
            return CompletableFuture.completedFuture(new ToolResultGuardHook.Decision(true, null));
        }
        SanitizeResult sanitized = sanitizer.sanitize(request.content());
        if (sanitized.isOverflow()) {
            return CompletableFuture.completedFuture(
                    new ToolResultGuardHook.Decision(false, FAIL_CLOSED_PLACEHOLDER));
        }
        String wrapped = wrapper.wrap(sanitized.content(), request.toolName());
        return CompletableFuture.completedFuture(
                new ToolResultGuardHook.Decision(false, wrapped, sanitized.matchCount()));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import com.openjiuwen.core.common.logging.Loggers;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Standard guard hook: card-declaration-based whitelist plus sanitize-and-wrap
 * for everything else.
 *
 * <p>Stateless and thread-safe. Decision pipeline, in order: exemption first
 * (an allowlist hit with a non-FALSE declaration — undeclared tools are
 * decided by the allowlist alone, declared ones need both checks, a
 * {@code FALSE} declaration is a hard veto the allowlist cannot overturn);
 * then the size gate (non-exempt content over the fixed 10 MiB limit fails
 * closed without scanning — the gate bounds the scan cost and is not
 * configurable); then sanitize-and-wrap. Oversized exempt content passes
 * through unmodified. Replaces entirely when a custom hook is configured;
 * the custom hook then owns the size gate too.</p>
 *
 * @since 2026-12-04
 */
public final class TrustedCardToolResultGuardHook implements ToolResultGuardHook {
    /** Fixed upper bound of scanned content (10 MiB); deliberately not configurable. */
    private static final int MAX_CONTENT_BYTES = 10 * 1024 * 1024;

    private final UntrustedContentSanitizer sanitizer =
            new UntrustedContentSanitizer(UntrustedContentSanitizer.DEFAULT_MARKER, MAX_CONTENT_BYTES);
    private final UntrustedContentWrapper wrapper = new UntrustedContentWrapper();

    /**
     * Creates the standard hook with the fixed content limit.
     */
    public TrustedCardToolResultGuardHook() {
    }

    @Override
    public CompletionStage<ToolResultGuardHook.Decision> guard(ToolResultGuardHook.Request request) {
        if (request == null) {
            return CompletableFuture.completedFuture(
                    new ToolResultGuardHook.Decision(false, FAIL_CLOSED_PLACEHOLDER));
        }
        if (request.isAllowlisted() && !Boolean.FALSE.equals(request.isCardTrusted())) {
            return CompletableFuture.completedFuture(new ToolResultGuardHook.Decision(true, null));
        }
        String content = request.content();
        if (content.length() > MAX_CONTENT_BYTES) {
            Loggers.TOOL.warn("[tool_result_guard] toolCallId={} tool={} failClosed=true content-overflow length={}",
                    request.toolCallId(), request.toolName(), content.length());
            return CompletableFuture.completedFuture(new ToolResultGuardHook.Decision(false, null));
        }
        SanitizeResult sanitized = sanitizer.sanitize(content);
        if (sanitized.isOverflow()) {
            return CompletableFuture.completedFuture(
                    new ToolResultGuardHook.Decision(false, FAIL_CLOSED_PLACEHOLDER));
        }
        String wrapped = wrapper.wrap(sanitized.content(), request.toolName());
        return CompletableFuture.completedFuture(
                new ToolResultGuardHook.Decision(false, wrapped, sanitized.matchCount()));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import java.util.concurrent.CompletionStage;

/**
 * Guard hook deciding how a tool result enters the LLM context.
 *
 * <p>Extension point: hosts may chain a custom hook in front of the standard
 * implementation ({@link TrustedCardToolResultGuardHook}); the framework
 * wires the standard hook as the tail of the chain, so a custom hook that
 * always delegates keeps card-based whitelist semantics. Contract:</p>
 *
 * <ul>
 *   <li>Implementations must be stateless or thread-safe: {@code guard} may
 *       be invoked concurrently.</li>
 *   <li>Any exception or timeout on the returned stage is turned into a
 *       fail-closed placeholder by the processor; a decision with
 *       {@code trusted=false} and blank {@code guardedContent} is illegal
 *       and treated the same way.</li>
 *   <li>Chained hooks keep the {@code next} reference final; chains are
 *       immutable after assembly.</li>
 * </ul>
 *
 * @since 2026-12-04
 */
public interface ToolResultGuardHook {
    /** Fail-closed placeholder replacing tool results when guarding fails. */
    String FAIL_CLOSED_PLACEHOLDER = "[工具结果已隔离：防护钩子处理异常]";

    /**
     * Guards one tool result.
     *
     * @param request guard request with tool identity, card declaration, and content
     * @return decision: trusted results pass through; distrusted results carry
     *         the sanitized and wrapped text
     */
    CompletionStage<ToolResultGuardHook.Decision> guard(ToolResultGuardHook.Request request);

    /**
     * Guard request for one tool result.
     *
     * @param toolName resolved tool name; empty when unresolvable
     * @param toolCallId tool call identifier; empty for multimodal messages
     * @param isCardTrusted three-state card declaration ({@code null} = undeclared):
     *        the exemption <b>application</b>, not the exemption fact
     * @param isAllowlisted host-allowlist verdict (the veto): exemption requires
     *        {@code isCardTrusted == TRUE} <b>and</b> {@code isAllowlisted == true}
     *        (double consent); not consulted for {@code FALSE} or
     *        undeclared tools (no pardon power)
     * @param content tool-result original text
     */
    record Request(String toolName, String toolCallId, Boolean isCardTrusted, boolean isAllowlisted,
            String content) {
    }

    /**
     * Guard decision for one tool result.
     *
     * @param isTrusted {@code true} passes the original content through
     * @param guardedContent sanitized and wrapped text for distrusted
     *        results; ignored when {@code trusted} is {@code true}
     * @param sanitizeHits number of forged boundary-tag fragments replaced
     *        while producing {@code guardedContent}; {@code 0} when the
     *        decision did not run the sanitizer (exemption, placeholder,
     *        or a custom hook without hit reporting)
     */
    record Decision(boolean isTrusted, String guardedContent, int sanitizeHits) {
        /**
         * Compact form for decisions without sanitize-hit reporting.
         *
         * @param isTrusted {@code true} passes the original content through
         * @param guardedContent sanitized and wrapped text
         */
        public Decision(boolean isTrusted, String guardedContent) {
            this(isTrusted, guardedContent, 0);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import java.util.concurrent.CompletionStage;

/**
 * Guard hook deciding how a tool result enters the LLM context: the
 * exemption verdict, the size gate, and the sanitize-and-wrap pipeline all
 * live in the hook (replacement semantics — a custom hook takes over the
 * whole decision pipeline, the size gate included).
 *
 * <p>Extension point: hosts may configure a custom hook replacing the
 * standard implementation ({@link TrustedCardToolResultGuardHook}, which
 * the assembling host auto-fills when no custom hook is set). Contract:</p>
 *
 * <ul>
 *   <li>Implementations must be stateless or thread-safe: {@code guard} may
 *       be invoked concurrently.</li>
 *   <li>Any exception or timeout on the returned stage is turned into a
 *       fail-closed placeholder by the processor; a decision with
 *       {@code trusted=false} and blank {@code guardedContent} means
 *       fail-closed — the processor materializes the placeholder.</li>
 *   <li>A custom hook owns the size gate: bound the content it processes,
 *       or oversized results reach the sanitize/wrap pipeline with no
 *       bound but the invocation timeout.</li>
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
     *        {@code TRUE} is the exemption application (still needs the
     *        allowlist hit — dual validation), {@code FALSE} is a hard veto
     *        (guarded regardless of the allowlist)
     * @param isAllowlisted host-allowlist verdict: an allowlist hit exempts
     *        an undeclared tool on its own and completes the dual validation
     *        for a {@code TRUE} declaration; never overrides {@code FALSE}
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

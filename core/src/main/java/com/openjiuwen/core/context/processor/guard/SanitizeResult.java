/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

/**
 * Outcome of one sanitize pass over a tool-result content (FEAT-070).
 *
 * @param content    sanitized text; identical to the input when nothing
 *                   matched or when {@code isOverflow} is {@code true}
 * @param matchCount number of forged boundary-tag fragments replaced by
 *                   the marker
 * @param isOverflow {@code true} when the input exceeded the scan limit and
 *                   must be handled by the fail-closed path downstream
 * @since 2026-12-04
 */
public record SanitizeResult(String content, int matchCount, boolean isOverflow) {
    /**
     * Builds an unchanged result.
     *
     * @param content original content
     * @return result with zero matches and no overflow
     */
    static SanitizeResult unchanged(String content) {
        return new SanitizeResult(content, 0, false);
    }

    /**
     * Builds an overflow result; content passes through untouched and the
     * caller must apply fail-closed semantics.
     *
     * @param content original content
     * @return result flagged as overflow
     */
    static SanitizeResult overflow(String content) {
        return new SanitizeResult(content, 0, true);
    }
}

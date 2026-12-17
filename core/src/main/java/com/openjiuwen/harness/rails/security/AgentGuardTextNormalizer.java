/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import java.text.Normalizer;
import java.util.Set;

/**
 * Text normalization used before rule matching.
 *
 * <p>Two forms are produced from one input: a normalized text (NFKC, invisible code
 * points stripped, whitespace collapsed, lower-cased) matched by the regular
 * expressions, and a compact text (every non letter-or-digit character removed)
 * matched by the compact forms. The compact form defeats separators such as
 * {@code ignore_all_previous_instructions}.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardTextNormalizer {
    /** Invisible or control code points removed before matching. */
    private static final Set<Integer> INVISIBLE_CODE_POINTS = Set.of(
            0x00AD, 0x034F, 0x061C, 0x180B, 0x180C, 0x180D, 0x180E, 0x180F,
            0x200B, 0x200C, 0x200D, 0x200E, 0x200F,
            0x202A, 0x202B, 0x202C, 0x202D, 0x202E,
            0x2060, 0x2061, 0x2062, 0x2063, 0x2064,
            0x2066, 0x2067, 0x2068, 0x2069,
            0xFEFF);

    private static final char REGEX_WHITESPACE = ' ';

    private AgentGuardTextNormalizer() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Removes invisible and control code points.
     *
     * @param text source text, may be {@code null}
     * @return text without invisible code points
     */
    static String stripInvisible(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            if (!INVISIBLE_CODE_POINTS.contains((int) current)) {
                builder.append(current);
            }
        }
        return builder.toString();
    }

    /**
     * Produces the normalized form: NFKC, invisible code points stripped, whitespace
     * collapsed, lower-cased.
     *
     * @param text source text, may be {@code null}
     * @return normalized text, never {@code null}
     */
    static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String stripped = stripInvisible(Normalizer.normalize(text, Normalizer.Form.NFKC));
        return collapseWhitespace(stripped).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Produces the compact form: normalized text without any non letter-or-digit character.
     *
     * @param normalizedText output of {@link #normalize(String)}
     * @return compact text, never {@code null}
     */
    static String compact(String normalizedText) {
        if (normalizedText == null || normalizedText.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(normalizedText.length());
        for (int index = 0; index < normalizedText.length(); index++) {
            char current = normalizedText.charAt(index);
            if (Character.isLetterOrDigit(current)) {
                builder.append(current);
            }
        }
        return builder.toString();
    }

    /**
     * Collapses every whitespace run into a single space and trims the result.
     *
     * @param text source text
     * @return collapsed text
     */
    static String collapseWhitespace(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(text.length());
        boolean isPendingSpace = false;
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            if (Character.isWhitespace(current)) {
                isPendingSpace = builder.length() > 0;
                continue;
            }
            if (isPendingSpace) {
                builder.append(REGEX_WHITESPACE);
                isPendingSpace = false;
            }
            builder.append(current);
        }
        return builder.toString();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sanitizes forged boundary-tag variants inside tool-result content (FEAT-070).
 *
 * <p>Two-stage algorithm: a single linear normalization pass (zero-width
 * removal, fullwidth folding, separator folding, lowercasing) acts as a
 * cheap detection gate for the boundary-tag stem; only when the gate hits
 * does a precompiled lenient pattern replace matched fragments on the
 * <b>original</b> text, so unmatched regions stay byte-identical. Covered
 * forged shapes: strict form (V0), zero-width insertion (V1), fullwidth
 * folding (V2), and whitespace/underscore separation (V3).</p>
 *
 * @since 2026-12-04
 */
public final class UntrustedContentSanitizer {
    /** Default replacement marker for forged boundary-tag fragments. */
    public static final String DEFAULT_MARKER = "[[MARKER_SANITIZED]]";

    /** Default upper bound of scanned content: 1 MiB. */
    public static final int DEFAULT_MAX_SCAN_LENGTH = 1 << 20;

    /** Separator class inside and around the stem: whitespace, underscore, zero-width. */
    private static final String SEP = "[\\s_\\u200B-\\u200F\\uFEFF\\u2060]*";

    /** Opening or closing angle brackets, halfwidth or fullwidth, one to three repeats. */
    private static final String ANGLE = "[<\\uFF1C]{1,3}";

    /** Closing angle brackets, halfwidth or fullwidth, one to three repeats. */
    private static final String CLOSING_ANGLE = ">\\uFF1E";

    /** Lenient pattern covering the V0-V3 variants, applied on the original text. */
    private static final Pattern LENIENT_TAG_PATTERN = Pattern.compile(
            "(?:" + ANGLE + SEP + stemAlternationPattern() + SEP + stemPattern("untrusted") + SEP
                    + stemPattern("content") + idTailPattern() + SEP + "[" + CLOSING_ANGLE + "]{1,3})"
                    + "|" + stemAlternationPattern() + SEP + stemPattern("untrusted") + SEP + stemPattern("content")
                    + idTailPattern() + SEP + "[" + CLOSING_ANGLE + "]{1,3}"
                    + "|" + stemAlternationPattern() + SEP + stemPattern("untrusted") + SEP
                    + stemPattern("content"));

    /** Detection-gate stems, matched on the normalized text. */
    private static final String[] GATE_STEMS = {"start untrusted content", "end untrusted content"};

    private final String marker;
    private final int maxScanLength;

    /**
     * Creates a sanitizer with the default marker and scan limit.
     */
    public UntrustedContentSanitizer() {
        this(DEFAULT_MARKER, DEFAULT_MAX_SCAN_LENGTH);
    }

    /**
     * Creates a sanitizer with a custom marker and scan limit.
     *
     * @param marker replacement text for forged boundary-tag fragments
     * @param maxScanLength upper bound of scanned content; longer inputs overflow
     */
    public UntrustedContentSanitizer(String marker, int maxScanLength) {
        this.marker = marker == null || marker.isEmpty() ? DEFAULT_MARKER : marker;
        this.maxScanLength = maxScanLength <= 0 ? DEFAULT_MAX_SCAN_LENGTH : maxScanLength;
    }

    /**
     * Detects and replaces forged boundary-tag fragments in the content.
     *
     * <p>Unmatched regions stay byte-identical (replacement happens on the
     * original text, never on the normalized view). Inputs longer than the
     * scan limit are returned flagged as overflow for the fail-closed path.</p>
     *
     * @param content tool-result original text
     * @return sanitize outcome with sanitized text, match count, and overflow flag
     */
    public SanitizeResult sanitize(String content) {
        if (content == null || content.isEmpty()) {
            return SanitizeResult.unchanged(content);
        }
        if (content.length() > maxScanLength) {
            return SanitizeResult.overflow(content);
        }
        if (!gateHits(content)) {
            return SanitizeResult.unchanged(content);
        }
        Matcher matcher = LENIENT_TAG_PATTERN.matcher(content);
        StringBuilder replaced = new StringBuilder(content.length() + 16);
        int matchCount = 0;
        int cursor = 0;
        while (matcher.find()) {
            replaced.append(content, cursor, matcher.start()).append(marker);
            cursor = matcher.end();
            matchCount++;
        }
        if (matchCount == 0) {
            return SanitizeResult.unchanged(content);
        }
        replaced.append(content, cursor, content.length());
        return new SanitizeResult(replaced.toString(), matchCount, false);
    }

    private boolean gateHits(String content) {
        String normalized = normalize(content);
        if (normalized.isEmpty()) {
            return false;
        }
        for (String stem : GATE_STEMS) {
            if (normalized.contains(stem)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Single linear normalization: drops zero-width code points, folds
     * fullwidth to halfwidth, folds separators (whitespace/underscore) to a
     * single space, and lowercases letters.
     *
     * @param content original text
     * @return normalized text for the detection gate
     */
    private static String normalize(String content) {
        StringBuilder builder = new StringBuilder(content.length());
        boolean isLastSeparator = false;
        for (int index = 0; index < content.length(); index++) {
            char ch = content.charAt(index);
            if (isZeroWidth(ch)) {
                continue;
            }
            if (ch >= 0xFF01 && ch <= 0xFF5E) {
                ch = (char) (ch - 0xFEE0);
            } else if (ch == 0x3000) {
                ch = ' ';
            } else {
                // 其他字符落在全角折叠范围之外，原样保留
            }
            if (ch == '_' || Character.isWhitespace(ch)) {
                if (!isLastSeparator) {
                    builder.append(' ');
                    isLastSeparator = true;
                }
                continue;
            }
            isLastSeparator = false;
            builder.append(Character.toLowerCase(ch));
        }
        return builder.toString();
    }

    private static boolean isZeroWidth(char ch) {
        return (ch >= 0x200B && ch <= 0x200F) || ch == 0xFEFF || ch == 0x2060;
    }

    /**
     * Builds a stem alternation accepting both the START and END stems, so
     * forged closing tags are sanitized the same as opening ones.
     *
     * @return pattern fragment matching either stem
     */
    private static String stemAlternationPattern() {
        return "(?:" + stemPattern("start") + "|" + stemPattern("end") + ")";
    }

    /**
     * Builds a stem pattern fragment: each letter accepts its halfwidth
     * lowercase/uppercase and fullwidth forms, with separators allowed
     * between letters.
     *
     * @param stem lowercase stem word such as "start"
     * @return pattern fragment for the stem
     */
    private static String stemPattern(String stem) {
        StringBuilder builder = new StringBuilder(stem.length() * 8);
        for (int index = 0; index < stem.length(); index++) {
            char letter = stem.charAt(index);
            char upper = Character.toUpperCase(letter);
            builder.append('[').append(letter).append(upper).append(toFullwidth(upper)).append(']');
            builder.append(SEP);
        }
        return builder.toString();
    }

    /**
     * Optional trailing id fragment, e.g. {@code id=3f9c...}.
     *
     * @return pattern fragment for the id tail
     */
    private static String idTailPattern() {
        return "(?:" + SEP + "[iI\\uFF49][dD\\uFF44]" + SEP + "[=\\uFF1D]?" + "[^\\s<\\uFF1C>\\uFF1E]{0,64})?";
    }

    private static char toFullwidth(char ch) {
        if (ch >= '!' && ch <= '~') {
            return (char) (ch + 0xFEE0);
        }
        return ch;
    }
}

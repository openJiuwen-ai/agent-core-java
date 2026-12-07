/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sanitizes forged boundary-tag variants inside tool-result content.
 *
 * <p>Two-stage algorithm: a single linear normalization pass (zero-width
 * removal, fullwidth folding, separator removal, lowercasing) acts as a
 * cheap detection gate for the boundary-tag stem; only when the gate hits
 * does a precompiled lenient pattern replace matched fragments on the
 * <b>original</b> text, so unmatched regions stay byte-identical. The gate
 * matches the compact stem (separators dropped), and the pattern accepts
 * every letter and separator shape the gate folds, so both stages stay
 * symmetric: a hit on one side never passes through unmatched on the other.
 * Covered forged shapes: strict form (V0), zero-width insertion (V1),
 * fullwidth folding (V2), and whitespace/underscore separation (V3,
 * including letter-level separation). A gate hit the pattern cannot replace
 * is a drift between the two stages: {@link #sanitize} throws instead of
 * returning the text, and the guard pipeline degrades that message to the
 * fail-closed placeholder — a detected forgery is never silently released.</p>
 *
 * @since 2026-12-04
 */
public final class UntrustedContentSanitizer {
    /** Default replacement marker for forged boundary-tag fragments. */
    public static final String DEFAULT_MARKER = "[[MARKER_SANITIZED]]";

    /** Default upper bound of scanned content: 1 MiB. */
    public static final int DEFAULT_MAX_SCAN_LENGTH = 1 << 20;

    /**
     * Separator class inside and around the stem: Unicode whitespace (via the
     * UNICODE_CHARACTER_CLASS flag on the pattern), underscore in both widths,
     * zero-width, and the control separators normalize() drops — kept
     * symmetric with the gate's separator set.
     */
    private static final String SEP = "[\\s_\\u001C-\\u001F\\u200B-\\u200F\\uFEFF\\u2060\\uFF3F]*";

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
                    + stemPattern("content"), Pattern.UNICODE_CHARACTER_CLASS);

    /** Detection-gate stems, matched against the compact normalized text. */
    private static final String[] GATE_STEMS = {"startuntrustedcontent", "enduntrustedcontent"};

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
     * @throws IllegalStateException when the detection gate hit but the pattern
     *         replaced nothing (gate/pattern drift); the guard pipeline
     *         degrades this self-exception to the fail-closed placeholder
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
            throw new IllegalStateException("gate/pattern drift: the detection gate hit but the lenient"
                    + " pattern found no replaceable fragment (content length=" + content.length() + ")");
        }
        replaced.append(content, cursor, content.length());
        return new SanitizeResult(replaced.toString(), matchCount, false);
    }

    private boolean gateHits(String content) {
        String compact = normalize(content);
        if (compact.isEmpty()) {
            return false;
        }
        for (String stem : GATE_STEMS) {
            if (compact.contains(stem)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Single linear normalization: drops zero-width code points and
     * separators, folds fullwidth to halfwidth, and lowercases letters. The
     * result is compact — every separator shape is removed, so a stem split
     * by any separator mix still matches, mirroring the lenient pattern.
     *
     * @param content original text
     * @return compact normalized text for the detection gate
     */
    private static String normalize(String content) {
        StringBuilder builder = new StringBuilder(content.length());
        for (int index = 0; index < content.length(); index++) {
            char ch = content.charAt(index);
            if (isZeroWidth(ch)) {
                continue;
            }
            if (ch >= 0xFF01 && ch <= 0xFF5E) {
                ch = (char) (ch - 0xFEE0);
            }
            if (isSeparator(ch)) {
                continue;
            }
            builder.append(Character.toLowerCase(ch));
        }
        return builder.toString();
    }

    private static boolean isZeroWidth(char ch) {
        return (ch >= 0x200B && ch <= 0x200F) || ch == 0xFEFF || ch == 0x2060;
    }

    /**
     * Separator check mirroring the pattern's separator class: underscore,
     * Java whitespace, and the non-breaking spaces that regex Unicode
     * whitespace also accepts, so gate and pattern agree on one set.
     *
     * @param ch character to test
     * @return whether the character is treated as a separator
     */
    private static boolean isSeparator(char ch) {
        return ch == '_' || ch == 0x00A0 || ch == 0x2007 || ch == 0x202F || Character.isWhitespace(ch);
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
     * lowercase/uppercase and both fullwidth forms, with separators allowed
     * between letters.
     *
     * @param stem lowercase stem word such as "start"
     * @return pattern fragment for the stem
     */
    private static String stemPattern(String stem) {
        StringBuilder builder = new StringBuilder(stem.length() * 8);
        for (int index = 0; index < stem.length(); index++) {
            builder.append(letterClass(stem.charAt(index)));
            builder.append(SEP);
        }
        return builder.toString();
    }

    /**
     * Builds one letter's character class: the halfwidth lowercase/uppercase
     * pair and both fullwidth forms — exactly the shapes normalize() folds
     * into that letter, so gate hits are always replaceable.
     *
     * @param letter lowercase stem letter
     * @return character class covering the letter's forged shapes
     */
    private static String letterClass(char letter) {
        char upper = Character.toUpperCase(letter);
        return "[" + letter + upper + toFullwidth(upper) + toFullwidth(letter) + "]";
    }

    /**
     * Optional trailing id fragment, e.g. {@code id=3f9c...}.
     *
     * @return pattern fragment for the id tail
     */
    private static String idTailPattern() {
        return "(?:" + SEP + letterClass('i') + letterClass('d') + SEP + "[=\\uFF1D]?"
                + "[^\\s<\\uFF1C>\\uFF1E]{0,64})?";
    }

    private static char toFullwidth(char ch) {
        if (ch >= '!' && ch <= '~') {
            return (char) (ch + 0xFEE0);
        }
        return ch;
    }
}

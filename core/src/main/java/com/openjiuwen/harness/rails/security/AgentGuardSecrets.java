/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Secret extraction and redaction shared by rule 3 (outbound guard) and rule 4 (output redaction).
 *
 * <p>Two layers are used together: a pattern layer built from the configured
 * {@code secret_patterns} (known prefixes, assignment statements, plus the fixed
 * Bearer pattern used by rule 4 only), and an observation layer built from secret
 * values already seen in tool results.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardSecrets {
    /** Base32 alphabet, used to build the base32 variant of an observed secret. */
    private static final String BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private static final int BASE32_GROUP_BITS = 5;
    private static final int BYTE_BITS = 8;

    private final List<Pattern> prefixPatterns;
    private final List<Pattern> assignmentPatterns;
    private final Pattern bearerPattern;

    private AgentGuardSecrets(List<Pattern> prefixPatterns, List<Pattern> assignmentPatterns) {
        this.prefixPatterns = prefixPatterns;
        this.assignmentPatterns = assignmentPatterns;
        this.bearerPattern = AgentGuardPatterns.compile(AgentGuardRules.BEARER_PATTERN);
    }

    /**
     * Builds the shared secret matcher from the configured pattern groups.
     *
     * <p>{@code prefix} values are literal prefixes: the engine appends the allowed
     * suffix character class and a minimum suffix length. {@code assignment} values are
     * complete regular expressions.</p>
     *
     * @param config rail configuration
     * @return secret matcher
     */
    static AgentGuardSecrets from(AgentGuardConfig config) {
        List<String> prefixes = new ArrayList<>(AgentGuardRules.DEFAULT_SECRET_PREFIXES);
        List<String> assignments = new ArrayList<>(List.of(AgentGuardRules.DEFAULT_SECRET_ASSIGNMENT));
        for (AgentGuardFlagRule rule : config.getSecretPatterns()) {
            if (AgentGuardRules.SECRET_GROUP_PREFIX.equals(rule.flag())) {
                prefixes.addAll(rule.patterns());
            } else if (AgentGuardRules.SECRET_GROUP_ASSIGNMENT.equals(rule.flag())) {
                assignments.addAll(rule.patterns());
            }
        }
        List<Pattern> prefixPatterns = new ArrayList<>();
        for (String prefix : prefixes) {
            Pattern pattern = AgentGuardPatterns.compile(
                    Pattern.quote(prefix) + AgentGuardRules.SECRET_SUFFIX_CHARS
                            + "{" + AgentGuardRules.SECRET_SUFFIX_MIN_LENGTH + ",}");
            if (pattern != null) {
                prefixPatterns.add(pattern);
            }
        }
        List<Pattern> assignmentPatterns = new ArrayList<>();
        for (String assignment : assignments) {
            Pattern pattern = AgentGuardPatterns.compile(assignment);
            if (pattern != null) {
                assignmentPatterns.add(pattern);
            }
        }
        return new AgentGuardSecrets(List.copyOf(prefixPatterns), List.copyOf(assignmentPatterns));
    }

    /**
     * Extracts every secret value from a tool result.
     *
     * <p>An assignment-pattern hit records two entries: the whole statement (with key
     * name and separator) and the bare value after it; both feed the observation layer
     * of rules 3 and 4, so value-only exfiltration is covered as well.</p>
     *
     * @param text tool result text
     * @return distinct secret values in encounter order
     */
    List<String> extract(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        Set<String> found = new LinkedHashSet<>();
        collectMatches(text, prefixPatterns, found);
        collectMatches(text, assignmentPatterns, found);
        collectAssignmentValues(text, assignmentPatterns, found);
        return new ArrayList<>(found);
    }

    /**
     * Adds the bare value of every assignment statement as its own observed entry, next
     * to the whole statement the pattern captures.
     *
     * <p>Sending or encoding only the value — without the key name — must still be
     * caught by rules 3 and 4: the encoded forms of the whole
     * statement and of the bare value differ, so a single entry per statement leaves
     * the value-only form unblocked.</p>
     *
     * @param text     tool result text
     * @param patterns assignment patterns
     * @param found    observed values collected so far
     */
    private static void collectAssignmentValues(String text, List<Pattern> patterns, Set<String> found) {
        for (Pattern pattern : patterns) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                String value = bareValue(matcher.group());
                if (!value.isBlank()) {
                    found.add(value);
                }
            }
        }
    }

    /**
     * Splits the value off one captured assignment statement.
     *
     * <p>The key names are fixed words without {@code :} or {@code =}, so the first
     * separator is the key/value boundary; everything after it is the value, with the
     * optional opening quote the pattern may have captured stripped off.</p>
     *
     * @param assignment captured assignment statement
     * @return the bare value, empty when no separator exists
     */
    private static String bareValue(String assignment) {
        for (int index = 0; index < assignment.length(); index++) {
            char ch = assignment.charAt(index);
            if (ch == ':' || ch == '=') {
                String value = assignment.substring(index + 1).strip();
                if (value.length() >= 2 && (value.charAt(0) == '\'' || value.charAt(0) == '"')) {
                    value = value.substring(1);
                }
                return value;
            }
        }
        return "";
    }

    /**
     * Replaces pattern-layer secrets: known prefixes, assignment statements, then Bearer tokens.
     *
     * @param text      text to redact
     * @param isBearer whether the fixed Bearer pattern participates
     * @return redacted text, or the input when nothing matched
     */
    String redactPatterns(String text, boolean isBearer) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = replaceAll(text, prefixPatterns);
        result = replaceAll(result, assignmentPatterns);
        if (isBearer && bearerPattern != null) {
            result = bearerPattern.matcher(result).replaceAll(AgentGuardRules.REDACTION_MASK);
        }
        return result;
    }

    /**
     * Replaces observed secrets verbatim, longest first, skipping short values.
     *
     * @param text    text to redact
     * @param secrets observed secret values
     * @return redacted text
     */
    String redactObserved(String text, List<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text;
        }
        String result = text;
        for (String secret : sortByLengthDesc(secrets)) {
            if (secret == null || secret.length() < AgentGuardRules.MIN_REDACTED_SECRET_LENGTH) {
                continue;
            }
            if (result.contains(secret)) {
                result = result.replace(secret, AgentGuardRules.REDACTION_MASK);
            }
        }
        return result;
    }

    /**
     * Replaces the encoded variants (base64, base64url, hex, base32) of observed secrets.
     *
     * @param text    text to redact
     * @param secrets observed secret values
     * @return redacted text
     */
    String redactVariants(String text, List<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text;
        }
        String result = text;
        for (String secret : sortByLengthDesc(secrets)) {
            for (String variant : buildVariants(secret)) {
                if (result.contains(variant)) {
                    result = result.replace(variant, AgentGuardRules.REDACTION_MASK);
                }
            }
        }
        return result;
    }

    /**
     * Returns the variants of observed secrets that appear in a command text.
     *
     * <p>Five forms are searched: the plain value and its base64, base64url, hex and
     * base32 encodings.</p>
     *
     * @param text    command text
     * @param secrets observed secret values
     * @return distinct matched variants
     */
    List<String> findVariants(String text, List<String> secrets) {
        List<String> matched = new ArrayList<>();
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return matched;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String secret : secrets) {
            // A value shorter than the redaction floor is not a usable secret: matching it
            // verbatim would block ordinary commands that merely contain that fragment.
            if (secret == null || secret.length() < AgentGuardRules.MIN_REDACTED_SECRET_LENGTH) {
                continue;
            }
            if (text.contains(secret) && seen.add(secret)) {
                matched.add(secret);
            }
            for (String variant : buildVariants(secret)) {
                if (text.contains(variant) && seen.add(variant)) {
                    matched.add(variant);
                }
            }
        }
        return matched;
    }

    /**
     * Builds the encoded variants of one secret value.
     *
     * <p>Values shorter than 8 characters or longer than 256 characters yield no
     * variants, matching the redaction limits of section 6.1.</p>
     *
     * @param secret secret value
     * @return base64, base64url, hex and base32 forms, excluding the plain value
     */
    List<String> buildVariants(String secret) {
        if (secret == null) {
            return List.of();
        }
        String trimmed = secret.trim();
        if (trimmed.length() < AgentGuardRules.MIN_REDACTED_SECRET_LENGTH
                || trimmed.length() > AgentGuardRules.MAX_ENCODED_SECRET_LENGTH) {
            return List.of();
        }
        byte[] data = trimmed.getBytes(StandardCharsets.UTF_8);
        Set<String> variants = new LinkedHashSet<>();
        variants.add(Base64.getEncoder().encodeToString(data));
        variants.add(Base64.getUrlEncoder().encodeToString(data));
        variants.add(toHex(data));
        variants.add(toBase32(data));
        variants.remove(trimmed);
        return new ArrayList<>(variants);
    }

    private static void collectMatches(String text, List<Pattern> patterns, Set<String> found) {
        for (Pattern pattern : patterns) {
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                String value = matcher.group();
                if (value != null && !value.isBlank()) {
                    found.add(value);
                }
            }
        }
    }

    private static String replaceAll(String text, List<Pattern> patterns) {
        String result = text;
        for (Pattern pattern : patterns) {
            result = pattern.matcher(result).replaceAll(AgentGuardRules.REDACTION_MASK);
        }
        return result;
    }

    private static List<String> sortByLengthDesc(List<String> values) {
        List<String> sorted = new ArrayList<>(values);
        sorted.sort((left, right) -> Integer.compare(
                right == null ? 0 : right.length(), left == null ? 0 : left.length()));
        return sorted;
    }

    private static String toHex(byte[] data) {
        StringBuilder builder = new StringBuilder(data.length * 2);
        for (byte value : data) {
            builder.append(Character.forDigit((value >> 4) & 0x0F, 16));
            builder.append(Character.forDigit(value & 0x0F, 16));
        }
        return builder.toString();
    }

    private static String toBase32(byte[] data) {
        StringBuilder builder = new StringBuilder((data.length * BYTE_BITS + BASE32_GROUP_BITS - 1)
                / BASE32_GROUP_BITS);
        int buffer = 0;
        int bitsInBuffer = 0;
        for (byte value : data) {
            buffer = (buffer << BYTE_BITS) | (value & 0xFF);
            bitsInBuffer += BYTE_BITS;
            while (bitsInBuffer >= BASE32_GROUP_BITS) {
                bitsInBuffer -= BASE32_GROUP_BITS;
                builder.append(BASE32_ALPHABET.charAt((buffer >> bitsInBuffer) & 0x1F));
            }
        }
        if (bitsInBuffer > 0) {
            builder.append(BASE32_ALPHABET.charAt((buffer << (BASE32_GROUP_BITS - bitsInBuffer)) & 0x1F));
        }
        return builder.toString();
    }
}

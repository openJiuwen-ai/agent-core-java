/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Last-line data-loss-prevention scan for text that leaves the process.
 *
 * <p>This is a mitigation, not the primary boundary: the primary boundary is
 * that credentials never enter a model context in the first place. The scanner
 * catches accidental leakage in memory writes, delivery text and logs.</p>
 *
 * <p>Findings never contain the matched secret.</p>
 *
 * @since 0.1.17
 */
public final class DlpScanner {

    private static final Pattern PRIVATE_KEY = Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{12,}");
    private static final Pattern API_KEY = Pattern.compile("(?i)\\b(api[_-]?key|secret[_-]?key|access[_-]?token)"
            + "\\s*[:=]\\s*[A-Za-z0-9._~+/=-]{12,}");
    private static final Pattern CREDENTIAL_HANDLE = Pattern.compile("cred://[A-Za-z0-9._-]+");
    private static final Pattern PRIVATE_IP = Pattern.compile("\\b(10\\.\\d{1,3}|192\\.168\\.\\d{1,3}"
            + "|172\\.(1[6-9]|2\\d|3[01])\\.\\d{1,3})\\.\\d{1,3}\\b");
    private static final Pattern PRIVATE_PATH = Pattern.compile("(?i)(/home/[^\\s]+|/root/[^\\s]+"
            + "|[A-Z]:\\\\Users\\\\[^\\s]+)");

    /**
     * Scan text.
     *
     * @param text text to scan; {@code null} scans as clean
     * @return findings; empty when clean
     */
    public List<Finding> scan(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>();
        addIfMatch(findings, "private_key", PRIVATE_KEY, text);
        addIfMatch(findings, "bearer_token", BEARER, text);
        addIfMatch(findings, "api_key", API_KEY, text);
        addIfMatch(findings, "credential_handle", CREDENTIAL_HANDLE, text);
        addIfMatch(findings, "private_ip", PRIVATE_IP, text);
        addIfMatch(findings, "private_path", PRIVATE_PATH, text);
        return List.copyOf(findings);
    }

    /**
     * Whether the text contains at least one finding.
     *
     * @param text text to scan
     * @return {@code true} when a finding exists
     */
    public boolean isSensitive(String text) {
        return !scan(text).isEmpty();
    }

    /**
     * Replace sensitive spans with stable markers.
     *
     * <p>Used before text reaches an external memory provider or a log sink.</p>
     *
     * @param text text to redact; {@code null} is returned as-is
     * @return redacted text
     */
    public String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String redacted = text;
        redacted = PRIVATE_KEY.matcher(redacted).replaceAll("[redacted:private_key]");
        redacted = BEARER.matcher(redacted).replaceAll("[redacted:bearer_token]");
        redacted = API_KEY.matcher(redacted).replaceAll("[redacted:api_key]");
        redacted = CREDENTIAL_HANDLE.matcher(redacted).replaceAll("[redacted:credential_handle]");
        redacted = PRIVATE_IP.matcher(redacted).replaceAll("[redacted:private_ip]");
        redacted = PRIVATE_PATH.matcher(redacted).replaceAll("[redacted:private_path]");
        return redacted;
    }

    private static void addIfMatch(List<Finding> findings, String kind, Pattern pattern, String text) {
        if (pattern.matcher(text).find()) {
            findings.add(new Finding(kind, "matched pattern " + kind));
        }
    }

    /**
     * One finding; never contains the matched value.
     *
     * @param kind finding kind
     * @param detail description without the secret
     */
    public record Finding(String kind, String detail) {
    }
}

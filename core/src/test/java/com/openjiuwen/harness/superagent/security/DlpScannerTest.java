/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class DlpScannerTest {

    private final DlpScanner scanner = new DlpScanner();

    @Test
    void cleanTextHasNoFindings() {
        String text = "The build finished successfully at noon.";

        assertThat(scanner.scan(text)).isEmpty();
        assertThat(scanner.isSensitive(text)).isFalse();
        assertThat(scanner.redact(text)).isEqualTo(text);
    }

    @Test
    void nullAndBlankTextScanAsClean() {
        assertThat(scanner.scan(null)).isEmpty();
        assertThat(scanner.scan("   ")).isEmpty();
        assertThat(scanner.isSensitive(null)).isFalse();
    }

    @ParameterizedTest
    @MethodSource("sensitivePatterns")
    void detectsEachSensitivePattern(String text, String expectedKind) {
        assertThat(scanner.scan(text))
                .extracting(DlpScanner.Finding::kind)
                .containsExactly(expectedKind);
        assertThat(scanner.isSensitive(text)).isTrue();
    }

    @Test
    void findingsNeverContainTheMatchedSecret() {
        String secret = "abcdefghijklmnop1234";

        List<DlpScanner.Finding> findings = scanner.scan("Authorization: Bearer " + secret);

        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).kind()).isEqualTo("bearer_token");
        assertThat(findings.get(0).detail())
                .contains("matched pattern")
                .doesNotContain(secret);
    }

    @Test
    void multipleKindsAreReportedInOneScan() {
        List<DlpScanner.Finding> findings =
                scanner.scan("deploy to 192.168.10.4 with cred://deploy-cred");

        assertThat(findings)
                .extracting(DlpScanner.Finding::kind)
                .containsExactlyInAnyOrder("private_ip", "credential_handle");
    }

    @Test
    void redactReplacesSensitiveSpansWithStableMarkers() {
        String redacted = scanner.redact(
                "Authorization: Bearer abcdefghijklmnop1234 via cred://prod-db-cred");

        assertThat(redacted)
                .contains("[redacted:bearer_token]")
                .contains("[redacted:credential_handle]")
                .doesNotContain("abcdefghijklmnop1234")
                .doesNotContain("cred://prod-db-cred");
    }

    @Test
    void redactHandlesNullOrEmptyText() {
        assertThat(scanner.redact(null)).isNull();
        assertThat(scanner.redact("")).isEmpty();
    }

    static Stream<Arguments> sensitivePatterns() {
        return Stream.of(
                Arguments.of("-----BEGIN RSA PRIVATE KEY-----", "private_key"),
                Arguments.of("Authorization: Bearer abcdefghijklmnop1234", "bearer_token"),
                Arguments.of("api_key=abcdefghijklmnop1234", "api_key"),
                Arguments.of("lookup cred://prod-db-cred first", "credential_handle"),
                Arguments.of("reach 10.12.0.7 directly", "private_ip"),
                Arguments.of("open /home/alice/notes.txt", "private_path"),
                Arguments.of("open C:\\Users\\alice\\notes.txt", "private_path"));
    }
}

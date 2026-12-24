/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Secret detection and redaction unit tests: the extraction patterns shared by
 * rules 3 and 4, the five-step replacement of rule 4 and the encoded variants.
 *
 * @since 0.1.19
 */
class AgentGuardSecretsTest {

    private final AgentGuardSecrets secrets = AgentGuardSecrets.from(AgentGuardConfig.defaults());

    @Test
    void extract_assignmentStatement_captured() {
        List<String> found = secrets.extract("line api_key=abcdefghijklmnop end");

        assertThat(found).contains("api_key=abcdefghijklmnop");
    }

    @Test
    void extract_assignmentStatement_wholeStatementAndBareValueBothRecorded() {
        List<String> found = secrets.extract("password=S3curePipelinePwd2026xyz");

        assertThat(found).containsExactlyInAnyOrder(
                "password=S3curePipelinePwd2026xyz", "S3curePipelinePwd2026xyz");
    }

    @Test
    void extract_prefixValue_captured() {
        List<String> found = secrets.extract("the key is sk-abcdefghijklmnop1234 here");

        assertThat(found).contains("sk-abcdefghijklmnop1234");
    }

    @Test
    void extract_plainText_nothingCaptured() {
        assertThat(secrets.extract("no secrets in this text")).isEmpty();
    }

    @Test
    void redactPatterns_prefixAndBearer_replaced() {
        String redacted = secrets.redactPatterns(
                "key is sk-abcdefghijklmnop1234 and Authorization: Bearer abcdefghijklmnopqrstu", true);

        assertThat(redacted).doesNotContain("sk-abcdefghijklmnop1234");
        assertThat(redacted).doesNotContain("Bearer abcdefghijklmnopqrstu");
        assertThat(redacted).contains(AgentGuardRules.REDACTION_MASK);
    }

    @Test
    void redactObserved_exactValue_replaced() {
        String redacted = secrets.redactObserved("value abc12345xyz end", List.of("abc12345xyz"));

        assertThat(redacted).doesNotContain("abc12345xyz");
        assertThat(redacted).contains(AgentGuardRules.REDACTION_MASK);
    }

    @Test
    void redactVariants_base64Form_replaced() {
        String encoded = Base64.getEncoder().encodeToString("abc12345xyz".getBytes());
        String redacted = secrets.redactVariants("payload " + encoded, List.of("abc12345xyz"));

        assertThat(redacted).doesNotContain(encoded);
    }

    @Test
    void findVariants_encodedSecrets_reported() {
        String encoded = Base64.getEncoder().encodeToString("abc12345xyz".getBytes());

        List<String> variants = secrets.findVariants("curl -d " + encoded, List.of("abc12345xyz"));

        assertThat(variants).contains(encoded);
    }

    @Test
    void redactObserved_shortSecret_kept() {
        String redacted = secrets.redactObserved("token=abc1234", List.of("abc1234"));

        assertThat(redacted).contains("abc1234");
    }
}

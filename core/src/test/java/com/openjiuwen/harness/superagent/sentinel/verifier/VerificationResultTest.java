/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.verifier;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VerificationResultTest {

    @Test
    void onlyAcceptCountsAsAccepted() {
        assertThat(new VerificationResult.Accept(List.of()).accepted()).isTrue();
        assertThat(new VerificationResult.Reject(List.of("check"), List.of()).accepted()).isFalse();
        assertThat(new VerificationResult.Unverifiable("no checks").accepted()).isFalse();
    }

    @Test
    void acceptCopiesEvidenceAndDefaultsNullToEmpty() {
        List<String> evidence = new ArrayList<>(List.of("PASS build"));
        VerificationResult.Accept accept = new VerificationResult.Accept(evidence);
        evidence.add("PASS extra");

        assertThat(accept.evidence()).containsExactly("PASS build");
        assertThatThrownBy(() -> accept.evidence().add("PASS injected"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(new VerificationResult.Accept(null).evidence()).isEmpty();
    }

    @Test
    void rejectDefaultsNullListsToEmpty() {
        VerificationResult.Reject reject = new VerificationResult.Reject(null, null);

        assertThat(reject.missing()).isEmpty();
        assertThat(reject.evidence()).isEmpty();
    }

    @Test
    void unverifiableRequiresAReason() {
        assertThatThrownBy(() -> new VerificationResult.Unverifiable(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("reason");
        assertThat(new VerificationResult.Unverifiable("manual check").reason()).isEqualTo("manual check");
    }
}

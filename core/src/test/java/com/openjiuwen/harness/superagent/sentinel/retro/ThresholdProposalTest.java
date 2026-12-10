/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.retro;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ThresholdProposalTest {

    private static final Instant AT = Instant.parse("2026-11-18T10:00:00Z");

    @ParameterizedTest
    @NullAndEmptySource
    void blankDetectorIdIsRejected(String detectorId) {
        assertThatThrownBy(() -> new ThresholdProposal(detectorId, 3.0d, 3.75d, "reason", 2, AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("detectorId");
    }

    @ParameterizedTest
    @ValueSource(strings = {" "})
    void whitespaceDetectorIdIsRejected(String detectorId) {
        assertThatThrownBy(() -> new ThresholdProposal(detectorId, 3.0d, 3.75d, "reason", 2, AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("detectorId");
    }

    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY})
    void nonFiniteCurrentValueIsRejected(double value) {
        assertThatThrownBy(() -> new ThresholdProposal("loop-fingerprint", value, 6.0d, "reason", 2, AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finite");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void nonPositiveSampleSizeIsRejected(int sampleSize) {
        assertThatThrownBy(() -> new ThresholdProposal("loop-fingerprint", 5.0d, 6.25d, "reason", sampleSize,
                AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sampleSize");
    }

    @Test
    void missingTimestampFallsBackToNowAndComponentsAreKept() {
        ThresholdProposal proposal = new ThresholdProposal("budget-burn", 3.0d, 3.75d, "reason", 4, null);

        assertThat(proposal.detectorId()).isEqualTo("budget-burn");
        assertThat(proposal.currentValue()).isEqualTo(3.0d);
        assertThat(proposal.proposedValue()).isEqualTo(3.75d);
        assertThat(proposal.reason()).isEqualTo("reason");
        assertThat(proposal.sampleSize()).isEqualTo(4);
        assertThat(proposal.createdAt()).isNotNull();
    }
}

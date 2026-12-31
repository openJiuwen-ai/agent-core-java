/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StallSignalTest {

    private static final Instant AT = Instant.parse("2026-11-18T10:00:00Z");

    @ParameterizedTest
    @NullAndEmptySource
    void blankDetectorIdIsRejected(String detectorId) {
        assertThatThrownBy(() -> new StallSignal(detectorId, Severity.SUSPECT, "evidence", AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("detectorId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"  "})
    void whitespaceDetectorIdIsRejected(String detectorId) {
        assertThatThrownBy(() -> new StallSignal(detectorId, Severity.SUSPECT, "evidence", AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("detectorId");
    }

    @Test
    void missingSeverityDefaultsToSuspect() {
        StallSignal signal = new StallSignal("loop-fingerprint", null, "evidence", AT);

        assertThat(signal.severity()).isEqualTo(Severity.SUSPECT);
    }

    @Test
    void missingTimestampFallsBackToNow() {
        StallSignal signal = new StallSignal("loop-fingerprint", Severity.STALLED, "evidence", null);

        assertThat(signal.at()).isNotNull();
    }

    @Test
    void componentsAreExposedVerbatim() {
        StallSignal signal = new StallSignal("budget-burn", Severity.SUSPECT, "ratio high", AT);

        assertThat(signal.detectorId()).isEqualTo("budget-burn");
        assertThat(signal.severity()).isEqualTo(Severity.SUSPECT);
        assertThat(signal.evidence()).isEqualTo("ratio high");
        assertThat(signal.at()).isEqualTo(AT);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.detectors;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.sentinel.Severity;
import com.openjiuwen.harness.superagent.sentinel.StallSignal;
import com.openjiuwen.harness.superagent.sentinel.WorkerObservation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoopFingerprintDetectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final ProgressContract CONTRACT = new ProgressContract("task-1", List.of(),
            Duration.ofMinutes(10), ProgressContract.ActionScope.empty(),
            ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");

    @Test
    void justBelowDefaultThresholdDoesNotFire() {
        LoopFingerprintDetector detector = new LoopFingerprintDetector();

        assertThat(detector.id()).isEqualTo(LoopFingerprintDetector.ID);
        assertThat(detector.evaluate(observation(WorkerState.RUNNING, 4, null), CONTRACT)).isEmpty();
    }

    @Test
    void exactlyAtThresholdFiresStalled() {
        LoopFingerprintDetector detector = new LoopFingerprintDetector();

        Optional<StallSignal> signal = detector.evaluate(observation(WorkerState.RUNNING, 5, "shell"), CONTRACT);

        assertThat(signal).isPresent();
        assertThat(signal.get().severity()).isEqualTo(Severity.STALLED);
        assertThat(signal.get().detectorId()).isEqualTo(LoopFingerprintDetector.ID);
        assertThat(signal.get().evidence())
                .contains("repeated 5 times").contains("threshold 5").contains("current tool shell");
    }

    @Test
    void evidenceOmitsTheToolWhenItIsUnknown() {
        LoopFingerprintDetector detector = new LoopFingerprintDetector(2);

        StallSignal signal = detector.evaluate(observation(WorkerState.RUNNING, 2, null), CONTRACT).orElseThrow();

        assertThat(signal.evidence()).doesNotContain("current tool");
        assertThat(signal.evidence()).contains("repeated 2 times");
    }

    @Test
    void aboveThresholdFiresWithActualRepetitionCount() {
        LoopFingerprintDetector detector = new LoopFingerprintDetector(2);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, 9, "grep"), CONTRACT).get().evidence())
                .contains("repeated 9 times");
    }

    @Test
    void terminalWorkerIsNeverReported() {
        LoopFingerprintDetector detector = new LoopFingerprintDetector(2);

        assertThat(detector.evaluate(observation(WorkerState.STALLED, 99, "shell"), CONTRACT)).isEmpty();
    }

    @Test
    void thresholdOfTwoIsTheLowestAcceptedValue() {
        LoopFingerprintDetector detector = new LoopFingerprintDetector(2);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, 2, null), CONTRACT)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(ints = {-3, 0, 1})
    void thresholdBelowTwoIsRejected(int threshold) {
        assertThatThrownBy(() -> new LoopFingerprintDetector(threshold))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold");
    }

    private static WorkerObservation observation(WorkerState state, int repeats, String currentTool) {
        return new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, state, 0, repeats, 0, 1.0d,
                Duration.ZERO, Duration.ofMinutes(10), List.of(), List.of(), currentTool, 1, 0.0d, NOW);
    }
}

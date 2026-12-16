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

class InfraDetectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final ProgressContract CONTRACT = new ProgressContract("task-1", List.of(),
            Duration.ofMinutes(10), ProgressContract.ActionScope.empty(),
            ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");

    @Test
    void defaultThresholdIsThreeConsecutiveErrors() {
        InfraDetector detector = new InfraDetector(InfraDetector.DEFAULT_THRESHOLD);

        assertThat(detector.id()).isEqualTo(InfraDetector.ID);
        assertThat(detector.evaluate(observation(WorkerState.RUNNING, 2), CONTRACT)).isEmpty();
        assertThat(detector.evaluate(observation(WorkerState.RUNNING, 3), CONTRACT)).isPresent();
    }

    @Test
    void errorsAtThresholdFireStalled() {
        InfraDetector detector = new InfraDetector(3);

        Optional<StallSignal> signal = detector.evaluate(observation(WorkerState.RUNNING, 3), CONTRACT);

        assertThat(signal).isPresent();
        assertThat(signal.get().severity()).isEqualTo(Severity.STALLED);
        assertThat(signal.get().evidence()).isEqualTo("3 consecutive model errors (threshold 3)");
        assertThat(signal.get().detectorId()).isEqualTo(InfraDetector.ID);
    }

    @Test
    void errorsAboveThresholdFireWithActualCount() {
        InfraDetector detector = new InfraDetector(2);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, 7), CONTRACT).get().evidence())
                .contains("7 consecutive model errors");
    }

    @Test
    void terminalWorkerIsNeverReported() {
        InfraDetector detector = new InfraDetector(1);

        assertThat(detector.evaluate(observation(WorkerState.CANCELLED, 10), CONTRACT)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void nonPositiveThresholdIsRejected(int threshold) {
        assertThatThrownBy(() -> new InfraDetector(threshold))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold");
    }

    private static WorkerObservation observation(WorkerState state, int consecutiveModelErrors) {
        return new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, state, 0, 0, consecutiveModelErrors, 1.0d,
                Duration.ZERO, Duration.ofMinutes(10), List.of(), List.of(), null, 1, 0.0d, NOW);
    }
}

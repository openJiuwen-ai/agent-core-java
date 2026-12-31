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

class ArtifactStagnationDetectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final ProgressContract CONTRACT = new ProgressContract("task-1", List.of(),
            Duration.ofMinutes(10), ProgressContract.ActionScope.empty(),
            ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");

    @Test
    void defaultThresholdMatchesDeclaredConstant() {
        ArtifactStagnationDetector detector = new ArtifactStagnationDetector();

        assertThat(detector.id()).isEqualTo(ArtifactStagnationDetector.ID);
        assertThat(detector.evaluate(observation(ArtifactStagnationDetector.DEFAULT_THRESHOLD - 1), CONTRACT))
                .isEmpty();
        assertThat(detector.evaluate(observation(ArtifactStagnationDetector.DEFAULT_THRESHOLD), CONTRACT))
                .isPresent();
    }

    @Test
    void justBelowThresholdDoesNotFire() {
        ArtifactStagnationDetector detector = new ArtifactStagnationDetector(12);

        assertThat(detector.evaluate(observation(11), CONTRACT)).isEmpty();
    }

    @Test
    void exactlyAtThresholdFiresStalledWithEvidence() {
        ArtifactStagnationDetector detector = new ArtifactStagnationDetector(12);

        Optional<StallSignal> signal = detector.evaluate(observation(12), CONTRACT);

        assertThat(signal).isPresent();
        assertThat(signal.get().detectorId()).isEqualTo(ArtifactStagnationDetector.ID);
        assertThat(signal.get().severity()).isEqualTo(Severity.STALLED);
        assertThat(signal.get().evidence()).isEqualTo("12 steps without a new artifact (threshold 12)");
        assertThat(signal.get().at()).isNotNull();
    }

    @Test
    void aboveThresholdStillFires() {
        ArtifactStagnationDetector detector = new ArtifactStagnationDetector(3);

        assertThat(detector.evaluate(observation(25), CONTRACT).get().evidence())
                .contains("25 steps").contains("threshold 3");
    }

    @Test
    void readOnlyContractNeverFires() {
        ArtifactStagnationDetector detector = new ArtifactStagnationDetector(1);
        ProgressContract readOnly = new ProgressContract("task-1", List.of(), Duration.ofMinutes(10),
                ProgressContract.ActionScope.empty(), ProgressContract.Reversibility.READ_ONLY, "done");

        assertThat(detector.evaluate(observation(99), readOnly)).isEmpty();
    }

    @Test
    void terminalWorkerIsNeverReported() {
        ArtifactStagnationDetector detector = new ArtifactStagnationDetector(1);

        assertThat(detector.evaluate(observation(WorkerState.COMPLETED, 99), CONTRACT)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {-5, 0})
    void nonPositiveThresholdIsRejected(int threshold) {
        assertThatThrownBy(() -> new ArtifactStagnationDetector(threshold))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold");
    }

    private static WorkerObservation observation(int stepsSinceLastArtifact) {
        return observation(WorkerState.RUNNING, stepsSinceLastArtifact);
    }

    private static WorkerObservation observation(WorkerState state, int stepsSinceLastArtifact) {
        return new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, state, stepsSinceLastArtifact, 0, 0, 1.0d,
                Duration.ZERO, Duration.ofMinutes(10), List.of(), List.of(), null, 1, 0.0d, NOW);
    }
}

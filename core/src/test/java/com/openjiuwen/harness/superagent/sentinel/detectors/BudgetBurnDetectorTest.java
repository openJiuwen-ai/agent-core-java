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

class BudgetBurnDetectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final ProgressContract CONTRACT = new ProgressContract("task-1", List.of(),
            Duration.ofMinutes(10), ProgressContract.ActionScope.empty(),
            ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");

    @Test
    void defaultThresholdsMatchDeclaredConstants() {
        BudgetBurnDetector detector = new BudgetBurnDetector();

        assertThat(detector.id()).isEqualTo(BudgetBurnDetector.ID);
        assertThat(BudgetBurnDetector.DEFAULT_RATIO).isEqualTo(3.0d);
        assertThat(BudgetBurnDetector.DEFAULT_TICKS).isEqualTo(3);
    }

    @Test
    void ratioAtThresholdDoesNotFire() {
        BudgetBurnDetector detector = new BudgetBurnDetector(3.0d, 1);

        assertThat(detector.evaluate(observation("w-1", 3.0d), CONTRACT)).isEmpty();
    }

    @Test
    void ratioAboveThresholdNeedsConsecutiveTicks() {
        BudgetBurnDetector detector = new BudgetBurnDetector(3.0d, 3);

        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();
        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();

        Optional<StallSignal> signal = detector.evaluate(observation("w-1", 4.0d), CONTRACT);

        assertThat(signal).isPresent();
        assertThat(signal.get().detectorId()).isEqualTo(BudgetBurnDetector.ID);
        assertThat(signal.get().severity()).isEqualTo(Severity.SUSPECT);
        assertThat(signal.get().evidence())
                .contains("4.00").contains("above 3.0").contains("for 3 ticks");
    }

    @Test
    void droppingBackToThresholdResetsTheConsecutiveCount() {
        BudgetBurnDetector detector = new BudgetBurnDetector(3.0d, 3);

        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.evaluate(observation("w-1", 3.0d), CONTRACT);

        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();
        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();
        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isPresent();
    }

    @Test
    void countsAreIsolatedPerWorker() {
        BudgetBurnDetector detector = new BudgetBurnDetector(3.0d, 3);

        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.evaluate(observation("w-2", 4.0d), CONTRACT);

        assertThat(detector.evaluate(observation("w-2", 4.0d), CONTRACT)).isEmpty();
        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT).get().evidence())
                .contains("for 3 ticks");
    }

    @Test
    void terminalObservationClearsTheCount() {
        BudgetBurnDetector detector = new BudgetBurnDetector(3.0d, 3);

        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        assertThat(detector.evaluate(observation(WorkerState.FAILED, "w-1", 4.0d), CONTRACT)).isEmpty();

        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();
    }

    @Test
    void forgetClearsTheCountForOneWorker() {
        BudgetBurnDetector detector = new BudgetBurnDetector(3.0d, 3);

        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.evaluate(observation("w-1", 4.0d), CONTRACT);
        detector.forget("w-1");

        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();
        detector.forget(null);
        assertThat(detector.evaluate(observation("w-1", 4.0d), CONTRACT)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0d, -2.0d, Double.NaN, Double.POSITIVE_INFINITY})
    void nonPositiveOrNonFiniteRatioThresholdIsRejected(double ratio) {
        assertThatThrownBy(() -> new BudgetBurnDetector(ratio, 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ratioThreshold");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void nonPositiveTickCountIsRejected(int ticks) {
        assertThatThrownBy(() -> new BudgetBurnDetector(3.0d, ticks))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ticks");
    }

    private static WorkerObservation observation(String workerId, double ratio) {
        return observation(WorkerState.RUNNING, workerId, ratio);
    }

    private static WorkerObservation observation(WorkerState state, String workerId, double ratio) {
        return new WorkerObservation(workerId, WorkerKind.SOLO_AGENT, state, 0, 0, 0, ratio,
                Duration.ZERO, Duration.ofMinutes(10), List.of(), List.of(), null, 1, 0.0d, NOW);
    }
}

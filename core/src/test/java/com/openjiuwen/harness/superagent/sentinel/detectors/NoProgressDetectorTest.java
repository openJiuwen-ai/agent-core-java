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

class NoProgressDetectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Duration DEADLINE = Duration.ofMinutes(10);

    @Test
    void justBelowHalfDeadlineDoesNotFire() {
        NoProgressDetector detector = new NoProgressDetector();

        assertThat(detector.id()).isEqualTo(NoProgressDetector.ID);
        assertThat(detector.evaluate(observation(WorkerState.RUNNING, Duration.ofSeconds(299), List.of()),
                contract(List.of()))).isEmpty();
    }

    @Test
    void exactlyAtHalfDeadlineFiresSuspect() {
        NoProgressDetector detector = new NoProgressDetector();

        Optional<StallSignal> signal = detector.evaluate(
                observation(WorkerState.RUNNING, Duration.ofMinutes(5), List.of()), contract(List.of()));

        assertThat(signal).isPresent();
        assertThat(signal.get().severity()).isEqualTo(Severity.SUSPECT);
        assertThat(signal.get().detectorId()).isEqualTo(NoProgressDetector.ID);
        assertThat(signal.get().evidence()).contains("no milestone for 300s").contains("window 300s");
    }

    @Test
    void fullDeadlineWindowFiresOnlyAtTheDeadline() {
        NoProgressDetector detector = new NoProgressDetector(1.0d);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, Duration.ofMillis(599_999), List.of()),
                contract(List.of()))).isEmpty();
        assertThat(detector.evaluate(observation(WorkerState.RUNNING, DEADLINE, List.of()),
                contract(List.of()))).isPresent();
    }

    @Test
    void completedMilestonesSuppressTheSignal() {
        NoProgressDetector detector = new NoProgressDetector();
        List<ProgressContract.Milestone> milestones = List.of(
                new ProgressContract.Milestone("locate", "file found"),
                new ProgressContract.Milestone("modify", "change applied"));

        assertThat(detector.evaluate(
                observation(WorkerState.RUNNING, Duration.ofMinutes(8), List.of("locate", "modify")),
                contract(milestones))).isEmpty();
    }

    @Test
    void partiallyCompletedMilestonesDoNotSuppressTheSignal() {
        NoProgressDetector detector = new NoProgressDetector();
        List<ProgressContract.Milestone> milestones = List.of(
                new ProgressContract.Milestone("locate", "file found"),
                new ProgressContract.Milestone("modify", "change applied"));

        assertThat(detector.evaluate(
                observation(WorkerState.RUNNING, Duration.ofMinutes(8), List.of("locate")),
                contract(milestones))).isPresent();
    }

    @Test
    void emptyMilestoneListIsNotTreatedAsAllDone() {
        NoProgressDetector detector = new NoProgressDetector();

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, Duration.ofMinutes(8), List.of()),
                contract(List.of()))).isPresent();
    }

    @Test
    void terminalWorkerIsNeverReported() {
        NoProgressDetector detector = new NoProgressDetector();

        assertThat(detector.evaluate(observation(WorkerState.COMPLETED, Duration.ofHours(2), List.of()),
                contract(List.of()))).isEmpty();
    }

    @Test
    void zeroWidthWindowStaysSilent() {
        NoProgressDetector detector = new NoProgressDetector(0.0001d);
        ProgressContract shortContract = new ProgressContract("task-1", List.of(), Duration.ofMillis(1),
                ProgressContract.ActionScope.empty(), ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, Duration.ofSeconds(10), List.of()),
                shortContract)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0d, -0.5d, 1.0001d, Double.NaN})
    void windowRatioOutsideOpenClosedUnitIntervalIsRejected(double ratio) {
        assertThatThrownBy(() -> new NoProgressDetector(ratio))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("windowRatio");
    }

    private static ProgressContract contract(List<ProgressContract.Milestone> milestones) {
        return new ProgressContract("task-1", milestones, DEADLINE, ProgressContract.ActionScope.empty(),
                ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");
    }

    private static WorkerObservation observation(WorkerState state, Duration sinceLastMilestone,
                                                 List<String> completedMilestones) {
        return new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, state, 0, 0, 0, 1.0d,
                sinceLastMilestone, Duration.ofMinutes(10), List.of(), completedMilestones, null, 1, 0.0d, NOW);
    }
}

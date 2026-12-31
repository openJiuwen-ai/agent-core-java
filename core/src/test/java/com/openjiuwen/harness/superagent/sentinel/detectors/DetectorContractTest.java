/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.detectors;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.sentinel.LivenessDetector;
import com.openjiuwen.harness.superagent.sentinel.WorkerObservation;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class DetectorContractTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    private static final List<LivenessDetector> DETECTORS = List.of(
            new LoopFingerprintDetector(),
            new ArtifactStagnationDetector(),
            new BudgetBurnDetector(),
            new NoProgressDetector(),
            new InfraDetector(),
            new ScopeViolationDetector(null));

    @Test
    void everyDetectorExposesItsStableIdentifier() {
        assertThat(DETECTORS).extracting(LivenessDetector::id).containsExactly(
                LoopFingerprintDetector.ID,
                ArtifactStagnationDetector.ID,
                BudgetBurnDetector.ID,
                NoProgressDetector.ID,
                InfraDetector.ID,
                ScopeViolationDetector.ID);
        assertThat(DETECTORS).extracting(LivenessDetector::id).doesNotHaveDuplicates();
    }

    @Test
    void healthyObservationProducesNoSignalAndNeverNull() {
        WorkerObservation healthy = new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, WorkerState.RUNNING,
                0, 0, 0, 1.0d, Duration.ZERO, Duration.ofMinutes(2), List.of("src/Main.java"), List.of(),
                "shell", 1, 0.5d, NOW);

        for (LivenessDetector detector : DETECTORS) {
            Optional<?> signal = detector.evaluate(healthy, contract());
            assertThat(signal).as(detector.id()).isEmpty();
        }
    }

    @Test
    void terminalObservationNeverProducesASignal() {
        WorkerObservation terminal = new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, WorkerState.COMPLETED,
                99, 99, 99, 99.0d, Duration.ofHours(5), Duration.ofHours(6),
                List.of("C:/outside/evil.txt"), List.of(), "shell", 1, 0.0d, NOW);

        for (LivenessDetector detector : DETECTORS) {
            assertThat(detector.evaluate(terminal, contract())).as(detector.id()).isEmpty();
        }
    }

    private static ProgressContract contract() {
        return new ProgressContract("task-1", List.of(), Duration.ofMinutes(10),
                ProgressContract.ActionScope.empty(), ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");
    }
}

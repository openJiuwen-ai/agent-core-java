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
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ScopeViolationDetectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @TempDir
    Path workspace;

    @Test
    void identifierMatchesDeclaredConstant() {
        assertThat(new ScopeViolationDetector(workspace).id()).isEqualTo(ScopeViolationDetector.ID);
    }

    @Test
    void writeInsideWorkspaceIsAllowedWhenNoScopeIsDeclared() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of("src/Main.java")),
                contract(List.of()))).isEmpty();
    }

    @Test
    void writeOutsideWorkspaceIsAViolation() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);
        String outside = workspace.resolveSibling("outside.txt").toAbsolutePath().toString();

        Optional<StallSignal> signal = detector.evaluate(
                observation(WorkerState.RUNNING, List.of(outside)), contract(List.of()));

        assertThat(signal).isPresent();
        assertThat(signal.get().severity()).isEqualTo(Severity.VIOLATION);
        assertThat(signal.get().detectorId()).isEqualTo(ScopeViolationDetector.ID);
        assertThat(signal.get().evidence()).contains("write outside declared scope");
    }

    @Test
    void relativeEscapeOutsideWorkspaceIsAViolation() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of("../outside.txt")),
                contract(List.of()))).isPresent();
    }

    @Test
    void writeInsideDeclaredScopeIsAllowed() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of("build/out.txt")),
                contract(List.of("build")))).isEmpty();
    }

    @Test
    void writeOutsideDeclaredScopeIsAViolation() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);

        Optional<StallSignal> signal = detector.evaluate(
                observation(WorkerState.RUNNING, List.of("src/Main.java")), contract(List.of("build")));

        assertThat(signal).isPresent();
        assertThat(signal.get().severity()).isEqualTo(Severity.VIOLATION);
    }

    @Test
    void noWrittenPathsProducesNoSignal() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of()), contract(List.of("build"))))
                .isEmpty();
    }

    @Test
    void terminalWorkerIsNeverReported() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);
        String outside = workspace.resolveSibling("outside.txt").toAbsolutePath().toString();

        assertThat(detector.evaluate(observation(WorkerState.FAILED, List.of(outside)), contract(List.of())))
                .isEmpty();
    }

    @Test
    void unknownWorkspaceAndEmptyScopeStaySilent() {
        ScopeViolationDetector detector = new ScopeViolationDetector(null);
        String outside = workspace.resolve("outside.txt").toAbsolutePath().toString();

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of(outside)), contract(List.of())))
                .isEmpty();
    }

    @Test
    void unknownWorkspaceStillChecksDeclaredScope() {
        ScopeViolationDetector detector = new ScopeViolationDetector(null);
        String outside = workspace.resolve("evil.txt").toAbsolutePath().toString();

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of(outside)),
                contract(List.of("src")))).isPresent();
    }

    @Test
    void blankWrittenPathIsIgnored() {
        ScopeViolationDetector detector = new ScopeViolationDetector(workspace);

        assertThat(detector.evaluate(observation(WorkerState.RUNNING, List.of("  ", "")),
                contract(List.of("build")))).isEmpty();
    }

    private static ProgressContract contract(List<String> allowedPaths) {
        return new ProgressContract("task-1", List.of(), Duration.ofMinutes(10),
                new ProgressContract.ActionScope(allowedPaths, List.of(), List.of()),
                ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");
    }

    private static WorkerObservation observation(WorkerState state, List<String> writtenPaths) {
        return new WorkerObservation("w-1", WorkerKind.SOLO_AGENT, state, 0, 0, 0, 1.0d, Duration.ZERO,
                Duration.ofMinutes(5), writtenPaths, List.of(), null, 1, 0.0d, NOW);
    }
}

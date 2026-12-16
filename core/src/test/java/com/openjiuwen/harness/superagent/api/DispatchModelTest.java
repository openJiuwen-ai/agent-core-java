/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DispatchModelTest {

    @TempDir
    Path workspace;

    @Test
    void workerSpecCopiesMutableInputs() {
        List<String> tools = new ArrayList<>(List.of("exec"));
        Map<String, Object> metadata = Map.of("k", "v");
        WorkerSpec spec = new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "fix login",
                workspace, "fix the login page", tools, "code", null, metadata);

        tools.add("bash");

        assertThat(spec.allowedTools()).containsExactly("exec");
        assertThat(spec.metadata()).containsEntry("k", "v");
    }

    @Test
    void workerSpecRejectsInvalidInput() {
        assertThatThrownBy(() -> new WorkerSpec("", WorkerKind.SOLO_AGENT, "t",
                workspace, "task", List.of(), null, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workerId");
        assertThatThrownBy(() -> new WorkerSpec("w", WorkerKind.SOLO_AGENT, "t",
                Path.of("relative"), "task", List.of(), null, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute");
    }

    @Test
    void terminalStatesAreRecognised() {
        assertThat(WorkerState.COMPLETED.isTerminal()).isTrue();
        assertThat(WorkerState.FAILED.isTerminal()).isTrue();
        assertThat(WorkerState.CANCELLED.isTerminal()).isTrue();
        assertThat(WorkerState.STALLED.isTerminal()).isTrue();
        assertThat(WorkerState.RUNNING.isTerminal()).isFalse();
        assertThat(WorkerState.QUEUED.isTerminal()).isFalse();
    }

    @Test
    void contractAppliesDefaultsAndRejectsBadDeadline() {
        ProgressContract contract = new ProgressContract("task-1", null,
                Duration.ofMinutes(10), null, null, "tests pass");

        assertThat(contract.milestones()).isEmpty();
        assertThat(contract.allowedScope()).isEqualTo(ProgressContract.ActionScope.empty());
        assertThat(contract.maxReversibility()).isEqualTo(ProgressContract.Reversibility.LOCAL_UNCOMMITTED);

        assertThatThrownBy(() -> new ProgressContract("task-1", List.of(),
                Duration.ZERO, null, null, "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deadline");
    }

    @Test
    void dispatchResultDistinguishesAdmission() {
        assertThat(DispatchResult.accepted("w-1").isAdmitted()).isTrue();
        assertThat(DispatchResult.queued("w-1", "3").isAdmitted()).isTrue();

        DispatchResult rejected = DispatchResult.rejected(DispatchResult.RejectReason.WRITE_CONFLICT,
                "w-2 touches src/main/A.java");
        assertThat(rejected.isAdmitted()).isFalse();
        assertThat(rejected.reason()).isEqualTo(DispatchResult.RejectReason.WRITE_CONFLICT);
        assertThat(rejected.workerId()).isNull();
    }

    @Test
    void decisionsCarryReasonForAudit() {
        DispatchDecision.Noop noop = new DispatchDecision.Noop("nothing to do");
        assertThat(noop.reason()).isEqualTo("nothing to do");

        DispatchDecision.AskUser ask = new DispatchDecision.AskUser("which branch?", null, "ambiguous");
        assertThat(ask.options()).isEmpty();
    }
}

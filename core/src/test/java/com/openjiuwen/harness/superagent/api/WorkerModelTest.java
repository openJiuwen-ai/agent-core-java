/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerModelTest {

    private static final Instant STARTED_AT = Instant.parse("2026-11-20T09:00:00Z");
    private static final Instant UPDATED_AT = Instant.parse("2026-11-20T09:05:00Z");
    private static final Set<WorkerState> TERMINAL_STATES = Set.of(
            WorkerState.COMPLETED, WorkerState.FAILED, WorkerState.CANCELLED, WorkerState.STALLED);

    @TempDir
    Path workspace;

    @Test
    void workerSpecStripsTextualFields() {
        WorkerSpec spec = new WorkerSpec("  w-1  ", WorkerKind.SOLO_AGENT, "  fix login  ",
                workspace, "  fix the login page  ", List.of(), null, null, null);

        assertThat(spec.workerId()).isEqualTo("w-1");
        assertThat(spec.title()).isEqualTo("fix login");
        assertThat(spec.initialTask()).isEqualTo("fix the login page");
    }

    @Test
    void workerSpecRejectsBlankRequiredText() {
        assertThatThrownBy(() -> new WorkerSpec(null, WorkerKind.SOLO_AGENT, "t",
                workspace, "task", List.of(), null, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workerId");
        assertThatThrownBy(() -> new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "   ",
                workspace, "task", List.of(), null, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("title");
        assertThatThrownBy(() -> new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "t",
                workspace, "", List.of(), null, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("initialTask");
    }

    @Test
    void workerSpecRequiresKindAndAbsoluteWorkspace() {
        assertThatThrownBy(() -> new WorkerSpec("w-1", null, "t",
                workspace, "task", List.of(), null, null, Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("kind");
        assertThatThrownBy(() -> new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "t",
                null, "task", List.of(), null, null, Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("workspace");
        assertThatThrownBy(() -> new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "t",
                Path.of("relative"), "task", List.of(), null, null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute");
    }

    @Test
    void workerSpecCopiesCollectionsDefensively() {
        List<String> tools = new ArrayList<>(List.of("exec"));
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("lane", "fast");
        WorkerSpec spec = new WorkerSpec("w-1", WorkerKind.AGENT_TEAM, "team", workspace, "task",
                tools, "code", "default", metadata);

        tools.add("bash");
        metadata.put("injected", "value");

        assertThat(spec.allowedTools()).containsExactly("exec");
        assertThat(spec.metadata()).containsOnlyKeys("lane");
        assertThatThrownBy(() -> spec.allowedTools().add("write"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void workerSpecDefaultsNullCollectionsToEmpty() {
        WorkerSpec spec = new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "t", workspace, "task",
                null, null, null, null);

        assertThat(spec.allowedTools()).isEmpty();
        assertThat(spec.metadata()).isEmpty();
        assertThat(spec.modeProfile()).isNull();
        assertThat(spec.modelProfile()).isNull();
    }

    @Test
    void taskViewCopiesCollectionsDefensively() {
        TaskView defaults = new TaskView("task-1", "Fix login", WorkerState.CREATED, null, null,
                UPDATED_AT);
        assertThat(defaults.workerIds()).isEmpty();
        assertThat(defaults.artifacts()).isEmpty();

        List<String> workers = new ArrayList<>(List.of("w-1"));
        TaskView view = new TaskView("task-1", "Fix login", WorkerState.RUNNING, workers,
                List.of("reports/out.txt"), UPDATED_AT);
        workers.add("w-2");

        assertThat(view.workerIds()).containsExactly("w-1");
        assertThat(view.state()).isEqualTo(WorkerState.RUNNING);
        assertThat(view.updatedAt()).isEqualTo(UPDATED_AT);
        assertThatThrownBy(() -> view.artifacts().add("x"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void workerSnapshotExposesRecordContract() {
        WorkerSnapshot snapshot = new WorkerSnapshot("w-1", WorkerKind.AGENT_TEAM,
                WorkerState.WAITING_INPUT, "team", workspace, "task-1", "need approval",
                STARTED_AT, UPDATED_AT);
        WorkerSnapshot equal = new WorkerSnapshot("w-1", WorkerKind.AGENT_TEAM,
                WorkerState.WAITING_INPUT, "team", workspace, "task-1", "need approval",
                STARTED_AT, UPDATED_AT);

        assertThat(snapshot.kind()).isEqualTo(WorkerKind.AGENT_TEAM);
        assertThat(snapshot.state()).isEqualTo(WorkerState.WAITING_INPUT);
        assertThat(snapshot.taskId()).isEqualTo("task-1");
        assertThat(snapshot.lastMessage()).isEqualTo("need approval");
        assertThat(snapshot).isEqualTo(equal).hasSameHashCodeAs(equal);
    }

    @Test
    void workerKindDeclaresExecutionShapes() {
        assertThat(WorkerKind.values()).containsExactly(WorkerKind.SOLO_AGENT, WorkerKind.AGENT_TEAM);
        assertThat(WorkerKind.valueOf("AGENT_TEAM")).isEqualTo(WorkerKind.AGENT_TEAM);
    }

    @ParameterizedTest
    @EnumSource(WorkerState.class)
    void terminalFlagMatchesDocumentedTerminalStates(WorkerState state) {
        assertThat(state.isTerminal()).isEqualTo(TERMINAL_STATES.contains(state));
    }
}

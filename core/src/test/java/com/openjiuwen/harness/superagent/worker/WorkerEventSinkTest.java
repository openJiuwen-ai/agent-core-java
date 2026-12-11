/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.WorkerState;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerEventSinkTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void progressDefaultsNullArtifactsToImmutableEmptyList() {
        WorkerEventSink.WorkerProgress progress = new WorkerEventSink.WorkerProgress(
                "w1", WorkerState.RUNNING, "working", null, NOW);

        assertThat(progress.artifacts()).isEmpty();
        assertThatThrownBy(() -> progress.artifacts().add("x"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void progressCopiesArtifactsDefensively() {
        List<String> artifacts = new ArrayList<>(List.of("src/A.java"));
        WorkerEventSink.WorkerProgress progress = new WorkerEventSink.WorkerProgress(
                "w1", WorkerState.RUNNING, "working", artifacts, NOW);

        artifacts.add("src/B.java");

        assertThat(progress.artifacts()).containsExactly("src/A.java");
        assertThatThrownBy(() -> progress.artifacts().add("src/C.java"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void resultDefaultsNullArtifactsAndKeepsIdentity() {
        WorkerEventSink.WorkerResult result = new WorkerEventSink.WorkerResult(
                "w2", WorkerState.COMPLETED, "done", null, NOW, "task-2");

        assertThat(result.workerId()).isEqualTo("w2");
        assertThat(result.state()).isEqualTo(WorkerState.COMPLETED);
        assertThat(result.taskId()).isEqualTo("task-2");
        assertThat(result.artifacts()).isEmpty();
        assertThat(result.at()).isEqualTo(NOW);
    }

    @Test
    void approvalRequestDefaultsNullOptionsToEmptyList() {
        WorkerEventSink.ApprovalRequest request = new WorkerEventSink.ApprovalRequest(
                "w3", "deploy now?", null, NOW);

        assertThat(request.options()).isEmpty();
        assertThatThrownBy(() -> request.options().add("approve"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}

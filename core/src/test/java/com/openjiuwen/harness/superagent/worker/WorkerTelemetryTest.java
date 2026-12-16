/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerTelemetryTest {

    @Test
    void countersAccumulateAcrossCalls() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");

        telemetry.recordStep();
        telemetry.recordStep();
        telemetry.recordStep();
        telemetry.recordToolCall("fingerprint-a");
        telemetry.recordToolCall("fingerprint-b");
        telemetry.recordModelError();
        telemetry.recordArtifact();

        WorkerTelemetry.Snapshot snapshot = telemetry.snapshot();
        assertThat(snapshot.workerId()).isEqualTo("w1");
        assertThat(snapshot.steps()).isEqualTo(3);
        assertThat(snapshot.toolCalls()).isEqualTo(2);
        assertThat(snapshot.modelErrors()).isEqualTo(1);
        assertThat(snapshot.consecutiveModelErrors()).isEqualTo(1);
        assertThat(snapshot.artifacts()).isEqualTo(1);
    }

    @Test
    void consecutiveModelErrorsResetOnSuccessButTotalIsPreserved() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");
        telemetry.recordModelError();
        telemetry.recordModelError();
        assertThat(telemetry.snapshot().consecutiveModelErrors()).isEqualTo(2);

        telemetry.recordModelSuccess();
        assertThat(telemetry.snapshot().consecutiveModelErrors()).isZero();

        telemetry.recordModelError();
        WorkerTelemetry.Snapshot snapshot = telemetry.snapshot();
        assertThat(snapshot.consecutiveModelErrors()).isEqualTo(1);
        assertThat(snapshot.modelErrors()).isEqualTo(3);
    }

    @Test
    void repeatedFingerprintsCountOnlyConsecutiveRepeats() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");

        telemetry.recordToolCall("fp-a");
        telemetry.recordToolCall("fp-a");
        telemetry.recordToolCall("fp-a");
        assertThat(telemetry.snapshot().repeatedFingerprints()).isEqualTo(2);

        telemetry.recordToolCall("fp-b");
        assertThat(telemetry.snapshot().repeatedFingerprints()).isZero();

        telemetry.recordToolCall("fp-b");
        WorkerTelemetry.Snapshot snapshot = telemetry.snapshot();
        assertThat(snapshot.repeatedFingerprints()).isEqualTo(1);
        assertThat(snapshot.toolCalls()).isEqualTo(5);
    }

    @Test
    void nullFingerprintResetsRepeatedCount() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");
        telemetry.recordToolCall("fp-a");
        telemetry.recordToolCall("fp-a");
        assertThat(telemetry.snapshot().repeatedFingerprints()).isEqualTo(1);

        telemetry.recordToolCall(null);

        assertThat(telemetry.snapshot().repeatedFingerprints()).isZero();
    }

    @Test
    void stepsSinceLastArtifactTracksArtifactProgress() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");
        telemetry.recordStep();
        telemetry.recordStep();
        telemetry.recordStep();

        telemetry.recordArtifact();
        assertThat(telemetry.snapshot().stepsSinceLastArtifact()).isZero();

        telemetry.recordStep();
        telemetry.recordStep();
        WorkerTelemetry.Snapshot snapshot = telemetry.snapshot();
        assertThat(snapshot.stepsSinceLastArtifact()).isEqualTo(2);
        assertThat(snapshot.steps()).isEqualTo(5);
    }

    @Test
    void writtenPathsAreTrimmedDeduplicatedAndIgnoreBlank() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");

        telemetry.recordWrittenPath(" src/A.java ");
        telemetry.recordWrittenPath("src/A.java");
        telemetry.recordWrittenPath("");
        telemetry.recordWrittenPath("   ");
        telemetry.recordWrittenPath(null);

        assertThat(telemetry.writtenPaths()).containsExactly("src/A.java");
    }

    @Test
    void writtenPathsAreBounded() {
        WorkerTelemetry telemetry = new WorkerTelemetry("w1");
        for (int index = 0; index < 300; index++) {
            telemetry.recordWrittenPath("path-" + index);
        }

        List<String> paths = telemetry.snapshot().writtenPaths();
        assertThat(paths).hasSize(256);

        telemetry.recordWrittenPath("path-999");
        assertThat(telemetry.snapshot().writtenPaths()).hasSize(256).doesNotContain("path-999");
    }

    @Test
    void snapshotExposesTimestampsAndWorkerId() {
        WorkerTelemetry telemetry = new WorkerTelemetry("worker-7");

        telemetry.recordStep();
        WorkerTelemetry.Snapshot snapshot = telemetry.snapshot();

        assertThat(snapshot.workerId()).isEqualTo("worker-7");
        assertThat(snapshot.startedAt()).isNotNull();
        assertThat(snapshot.lastActivityAt()).isAfterOrEqualTo(snapshot.startedAt());
        assertThat(snapshot.lastMilestoneAt()).isNotNull();
    }

    @Test
    void constructorRejectsBlankWorkerId() {
        assertThatThrownBy(() -> new WorkerTelemetry(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workerId must not be blank");
        assertThatThrownBy(() -> new WorkerTelemetry(""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkerTelemetry("   "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

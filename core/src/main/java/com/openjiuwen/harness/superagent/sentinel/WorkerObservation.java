/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerState;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Point-in-time view of one worker as seen by the sentinel.
 *
 * <p>The sentinel reads observations from the store and from
 * {@code WorkerTelemetry}; it never subscribes to worker streams. This keeps the
 * supervisory path independent from the observed event flow.</p>
 *
 * @param workerId worker identifier
 * @param kind worker kind
 * @param state current state
 * @param stepsSinceLastArtifact loop iterations since the last new artifact
 * @param repeatedToolFingerprintCount consecutive repetitions of the same tool fingerprint
 * @param consecutiveModelErrors consecutive provider failures
 * @param budgetBurnRatio consumed budget divided by elapsed budget share
 * @param sinceLastMilestone time since the last milestone
 * @param elapsed time since the worker started
 * @param writtenPaths paths the worker has written
 * @param completedMilestones milestone names already reached
 * @param currentTool currently executing tool, or {@code null}
 * @param memberCount team member count, {@code 1} for a solo worker
 * @param teamProgressRatio progress ratio in {@code [0,1]} for a team worker
 * @param lastActivityAt last observed activity
 * @since 0.1.17
 */
public record WorkerObservation(
        String workerId,
        WorkerKind kind,
        WorkerState state,
        int stepsSinceLastArtifact,
        int repeatedToolFingerprintCount,
        int consecutiveModelErrors,
        double budgetBurnRatio,
        Duration sinceLastMilestone,
        Duration elapsed,
        List<String> writtenPaths,
        List<String> completedMilestones,
        String currentTool,
        int memberCount,
        double teamProgressRatio,
        Instant lastActivityAt) {

    public WorkerObservation {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        kind = kind == null ? WorkerKind.SOLO_AGENT : kind;
        state = Objects.requireNonNull(state, "state must not be null");
        sinceLastMilestone = nonNegative(sinceLastMilestone, "sinceLastMilestone");
        elapsed = nonNegative(elapsed, "elapsed");
        writtenPaths = writtenPaths == null ? List.of() : List.copyOf(writtenPaths);
        completedMilestones = completedMilestones == null ? List.of() : List.copyOf(completedMilestones);
        memberCount = Math.max(1, memberCount);
        teamProgressRatio = Double.isFinite(teamProgressRatio) ? clamp(teamProgressRatio) : 0.0d;
        lastActivityAt = lastActivityAt == null ? Instant.now() : lastActivityAt;
    }

    /**
     * Whether the worker has stopped moving and needs no further watch.
     *
     * @return {@code true} when the worker has reached a terminal state
     */
    public boolean isTerminal() {
        return state != null && state.isTerminal();
    }

    private static Duration nonNegative(Duration value, String name) {
        if (value == null) {
            return Duration.ZERO;
        }
        if (value.isNegative()) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    private static double clamp(double value) {
        return Math.max(0.0d, Math.min(1.0d, value));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerObservationTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @ParameterizedTest
    @NullAndEmptySource
    void blankWorkerIdIsRejected(String workerId) {
        assertThatThrownBy(() -> builder().workerId(workerId).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workerId");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "\t"})
    void whitespaceOnlyWorkerIdIsRejected(String workerId) {
        assertThatThrownBy(() -> builder().workerId(workerId).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workerId");
    }

    @Test
    void missingStateIsRejected() {
        assertThatThrownBy(() -> builder().state(null).build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void missingKindDefaultsToSoloAgentAndExplicitKindIsKept() {
        assertThat(builder().kind(null).build().kind()).isEqualTo(WorkerKind.SOLO_AGENT);
        assertThat(builder().kind(WorkerKind.AGENT_TEAM).build().kind()).isEqualTo(WorkerKind.AGENT_TEAM);
    }

    @Test
    void missingDurationsDefaultToZero() {
        WorkerObservation observation = builder().sinceLastMilestone(null).elapsed(null).build();

        assertThat(observation.sinceLastMilestone()).isZero();
        assertThat(observation.elapsed()).isZero();
    }

    @Test
    void negativeDurationsAreRejected() {
        assertThatThrownBy(() -> builder().sinceLastMilestone(Duration.ofSeconds(-1)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sinceLastMilestone");
        assertThatThrownBy(() -> builder().elapsed(Duration.ofSeconds(-1)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elapsed");
    }

    @Test
    void missingListsBecomeEmpty() {
        WorkerObservation observation = builder().writtenPaths(null).completedMilestones(null).build();

        assertThat(observation.writtenPaths()).isEmpty();
        assertThat(observation.completedMilestones()).isEmpty();
    }

    @Test
    void listComponentsAreDefensivelyCopiedAndImmutable() {
        List<String> written = new ArrayList<>(List.of("src/Main.java"));
        List<String> milestones = new ArrayList<>(List.of("locate"));
        WorkerObservation observation = builder()
                .writtenPaths(written)
                .completedMilestones(milestones)
                .build();

        written.add("src/Other.java");
        milestones.add("modify");

        assertThat(observation.writtenPaths()).containsExactly("src/Main.java");
        assertThat(observation.completedMilestones()).containsExactly("locate");
        assertThatThrownBy(() -> observation.writtenPaths().add("src/Added.java"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> observation.completedMilestones().add("verify"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {-7, 0})
    void memberCountIsClampedToOne(int memberCount) {
        assertThat(builder().memberCount(memberCount).build().memberCount()).isEqualTo(1);
    }

    @Test
    void positiveMemberCountIsPreserved() {
        assertThat(builder().memberCount(4).build().memberCount()).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(doubles = {-0.5d, 1.5d, 42.0d})
    void teamProgressRatioIsClampedToUnitInterval(double ratio) {
        assertThat(builder().teamProgressRatio(ratio).build().teamProgressRatio())
                .isEqualTo(ratio < 0.0d ? 0.0d : 1.0d);
    }

    @Test
    void nonFiniteTeamProgressRatioBecomesZero() {
        assertThat(builder().teamProgressRatio(Double.NaN).build().teamProgressRatio()).isZero();
    }

    @Test
    void finiteTeamProgressRatioIsPreserved() {
        assertThat(builder().teamProgressRatio(0.42d).build().teamProgressRatio()).isEqualTo(0.42d);
    }

    @Test
    void missingLastActivityFallsBackToNowAndExplicitValueIsKept() {
        assertThat(builder().lastActivityAt(null).build().lastActivityAt()).isNotNull();
        assertThat(builder().lastActivityAt(NOW).build().lastActivityAt()).isEqualTo(NOW);
    }

    @Test
    void currentToolIsOptional() {
        assertThat(builder().currentTool(null).build().currentTool()).isNull();
        assertThat(builder().currentTool("shell").build().currentTool()).isEqualTo("shell");
    }

    @ParameterizedTest
    @EnumSource(value = WorkerState.class, names = {"COMPLETED", "FAILED", "CANCELLED", "STALLED"})
    void terminalStatesAreReportedAsTerminal(WorkerState state) {
        assertThat(builder().state(state).build().isTerminal()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = WorkerState.class, names = {"COMPLETED", "FAILED", "CANCELLED", "STALLED"},
            mode = EnumSource.Mode.EXCLUDE)
    void activeStatesAreNotReportedAsTerminal(WorkerState state) {
        assertThat(builder().state(state).build().isTerminal()).isFalse();
    }

    private static Builder builder() {
        return new Builder();
    }

    private static final class Builder {

        private String workerId = "w-1";
        private WorkerKind kind = WorkerKind.SOLO_AGENT;
        private WorkerState state = WorkerState.RUNNING;
        private int stepsSinceLastArtifact;
        private int repeatedToolFingerprintCount;
        private int consecutiveModelErrors;
        private double budgetBurnRatio = 1.0d;
        private Duration sinceLastMilestone = Duration.ZERO;
        private Duration elapsed = Duration.ofMinutes(5);
        private List<String> writtenPaths = List.of();
        private List<String> completedMilestones = List.of();
        private String currentTool;
        private int memberCount = 1;
        private double teamProgressRatio;
        private Instant lastActivityAt = NOW;

        Builder workerId(String value) {
            this.workerId = value;
            return this;
        }

        Builder kind(WorkerKind value) {
            this.kind = value;
            return this;
        }

        Builder state(WorkerState value) {
            this.state = value;
            return this;
        }

        Builder stepsSinceLastArtifact(int value) {
            this.stepsSinceLastArtifact = value;
            return this;
        }

        Builder repeatedToolFingerprintCount(int value) {
            this.repeatedToolFingerprintCount = value;
            return this;
        }

        Builder consecutiveModelErrors(int value) {
            this.consecutiveModelErrors = value;
            return this;
        }

        Builder budgetBurnRatio(double value) {
            this.budgetBurnRatio = value;
            return this;
        }

        Builder sinceLastMilestone(Duration value) {
            this.sinceLastMilestone = value;
            return this;
        }

        Builder elapsed(Duration value) {
            this.elapsed = value;
            return this;
        }

        Builder writtenPaths(List<String> value) {
            this.writtenPaths = value;
            return this;
        }

        Builder completedMilestones(List<String> value) {
            this.completedMilestones = value;
            return this;
        }

        Builder currentTool(String value) {
            this.currentTool = value;
            return this;
        }

        Builder memberCount(int value) {
            this.memberCount = value;
            return this;
        }

        Builder teamProgressRatio(double value) {
            this.teamProgressRatio = value;
            return this;
        }

        Builder lastActivityAt(Instant value) {
            this.lastActivityAt = value;
            return this;
        }

        WorkerObservation build() {
            return new WorkerObservation(workerId, kind, state, stepsSinceLastArtifact,
                    repeatedToolFingerprintCount, consecutiveModelErrors, budgetBurnRatio,
                    sinceLastMilestone, elapsed, writtenPaths, completedMilestones, currentTool,
                    memberCount, teamProgressRatio, lastActivityAt);
        }
    }
}

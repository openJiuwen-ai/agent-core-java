/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProgressContractTest {

    private static final Duration DEADLINE = Duration.ofMinutes(10);

    @Test
    void contractAppliesDocumentedDefaults() {
        ProgressContract contract = new ProgressContract(
                "task-1", null, DEADLINE, null, null, "tests pass");

        assertThat(contract.milestones()).isEmpty();
        assertThat(contract.allowedScope()).isEqualTo(ProgressContract.ActionScope.empty());
        assertThat(contract.maxReversibility()).isEqualTo(ProgressContract.Reversibility.LOCAL_UNCOMMITTED);
        assertThat(contract.acceptanceCriteria()).isEqualTo("tests pass");
    }

    @Test
    void contractRejectsBlankTaskId() {
        assertThatThrownBy(() -> new ProgressContract(null, List.of(), DEADLINE, null, null, "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("taskId");
        assertThatThrownBy(() -> new ProgressContract("", List.of(), DEADLINE, null, null, "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("taskId");
        assertThatThrownBy(() -> new ProgressContract("   ", List.of(), DEADLINE, null, null, "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("taskId");
    }

    @Test
    void contractRejectsNonPositiveDeadline() {
        assertThatThrownBy(() -> new ProgressContract("task-1", List.of(), null, null, null, "x"))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("deadline");
        assertThatThrownBy(() -> new ProgressContract("task-1", List.of(), Duration.ZERO, null, null, "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deadline");
        assertThatThrownBy(() -> new ProgressContract("task-1", List.of(),
                Duration.ofSeconds(-30), null, null, "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deadline");
    }

    @Test
    void contractCopiesMilestonesAndScopeDefensively() {
        List<ProgressContract.Milestone> milestones =
                new ArrayList<>(List.of(new ProgressContract.Milestone("locate", "file found")));
        List<String> allowedPaths = new ArrayList<>(List.of("src/"));
        ProgressContract.ActionScope scope = new ProgressContract.ActionScope(
                allowedPaths, List.of("mvn test"), List.of("repo.example.com"));
        ProgressContract contract = new ProgressContract(
                "task-1", milestones, DEADLINE, scope, null, "x");

        milestones.add(new ProgressContract.Milestone("verify", "tests pass"));
        allowedPaths.add("etc/");

        assertThat(contract.milestones()).hasSize(1);
        assertThat(contract.allowedScope().allowedPaths()).containsExactly("src/");
        assertThatThrownBy(() -> contract.milestones().add(null))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void milestoneRejectsBlankNameButAllowsMissingDoneWhen() {
        ProgressContract.Milestone milestone = new ProgressContract.Milestone("locate", null);

        assertThat(milestone.name()).isEqualTo("locate");
        assertThat(milestone.doneWhen()).isNull();
        assertThatThrownBy(() -> new ProgressContract.Milestone("", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("milestone name");
        assertThatThrownBy(() -> new ProgressContract.Milestone("   ", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("milestone name");
    }

    @Test
    void actionScopeDefaultsNullListsToEmpty() {
        ProgressContract.ActionScope scope = new ProgressContract.ActionScope(null, null, null);

        assertThat(scope).isEqualTo(ProgressContract.ActionScope.empty());
        assertThat(scope.allowedPaths()).isEmpty();
        assertThat(scope.allowedCommands()).isEmpty();
        assertThat(scope.networkAllow()).isEmpty();
    }

    @Test
    void reversibilityClassesAreOrderedFromSafestToRiskiest() {
        assertThat(ProgressContract.Reversibility.values()).containsExactly(
                ProgressContract.Reversibility.READ_ONLY,
                ProgressContract.Reversibility.LOCAL_UNCOMMITTED,
                ProgressContract.Reversibility.BRANCH_ONLY,
                ProgressContract.Reversibility.REMOTE_WRITE);
        assertThat(ProgressContract.Reversibility.READ_ONLY.ordinal())
                .isLessThan(ProgressContract.Reversibility.LOCAL_UNCOMMITTED.ordinal());
        assertThat(ProgressContract.Reversibility.BRANCH_ONLY.ordinal())
                .isLessThan(ProgressContract.Reversibility.REMOTE_WRITE.ordinal());
    }
}

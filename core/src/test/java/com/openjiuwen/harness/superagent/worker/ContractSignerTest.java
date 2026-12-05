/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.ProgressContract.Reversibility;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContractSignerTest {

    private static final Duration POLICY_DEADLINE = Duration.ofMinutes(30);

    @Test
    void defaultSignerEnforcesTwoHourDeadline() {
        ContractSigner signer = new ContractSigner();

        assertThat(signer.maxDeadline()).isEqualTo(ContractSigner.DEFAULT_MAX_DEADLINE);
        assertThat(signer.sign(contract(List.of(), Duration.ofHours(2), Reversibility.LOCAL_UNCOMMITTED)).deadline())
                .isEqualTo(Duration.ofHours(2));
        assertThatThrownBy(() -> signer.sign(contract(List.of(), Duration.ofHours(2).plusMinutes(1),
                Reversibility.LOCAL_UNCOMMITTED)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deadline exceeds policy");
    }

    @Test
    void rejectsReversibilityAbovePolicy() {
        ContractSigner signer = new ContractSigner(POLICY_DEADLINE, Reversibility.LOCAL_UNCOMMITTED);

        assertThat(signer.sign(contract(List.of(), Duration.ofMinutes(5), Reversibility.READ_ONLY)).maxReversibility())
                .isEqualTo(Reversibility.READ_ONLY);
        assertThatThrownBy(() -> signer.sign(contract(List.of(), Duration.ofMinutes(5),
                Reversibility.BRANCH_ONLY)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reversibility exceeds policy");
    }

    @Test
    void nullMaxReversibilityFallsBackToLocalUncommitted() {
        ContractSigner signer = new ContractSigner(POLICY_DEADLINE, null);

        assertThat(signer.maxReversibility()).isEqualTo(Reversibility.LOCAL_UNCOMMITTED);
        assertThatThrownBy(() -> signer.sign(contract(List.of(), Duration.ofMinutes(5),
                Reversibility.REMOTE_WRITE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyMilestonesGetDefaultPlan() {
        ProgressContract signed = new ContractSigner().sign(
                contract(List.of(), Duration.ofMinutes(10), Reversibility.READ_ONLY));

        assertThat(signed.milestones()).extracting(ProgressContract.Milestone::name)
                .containsExactly("locate", "modify", "verify");
        assertThat(signed.milestones()).allSatisfy(
                milestone -> assertThat(milestone.doneWhen()).isNotBlank());
    }

    @Test
    void explicitMilestonesAndScopeArePreserved() {
        ProgressContract.Milestone custom = new ProgressContract.Milestone("ship", "release is published");

        ProgressContract signed = new ContractSigner(POLICY_DEADLINE, Reversibility.READ_ONLY)
                .sign(contract(List.of(custom), Duration.ofMinutes(10), Reversibility.READ_ONLY));

        assertThat(signed.taskId()).isEqualTo("task-42");
        assertThat(signed.milestones()).containsExactly(custom);
        assertThat(signed.allowedScope().allowedPaths()).containsExactly("src/");
        assertThat(signed.allowedScope().allowedCommands()).containsExactly("mvn -B test");
        assertThat(signed.acceptanceCriteria()).isEqualTo("acceptance checks pass");
    }

    @Test
    void signingSameDraftTwiceIsStable() {
        ContractSigner signer = new ContractSigner(POLICY_DEADLINE, Reversibility.BRANCH_ONLY);
        ProgressContract draft = contract(List.of(), Duration.ofMinutes(20), Reversibility.BRANCH_ONLY);

        ProgressContract first = signer.sign(draft);
        ProgressContract second = signer.sign(draft);

        assertThat(first).isEqualTo(second).isNotSameAs(second);
        assertThat(first.milestones()).isEqualTo(second.milestones());
    }

    @Test
    void signRejectsNullDraft() {
        assertThatThrownBy(() -> new ContractSigner().sign(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("draft must not be null");
    }

    @Test
    void constructorRejectsNullMaxDeadline() {
        assertThatThrownBy(() -> new ContractSigner(null, Reversibility.READ_ONLY))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("maxDeadline must not be null");
    }

    @Test
    void constructorRejectsNonPositiveMaxDeadline() {
        assertThatThrownBy(() -> new ContractSigner(Duration.ZERO, Reversibility.READ_ONLY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxDeadline must be positive");
        assertThatThrownBy(() -> new ContractSigner(Duration.ofSeconds(-1), Reversibility.READ_ONLY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ProgressContract contract(List<ProgressContract.Milestone> milestones, Duration deadline,
                                             Reversibility reversibility) {
        return new ProgressContract("task-42", milestones, deadline,
                new ProgressContract.ActionScope(List.of("src/"), List.of("mvn -B test"), List.of()),
                reversibility, "acceptance checks pass");
    }
}

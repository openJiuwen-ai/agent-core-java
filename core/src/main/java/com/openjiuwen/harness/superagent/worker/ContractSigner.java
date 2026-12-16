/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.ProgressContract;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Validates and normalizes progress contracts before a worker starts.
 *
 * <p>The signer owns the limits; a master cannot widen them by asking for a
 * longer deadline or a riskier reversibility class.</p>
 *
 * @since 0.1.17
 */
public final class ContractSigner {
    /** Default maximum deadline for one task. */
    public static final Duration DEFAULT_MAX_DEADLINE = Duration.ofHours(2);

    private static final List<ProgressContract.Milestone> DEFAULT_MILESTONES = List.of(
            new ProgressContract.Milestone("locate", "the relevant files are identified"),
            new ProgressContract.Milestone("modify", "the change is applied"),
            new ProgressContract.Milestone("verify", "acceptance checks pass"));

    private final Duration maxDeadline;
    private final ProgressContract.Reversibility maxReversibility;

    /**
     * Create a signer with the default policy.
     */
    public ContractSigner() {
        this(DEFAULT_MAX_DEADLINE, ProgressContract.Reversibility.LOCAL_UNCOMMITTED);
    }

    public ContractSigner(Duration maxDeadline, ProgressContract.Reversibility maxReversibility) {
        Objects.requireNonNull(maxDeadline, "maxDeadline must not be null");
        if (maxDeadline.isNegative() || maxDeadline.isZero()) {
            throw new IllegalArgumentException("maxDeadline must be positive");
        }
        this.maxDeadline = maxDeadline;
        this.maxReversibility = maxReversibility == null
                ? ProgressContract.Reversibility.LOCAL_UNCOMMITTED : maxReversibility;
    }

    /**
     * Validate and normalize a draft contract.
     *
     * @param draft contract proposed by the master
     * @return contract with default milestones and a capped deadline
     * @throws IllegalArgumentException when the draft exceeds policy
     */
    public ProgressContract sign(ProgressContract draft) {
        Objects.requireNonNull(draft, "draft must not be null");
        if (draft.deadline().compareTo(maxDeadline) > 0) {
            throw new IllegalArgumentException("deadline exceeds policy: " + draft.deadline());
        }
        if (draft.maxReversibility().ordinal() > maxReversibility.ordinal()) {
            throw new IllegalArgumentException("reversibility exceeds policy: " + draft.maxReversibility());
        }
        List<ProgressContract.Milestone> milestones = draft.milestones().isEmpty()
                ? DEFAULT_MILESTONES : draft.milestones();
        return new ProgressContract(draft.taskId(), milestones, draft.deadline(),
                draft.allowedScope(), draft.maxReversibility(), draft.acceptanceCriteria());
    }

    public Duration maxDeadline() {
        return maxDeadline;
    }

    public ProgressContract.Reversibility maxReversibility() {
        return maxReversibility;
    }
}

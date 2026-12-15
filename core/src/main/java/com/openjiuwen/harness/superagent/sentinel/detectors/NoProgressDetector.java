/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.detectors;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.sentinel.LivenessDetector;
import com.openjiuwen.harness.superagent.sentinel.Severity;
import com.openjiuwen.harness.superagent.sentinel.StallSignal;
import com.openjiuwen.harness.superagent.sentinel.WorkerObservation;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Fires when no milestone advanced for more than half of the deadline.
 *
 * <p>This catches the "slow but wrong" case that fingerprint loops miss: the
 * worker keeps calling different tools but never gets closer to a milestone.</p>
 *
 * @since 0.1.17
 */
public final class NoProgressDetector implements LivenessDetector {
    /** Stable identifier. */
    public static final String ID = "no-progress";

    /** Default fraction of the deadline after which a stall is suspected. */
    public static final double DEFAULT_WINDOW_RATIO = 0.5d;

    private final double windowRatio;

    /**
     * Create a detector with the default window ratio.
     */
    public NoProgressDetector() {
        this(DEFAULT_WINDOW_RATIO);
    }

    /**
     * Create a detector.
     *
     * @param windowRatio fraction of the contract deadline; in {@code (0,1]}
     */
    public NoProgressDetector(double windowRatio) {
        if (!(windowRatio > 0.0d) || windowRatio > 1.0d || !Double.isFinite(windowRatio)) {
            throw new IllegalArgumentException("windowRatio must be in (0,1]");
        }
        this.windowRatio = windowRatio;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Optional<StallSignal> evaluate(WorkerObservation observation, ProgressContract contract) {
        if (observation.isTerminal() || allMilestonesDone(observation, contract)) {
            return Optional.empty();
        }
        long windowMillis = (long) (contract.deadline().toMillis() * windowRatio);
        if (windowMillis <= 0L) {
            return Optional.empty();
        }
        Duration since = observation.sinceLastMilestone();
        if (since.toMillis() < windowMillis) {
            return Optional.empty();
        }
        String evidence = "no milestone for " + since.toSeconds() + "s (window "
                + Duration.ofMillis(windowMillis).toSeconds() + "s)";
        return Optional.of(new StallSignal(ID, Severity.SUSPECT, evidence, Instant.now()));
    }

    private boolean allMilestonesDone(WorkerObservation observation, ProgressContract contract) {
        List<ProgressContract.Milestone> milestones = contract.milestones();
        if (milestones.isEmpty()) {
            return false;
        }
        List<String> done = observation.completedMilestones();
        for (ProgressContract.Milestone milestone : milestones) {
            if (!done.contains(milestone.name())) {
                return false;
            }
        }
        return true;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.detectors;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.sentinel.LivenessDetector;
import com.openjiuwen.harness.superagent.sentinel.Severity;
import com.openjiuwen.harness.superagent.sentinel.StallSignal;
import com.openjiuwen.harness.superagent.sentinel.WorkerObservation;

import java.time.Instant;
import java.util.Optional;

/**
 * Fires when a worker keeps running without producing a new artifact.
 *
 * <p>Read-only contracts are never flagged: they are not expected to produce
 * artifacts, so the artifact baseline would only measure elapsed work.</p>
 *
 * @since 0.1.17
 */
public final class ArtifactStagnationDetector implements LivenessDetector {
    /** Stable identifier. */
    public static final String ID = "artifact-stagnation";

    /** Default number of steps without a new artifact. */
    public static final int DEFAULT_THRESHOLD = 12;

    private final int threshold;

    /**
     * Create a detector with the default threshold.
     */
    public ArtifactStagnationDetector() {
        this(DEFAULT_THRESHOLD);
    }

    /**
     * Create a detector.
     *
     * @param threshold steps without a new artifact that count as stagnation; at least 1
     */
    public ArtifactStagnationDetector(int threshold) {
        if (threshold < 1) {
            throw new IllegalArgumentException("threshold must be at least 1");
        }
        this.threshold = threshold;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Optional<StallSignal> evaluate(WorkerObservation observation, ProgressContract contract) {
        if (observation.isTerminal()
                || contract.maxReversibility() == ProgressContract.Reversibility.READ_ONLY) {
            return Optional.empty();
        }
        int steps = observation.stepsSinceLastArtifact();
        if (steps < threshold) {
            return Optional.empty();
        }
        String evidence = steps + " steps without a new artifact (threshold " + threshold + ")";
        return Optional.of(new StallSignal(ID, Severity.STALLED, evidence, Instant.now()));
    }
}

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
 * Fires when the same tool fingerprint repeats for too many consecutive steps.
 *
 * <p>This complements the turn-level stagnation check of the run-budget rail:
 * it catches tight loops inside a single turn.</p>
 *
 * @since 0.1.17
 */
public final class LoopFingerprintDetector implements LivenessDetector {
    /** Stable identifier. */
    public static final String ID = "loop-fingerprint";

    /** Default number of consecutive repetitions. */
    public static final int DEFAULT_THRESHOLD = 5;

    private final int threshold;

    /**
     * Create a detector with the default threshold.
     */
    public LoopFingerprintDetector() {
        this(DEFAULT_THRESHOLD);
    }

    /**
     * Create a detector.
     *
     * @param threshold consecutive repetitions that count as a loop; at least 2
     */
    public LoopFingerprintDetector(int threshold) {
        if (threshold < 2) {
            throw new IllegalArgumentException("threshold must be at least 2");
        }
        this.threshold = threshold;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Optional<StallSignal> evaluate(WorkerObservation observation, ProgressContract contract) {
        if (observation.isTerminal()) {
            return Optional.empty();
        }
        int repeats = observation.repeatedToolFingerprintCount();
        if (repeats < threshold) {
            return Optional.empty();
        }
        String evidence = "tool fingerprint repeated " + repeats + " times (threshold " + threshold + ")"
                + (observation.currentTool() == null ? "" : ", current tool " + observation.currentTool());
        return Optional.of(new StallSignal(ID, Severity.STALLED, evidence, Instant.now()));
    }
}

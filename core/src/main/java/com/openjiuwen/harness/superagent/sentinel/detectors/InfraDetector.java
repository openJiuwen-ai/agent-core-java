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
 * Fires on infrastructure failure: repeated provider errors, a lost lease or a
 * dropped stream.
 *
 * <p>Rails cannot see these failures because they happen outside the loop; the
 * host reports them through consecutive model errors.</p>
 *
 * @since 0.1.17
 */
public final class InfraDetector implements LivenessDetector {
    /** Stable identifier. */
    public static final String ID = "infra";

    /** Default number of consecutive model errors. */
    public static final int DEFAULT_THRESHOLD = 3;

    private final int threshold;

    /**
     * Create a detector with the default threshold.
     */
    public InfraDetector() {
        this(DEFAULT_THRESHOLD);
    }

    /**
     * Create a detector.
     *
     * @param threshold consecutive model errors; at least 1
     */
    public InfraDetector(int threshold) {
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
        if (observation.isTerminal()) {
            return Optional.empty();
        }
        int errors = observation.consecutiveModelErrors();
        if (errors < threshold) {
            return Optional.empty();
        }
        String evidence = errors + " consecutive model errors (threshold " + threshold + ")";
        return Optional.of(new StallSignal(ID, Severity.STALLED, evidence, Instant.now()));
    }
}

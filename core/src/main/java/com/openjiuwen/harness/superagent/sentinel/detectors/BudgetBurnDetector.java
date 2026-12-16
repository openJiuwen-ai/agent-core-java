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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fires when the worker burns budget faster than the contract allows.
 *
 * <p>Consumption is rate-based, so a single expensive step does not trigger the
 * detector; the ratio must stay above the threshold for several consecutive
 * ticks.</p>
 *
 * @since 0.1.17
 */
public final class BudgetBurnDetector implements LivenessDetector {
    /** Stable identifier. */
    public static final String ID = "budget-burn";

    /** Default allowed consumption multiple. */
    public static final double DEFAULT_RATIO = 3.0d;

    /** Default number of consecutive ticks. */
    public static final int DEFAULT_TICKS = 3;

    private final double ratioThreshold;
    private final int ticks;
    private final Map<String, Integer> consecutive = new ConcurrentHashMap<>();

    /**
     * Create a detector with default thresholds.
     */
    public BudgetBurnDetector() {
        this(DEFAULT_RATIO, DEFAULT_TICKS);
    }

    /**
     * Create a detector.
     *
     * @param ratioThreshold consumption multiple; greater than zero
     * @param ticks consecutive ticks above the threshold; at least 1
     */
    public BudgetBurnDetector(double ratioThreshold, int ticks) {
        if (!(ratioThreshold > 0.0d) || !Double.isFinite(ratioThreshold)) {
            throw new IllegalArgumentException("ratioThreshold must be finite and positive");
        }
        if (ticks < 1) {
            throw new IllegalArgumentException("ticks must be at least 1");
        }
        this.ratioThreshold = ratioThreshold;
        this.ticks = ticks;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Optional<StallSignal> evaluate(WorkerObservation observation, ProgressContract contract) {
        if (observation.isTerminal()) {
            consecutive.remove(observation.workerId());
            return Optional.empty();
        }
        double ratio = observation.budgetBurnRatio();
        if (ratio <= ratioThreshold) {
            consecutive.remove(observation.workerId());
            return Optional.empty();
        }
        int count = consecutive.merge(observation.workerId(), 1, Integer::sum);
        if (count < ticks) {
            return Optional.empty();
        }
        String evidence = "budget burn ratio " + String.format(Locale.ROOT, "%.2f", ratio)
                + " above " + ratioThreshold + " for " + count + " ticks";
        return Optional.of(new StallSignal(ID, Severity.SUSPECT, evidence, Instant.now()));
    }

    /**
     * Forget state for a worker that reached a terminal state.
     *
     * @param workerId worker identifier
     */
    public void forget(String workerId) {
        if (workerId != null) {
            consecutive.remove(workerId);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.governor;

import com.openjiuwen.harness.superagent.sentinel.Intervention;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/**
 * Master-side resource governor.
 *
 * <p>The governor judges the system, not a single task: queue latency, provider
 * errors and context pressure. Its only lever is {@code PauseDispatch}; it never
 * decides whether an individual task is correct.</p>
 *
 * @since 0.1.17
 */
public final class Governor {
    /** Stable identifier used in audit records. */
    public static final String ID = "governor";

    /** Default queue-wait multiple of the historical p95. */
    public static final double DEFAULT_QUEUE_MULTIPLE = 3.0d;

    /** Default consecutive model error threshold. */
    public static final int DEFAULT_MODEL_ERRORS = 5;

    /** Default context watermark. */
    public static final double DEFAULT_CONTEXT_WATERMARK = 0.85d;

    private final double queueMultiple;
    private final int modelErrorThreshold;
    private final double contextWatermark;

    /**
     * Create a governor with default thresholds.
     */
    public Governor() {
        this(DEFAULT_QUEUE_MULTIPLE, DEFAULT_MODEL_ERRORS, DEFAULT_CONTEXT_WATERMARK);
    }

    /**
     * Create a governor.
     *
     * @param queueMultiple queue-wait multiple of the historical p95; positive
     * @param modelErrorThreshold consecutive model errors; at least 1
     * @param contextWatermark context usage ratio that triggers pausing; in {@code (0,1)}
     */
    public Governor(double queueMultiple, int modelErrorThreshold, double contextWatermark) {
        if (!(queueMultiple > 0.0d) || !Double.isFinite(queueMultiple)) {
            throw new IllegalArgumentException("queueMultiple must be finite and positive");
        }
        if (modelErrorThreshold < 1) {
            throw new IllegalArgumentException("modelErrorThreshold must be at least 1");
        }
        if (!(contextWatermark > 0.0d) || contextWatermark >= 1.0d || !Double.isFinite(contextWatermark)) {
            throw new IllegalArgumentException("contextWatermark must be in (0,1)");
        }
        this.queueMultiple = queueMultiple;
        this.modelErrorThreshold = modelErrorThreshold;
        this.contextWatermark = contextWatermark;
    }

    /**
     * Evaluate master health.
     *
     * @param health current health sample
     * @return a pause request when the master is overloaded
     */
    public Optional<Intervention> evaluate(MasterHealth health) {
        if (health == null) {
            throw new IllegalArgumentException("health must not be null");
        }
        long p95 = health.historicalP95Wait().toMillis();
        if (p95 > 0L && health.queueHeadWait().toMillis()
                > (long) BigDecimal.valueOf(p95).multiply(BigDecimal.valueOf(queueMultiple)).doubleValue()) {
            return Optional.of(pause(health, "queue head wait " + health.queueHeadWait().toSeconds()
                    + "s exceeds " + queueMultiple + "x p95 " + health.historicalP95Wait().toSeconds() + "s"));
        }
        if (health.consecutiveModelErrors() >= modelErrorThreshold) {
            return Optional.of(pause(health, health.consecutiveModelErrors() + " consecutive model errors"));
        }
        if (health.contextUsageRatio() >= contextWatermark) {
            return Optional.of(pause(health, "context usage "
                    + String.format(Locale.ROOT, "%.2f", health.contextUsageRatio())
                    + " above watermark " + contextWatermark));
        }
        return Optional.empty();
    }

    private Intervention pause(MasterHealth health, String reason) {
        return new Intervention.PauseDispatch(health.masterId(), reason, ID);
    }

    /**
     * Master health sample.
     *
     * @param masterId master identifier
     * @param queueHeadWait current wait of the queue head
     * @param historicalP95Wait historical p95 wait
     * @param consecutiveModelErrors consecutive provider failures
     * @param contextUsageRatio context usage in {@code [0,1]}
     * @since 0.1.17
     */
    public record MasterHealth(String masterId, Duration queueHeadWait, Duration historicalP95Wait,
                                    int consecutiveModelErrors, double contextUsageRatio) {

        public MasterHealth {
            if (masterId == null || masterId.isBlank()) {
                throw new IllegalArgumentException("masterId must not be blank");
            }
            queueHeadWait = queueHeadWait == null ? Duration.ZERO : queueHeadWait;
            historicalP95Wait = historicalP95Wait == null ? Duration.ZERO : historicalP95Wait;
            if (!Double.isFinite(contextUsageRatio)) {
                throw new IllegalArgumentException("contextUsageRatio must be finite");
            }
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import java.time.Duration;

/**
 * Sentinel configuration.
 *
 * @param isEnabled whether the sentinel runs
 * @param tick interval between inspections
 * @param loopFingerprintSteps consecutive repetitions that count as a loop
 * @param artifactStagnationSteps steps without a new artifact
 * @param budgetBurnRatio allowed budget consumption multiple
 * @param minProgressWindowRatio fraction of the deadline without a milestone
 * @param maxInterventionsPerHour cap on interventions; beyond it the sentinel only records
 * @param isModelVerdictRequiredForAbort whether a non-violation abort needs a model verdict
 * @param hasSecondarySentinel whether a secondary checker watches the primary tick
 * @param cooldown per-worker, per-detector intervention cooldown
 * @since 0.1.17
 */
public record SentinelConfig(
        boolean isEnabled,
        Duration tick,
        int loopFingerprintSteps,
        int artifactStagnationSteps,
        double budgetBurnRatio,
        double minProgressWindowRatio,
        int maxInterventionsPerHour,
        boolean isModelVerdictRequiredForAbort,
        boolean hasSecondarySentinel,
        Duration cooldown) {

    /** Default interval between sentinel inspections. */
    public static final Duration DEFAULT_TICK = Duration.ofSeconds(30);

    /** Default per-worker, per-detector intervention cooldown. */
    public static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(5);

    public SentinelConfig {
        tick = tick == null ? DEFAULT_TICK : tick;
        if (tick.isNegative() || tick.isZero()) {
            throw new IllegalArgumentException("tick must be positive");
        }
        cooldown = cooldown == null ? DEFAULT_COOLDOWN : cooldown;
        if (cooldown.isNegative()) {
            throw new IllegalArgumentException("cooldown must not be negative");
        }
        if (loopFingerprintSteps < 2) {
            throw new IllegalArgumentException("loopFingerprintSteps must be at least 2");
        }
        if (artifactStagnationSteps < 1) {
            throw new IllegalArgumentException("artifactStagnationSteps must be at least 1");
        }
        if (!(budgetBurnRatio > 0.0d) || !Double.isFinite(budgetBurnRatio)) {
            throw new IllegalArgumentException("budgetBurnRatio must be finite and positive");
        }
        if (!(minProgressWindowRatio > 0.0d) || minProgressWindowRatio > 1.0d
                || !Double.isFinite(minProgressWindowRatio)) {
            throw new IllegalArgumentException("minProgressWindowRatio must be in (0,1]");
        }
        if (maxInterventionsPerHour < 0) {
            throw new IllegalArgumentException("maxInterventionsPerHour must not be negative");
        }
    }

    /**
     * Default configuration.
     *
     * @return the default sentinel configuration
     */
    public static SentinelConfig defaults() {
        return new SentinelConfig(true, DEFAULT_TICK, 5, 12, 3.0d, 0.5d, 6, true, true, DEFAULT_COOLDOWN);
    }
}

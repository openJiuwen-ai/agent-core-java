/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SentinelConfigTest {

    @Test
    void defaultsExposeDocumentedValues() {
        SentinelConfig config = SentinelConfig.defaults();

        assertThat(config.isEnabled()).isTrue();
        assertThat(config.tick()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.loopFingerprintSteps()).isEqualTo(5);
        assertThat(config.artifactStagnationSteps()).isEqualTo(12);
        assertThat(config.budgetBurnRatio()).isEqualTo(3.0d);
        assertThat(config.minProgressWindowRatio()).isEqualTo(0.5d);
        assertThat(config.maxInterventionsPerHour()).isEqualTo(6);
        assertThat(config.isModelVerdictRequiredForAbort()).isTrue();
        assertThat(config.hasSecondarySentinel()).isTrue();
        assertThat(config.cooldown()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void nullTickAndCooldownFallBackToDefaults() {
        SentinelConfig config = config(null, 5, 12, 3.0d, 0.5d, 6, null);

        assertThat(config.tick()).isEqualTo(SentinelConfig.DEFAULT_TICK);
        assertThat(config.cooldown()).isEqualTo(SentinelConfig.DEFAULT_COOLDOWN);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, -60_000L})
    void nonPositiveTickIsRejected(long millis) {
        assertThatThrownBy(() -> config(Duration.ofMillis(millis), 5, 12, 3.0d, 0.5d, 6,
                Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tick");
    }

    @Test
    void negativeCooldownIsRejectedButZeroIsAccepted() {
        assertThatThrownBy(() -> config(Duration.ofSeconds(30), 5, 12, 3.0d, 0.5d, 6,
                Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cooldown");

        SentinelConfig config = config(Duration.ofSeconds(30), 5, 12, 3.0d, 0.5d, 6, Duration.ZERO);
        assertThat(config.cooldown()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void loopFingerprintStepsBelowTwoAreRejected(int steps) {
        assertThatThrownBy(() -> config(Duration.ofSeconds(30), steps, 12, 3.0d, 0.5d, 6,
                Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("loopFingerprintSteps");
    }

    @Test
    void loopFingerprintStepsOfTwoIsAccepted() {
        assertThat(config(Duration.ofSeconds(30), 2, 12, 3.0d, 0.5d, 6, Duration.ofMinutes(5))
                .loopFingerprintSteps()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {-5, 0})
    void artifactStagnationStepsBelowOneIsRejected(int steps) {
        assertThatThrownBy(() -> config(Duration.ofSeconds(30), 5, steps, 3.0d, 0.5d, 6,
                Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("artifactStagnationSteps");
    }

    @Test
    void artifactStagnationStepsOfOneIsAccepted() {
        assertThat(config(Duration.ofSeconds(30), 5, 1, 3.0d, 0.5d, 6, Duration.ofMinutes(5))
                .artifactStagnationSteps()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0d, -1.0d, Double.NaN, Double.POSITIVE_INFINITY})
    void nonPositiveOrNonFiniteBudgetBurnRatioIsRejected(double ratio) {
        assertThatThrownBy(() -> config(Duration.ofSeconds(30), 5, 12, ratio, 0.5d, 6,
                Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("budgetBurnRatio");
    }

    @Test
    void positiveBudgetBurnRatioIsAccepted() {
        assertThat(config(Duration.ofSeconds(30), 5, 12, 0.5d, 0.5d, 6, Duration.ofMinutes(5))
                .budgetBurnRatio()).isEqualTo(0.5d);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0d, -0.1d, 1.0001d, 2.0d, Double.NaN})
    void minProgressWindowRatioOutsideOpenClosedUnitIntervalIsRejected(double ratio) {
        assertThatThrownBy(() -> config(Duration.ofSeconds(30), 5, 12, 3.0d, ratio, 6,
                Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("minProgressWindowRatio");
    }

    @Test
    void minProgressWindowRatioBoundariesAreAccepted() {
        assertThat(config(Duration.ofSeconds(30), 5, 12, 3.0d, 1.0d, 6, Duration.ofMinutes(5))
                .minProgressWindowRatio()).isEqualTo(1.0d);
        assertThat(config(Duration.ofSeconds(30), 5, 12, 3.0d, Double.MIN_VALUE, 6,
                Duration.ofMinutes(5)).minProgressWindowRatio()).isEqualTo(Double.MIN_VALUE);
    }

    @Test
    void negativeMaxInterventionsPerHourIsRejectedButZeroIsAccepted() {
        assertThatThrownBy(() -> config(Duration.ofSeconds(30), 5, 12, 3.0d, 0.5d, -1,
                Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxInterventionsPerHour");

        assertThat(config(Duration.ofSeconds(30), 5, 12, 3.0d, 0.5d, 0, Duration.ofMinutes(5))
                .maxInterventionsPerHour()).isZero();
    }

    private static SentinelConfig config(Duration tick, int loopSteps, int artifactSteps, double burnRatio,
                                         double progressRatio, int maxInterventions, Duration cooldown) {
        return new SentinelConfig(true, tick, loopSteps, artifactSteps, burnRatio, progressRatio,
                maxInterventions, true, true, cooldown);
    }
}

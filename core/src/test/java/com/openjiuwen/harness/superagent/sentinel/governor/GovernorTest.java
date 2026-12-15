/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.governor;

import com.openjiuwen.harness.superagent.sentinel.Intervention;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GovernorTest {

    private static final String MASTER = "master-1";

    @Test
    void defaultThresholdsMatchDeclaredConstants() {
        assertThat(Governor.DEFAULT_QUEUE_MULTIPLE).isEqualTo(3.0d);
        assertThat(Governor.DEFAULT_MODEL_ERRORS).isEqualTo(5);
        assertThat(Governor.DEFAULT_CONTEXT_WATERMARK).isEqualTo(0.85d);
        assertThat(new Governor().evaluate(healthy())).isEmpty();
    }

    @Test
    void queueHeadWaitAboveTheP95MultiplePausesDispatch() {
        Governor governor = new Governor();

        Optional<Intervention> intervention = governor.evaluate(
                health(Duration.ofSeconds(40), Duration.ofSeconds(10), 0, 0.1d));

        assertThat(intervention).isPresent();
        assertThat(intervention.get()).isInstanceOf(Intervention.PauseDispatch.class);
        assertThat(intervention.get().workerId()).isEqualTo(MASTER);
        assertThat(intervention.get().detectorId()).isEqualTo(Governor.ID);
        assertThat(intervention.get().reason()).contains("queue head wait 40s").contains("p95 10s");
    }

    @Test
    void queueHeadWaitExactlyAtTheMultipleDoesNotPause() {
        Governor governor = new Governor();

        assertThat(governor.evaluate(health(Duration.ofSeconds(30), Duration.ofSeconds(10), 0, 0.1d)))
                .isEmpty();
    }

    @Test
    void unknownHistoricalWaitNeverTriggersTheQueueRule() {
        Governor governor = new Governor();

        assertThat(governor.evaluate(health(Duration.ofHours(5), Duration.ZERO, 0, 0.1d))).isEmpty();
    }

    @Test
    void consecutiveModelErrorsAtThresholdPauseDispatch() {
        Governor governor = new Governor();

        Optional<Intervention> intervention = governor.evaluate(
                health(Duration.ZERO, Duration.ofSeconds(10), Governor.DEFAULT_MODEL_ERRORS, 0.1d));

        assertThat(intervention).isPresent();
        assertThat(intervention.get().reason()).isEqualTo("5 consecutive model errors");
    }

    @Test
    void modelErrorsBelowThresholdDoNotPause() {
        Governor governor = new Governor();

        assertThat(governor.evaluate(health(Duration.ZERO, Duration.ofSeconds(10),
                Governor.DEFAULT_MODEL_ERRORS - 1, 0.1d))).isEmpty();
    }

    @Test
    void contextUsageAtWatermarkPausesDispatch() {
        Governor governor = new Governor();

        Optional<Intervention> intervention = governor.evaluate(
                health(Duration.ZERO, Duration.ofSeconds(10), 0, Governor.DEFAULT_CONTEXT_WATERMARK));

        assertThat(intervention).isPresent();
        assertThat(intervention.get().reason()).contains("context usage 0.85").contains("watermark 0.85");
    }

    @Test
    void contextUsageBelowWatermarkDoesNotPause() {
        Governor governor = new Governor();

        assertThat(governor.evaluate(health(Duration.ZERO, Duration.ofSeconds(10), 0, 0.84d))).isEmpty();
    }

    @Test
    void queueOverloadIsReportedBeforeOtherSymptoms() {
        Governor governor = new Governor();

        String reason = governor.evaluate(health(Duration.ofSeconds(40), Duration.ofSeconds(10), 9, 0.99d))
                .orElseThrow().reason();

        assertThat(reason).contains("queue head wait").doesNotContain("context usage");
    }

    @Test
    void nullHealthIsRejected() {
        assertThatThrownBy(() -> new Governor().evaluate(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("health");
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0d, -1.0d, Double.NaN, Double.POSITIVE_INFINITY})
    void nonPositiveOrNonFiniteQueueMultipleIsRejected(double multiple) {
        assertThatThrownBy(() -> new Governor(multiple, 5, 0.85d))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("queueMultiple");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void nonPositiveModelErrorThresholdIsRejected(int errors) {
        assertThatThrownBy(() -> new Governor(3.0d, errors, 0.85d))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("modelErrorThreshold");
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0d, -0.1d, 1.0d, Double.NaN})
    void contextWatermarkOutsideOpenUnitIntervalIsRejected(double watermark) {
        assertThatThrownBy(() -> new Governor(3.0d, 5, watermark))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("contextWatermark");
    }

    @Test
    void healthDefaultsMissingDurationsToZero() {
        Governor.MasterHealth health = new Governor.MasterHealth(MASTER, null, null, 0, 0.1d);

        assertThat(health.queueHeadWait()).isZero();
        assertThat(health.historicalP95Wait()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void healthRejectsBlankMasterId(String masterId) {
        assertThatThrownBy(() -> new Governor.MasterHealth(masterId, Duration.ZERO, Duration.ZERO, 0, 0.0d))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("masterId");
    }

    @Test
    void healthRejectsNonFiniteContextUsage() {
        assertThatThrownBy(() -> new Governor.MasterHealth(MASTER, Duration.ZERO, Duration.ZERO, 0,
                Double.NaN))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("contextUsageRatio");
    }

    private static Governor.MasterHealth healthy() {
        return health(Duration.ofSeconds(1), Duration.ofSeconds(1), 0, 0.1d);
    }

    private static Governor.MasterHealth health(Duration headWait, Duration p95Wait, int modelErrors,
                                                double contextUsage) {
        return new Governor.MasterHealth(MASTER, headWait, p95Wait, modelErrors, contextUsage);
    }
}

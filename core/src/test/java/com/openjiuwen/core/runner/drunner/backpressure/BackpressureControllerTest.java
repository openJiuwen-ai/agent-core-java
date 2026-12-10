/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.runner.BackpressureConfig;
import com.openjiuwen.core.runner.mq.SubscriptionBase;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

class BackpressureControllerTest {
    @Test
    void belowThresholdsStayNormal() {
        BackpressureController controller = controller(sampler(0.2d, 0.1d), 0L);

        BackpressureStatus status = controller.evaluate(2, 4);

        assertThat(status.state()).isEqualTo(BackpressureState.NORMAL);
        assertThat(status.isPaused()).isFalse();
        assertThat(status.prefetch()).isEqualTo(16);
        assertThat(controller.tryAdmit(2, 4)).isEmpty();
    }

    @Test
    void approachingAgentCapThrottlesPrefetch() {
        BackpressureController controller = controller(sampler(0.2d, 0.1d), 0L);

        BackpressureStatus status = controller.evaluate(8, 0);

        assertThat(status.state()).isEqualTo(BackpressureState.THROTTLED);
        assertThat(status.prefetch()).isEqualTo(1);
        assertThat(status.isPaused()).isTrue();
        assertThat(controller.tryAdmit(8, 0)).isEmpty();
    }

    @Test
    void maxParallelAgentsRejectsImmediately() {
        BackpressureController controller = controller(sampler(0.2d, 0.1d), 0L);

        Optional<BaseError> rejected = controller.tryAdmit(10, 0);

        assertThat(rejected).isPresent();
        assertThat(rejected.get().getStatus()).isEqualTo(StatusCode.DIST_MESSAGE_QUEUE_BACKPRESSURE_REJECTED);
        assertThat(rejected.get().getMessage()).contains("max_parallel_agents");
        assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.REJECTING);
        assertThat(controller.lastStatus().isPaused()).isTrue();
    }

    @Test
    void queueDepthCapRejectsWithExplicitReason() {
        BackpressureController controller = controller(sampler(0.2d, 0.1d), 0L);

        Optional<BaseError> rejected = controller.tryAdmit(0, 50);

        assertThat(rejected).isPresent();
        assertThat(rejected.get().getMessage()).contains("queue_depth");
    }

    @Test
    void memoryOverloadPausesThenRejectsAfterSustainedWindow() {
        AtomicLong clock = new AtomicLong(1_000L);
        FixedLoadSampler sampler = sampler(0.95d, 0.1d);
        BackpressureController controller = controller(sampler, clock);

        BackpressureStatus paused = controller.evaluate(1, 0);
        assertThat(paused.state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(paused.reason()).isEqualTo("memory");
        assertThat(controller.tryAdmit(1, 0)).isEmpty();

        clock.set(1_000L + 3_000L);
        Optional<BaseError> rejected = controller.tryAdmit(1, 0);
        assertThat(rejected).isPresent();
        assertThat(rejected.get().getMessage()).contains("memory");
        assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.REJECTING);
    }

    @Test
    void recoveringLoadClearsSustainedWindow() {
        AtomicLong clock = new AtomicLong(1_000L);
        FixedLoadSampler sampler = sampler(0.95d, 0.1d);
        BackpressureController controller = controller(sampler, clock);

        controller.evaluate(1, 0);
        sampler.memory = 0.2d;
        clock.set(5_000L);

        BackpressureStatus status = controller.evaluate(1, 0);
        assertThat(status.state()).isEqualTo(BackpressureState.NORMAL);
        assertThat(controller.tryAdmit(1, 0)).isEmpty();
    }

    @Test
    void applyToPausesAndResumesSubscription() {
        BackpressureController controller = controller(sampler(0.95d, 0.1d), 0L);
        RecordingSubscription subscription = new RecordingSubscription();

        controller.evaluate(1, 0);
        controller.applyTo(subscription);
        assertThat(subscription.paused).isTrue();
        assertThat(subscription.prefetch).isZero();

        BackpressureController healthy = controller(sampler(0.1d, 0.1d), 0L);
        healthy.evaluate(1, 0);
        healthy.applyTo(subscription);
        assertThat(subscription.paused).isFalse();
        assertThat(subscription.prefetch).isEqualTo(16);
    }

    @Test
    void applyToWithSnapshotIgnoresOverwrittenLastStatus() {
        FixedLoadSampler sampler = sampler(0.95d, 0.1d);
        BackpressureController controller = controller(sampler, 0L);
        RecordingSubscription subscription = new RecordingSubscription();

        BackpressureStatus paused = controller.evaluate(1, 0);
        assertThat(paused.isPaused()).isTrue();

        // Another adapter or a status() probe samples a healthy load on the shared controller.
        sampler.memory = 0.2d;
        controller.evaluate(1, 0);
        assertThat(controller.lastStatus().isPaused()).isFalse();

        controller.applyTo(subscription, paused);
        assertThat(subscription.paused).isTrue();
        assertThat(subscription.prefetch).isZero();

        // The no-arg overload follows whatever lastStatus holds now.
        controller.applyTo(subscription);
        assertThat(subscription.paused).isFalse();
        assertThat(subscription.prefetch).isEqualTo(16);
    }

    @Test
    void evaluateAndApplyPushesItsOwnSnapshot() {
        FixedLoadSampler sampler = sampler(0.95d, 0.1d);
        BackpressureController controller = controller(sampler, 0L);
        RecordingSubscription subscription = new RecordingSubscription();

        BackpressureStatus paused = controller.evaluateAndApply(subscription, 1, 0);
        assertThat(paused.state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(subscription.paused).isTrue();
        assertThat(subscription.prefetch).isZero();

        sampler.memory = 0.2d;
        BackpressureStatus recovered = controller.evaluateAndApply(subscription, 1, 0);
        assertThat(recovered.state()).isEqualTo(BackpressureState.NORMAL);
        assertThat(subscription.paused).isFalse();
        assertThat(subscription.prefetch).isEqualTo(16);
    }

    @Test
    void evaluateAndApplyWithoutSubscriptionStillSamples() {
        BackpressureController controller = controller(sampler(0.95d, 0.1d), 0L);

        BackpressureStatus status = controller.evaluateAndApply(null, 1, 0);

        assertThat(status.state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(controller.lastStatus()).isSameAs(status);
    }

    @Test
    void disabledConfigNeverRejectsOrPauses() {
        BackpressureConfig config = BackpressureConfig.builder()
                .isEnabled(false)
                .maxParallelAgents(1)
                .build();
        BackpressureController controller = new BackpressureController(
                config, sampler(0.99d, 0.99d), () -> 10_000L);

        BackpressureStatus status = controller.evaluate(100, 10_000);
        assertThat(status.state()).isEqualTo(BackpressureState.NORMAL);
        assertThat(status.isPaused()).isFalse();
        assertThat(controller.tryAdmit(100, 10_000)).isEmpty();
    }

    @Test
    void overloadWindowStaysWithTheEvaluationThatObservedIt() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        FixedLoadSampler sampler = sampler(0.95d, 0.1d);
        BackpressureConfig config = BackpressureConfig.builder()
                .isEnabled(true)
                .maxParallelAgents(10)
                .memoryUsageThreshold(0.85d)
                .cpuLoadThreshold(0.90d)
                .maxQueueDepth(50)
                .normalPrefetch(16)
                .throttledPrefetch(1)
                .sustainedOverloadMillis(3_000L)
                .build();
        BackpressureController controller = new BackpressureController(config, sampler, clock::get);

        assertThat(controller.evaluate(1, 0).state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(overloadSince(controller)).isEqualTo(1_000L);

        clock.set(3_999L);
        assertThat(controller.evaluate(1, 0).state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(overloadSince(controller)).isEqualTo(1_000L);

        clock.set(4_000L);
        BackpressureStatus sustained = controller.evaluate(1, 0);
        assertThat(sustained.state()).isEqualTo(BackpressureState.REJECTING);
        assertThat(sustained.reason()).isEqualTo("memory");
        assertThat(overloadSince(controller)).isEqualTo(1_000L);

        sampler.memory = 0.2d;
        assertThat(controller.evaluate(1, 0).state()).isEqualTo(BackpressureState.NORMAL);
        assertThat(overloadSince(controller)).isEqualTo(-1L);

        sampler.memory = 0.95d;
        assertThat(controller.evaluate(1, 0).state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(overloadSince(controller)).isEqualTo(4_000L);

        config.setEnabled(false);
        clock.set(20_000L);
        BackpressureStatus disabled = controller.evaluate(100, 10_000);
        assertThat(disabled.state()).isEqualTo(BackpressureState.NORMAL);
        assertThat(disabled.isPaused()).isFalse();
        assertThat(overloadSince(controller)).isEqualTo(-1L);

        config.setEnabled(true);
        BackpressureStatus restarted = controller.evaluate(1, 0);
        assertThat(restarted.state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(restarted.reason()).isEqualTo("memory");
        assertThat(overloadSince(controller)).isEqualTo(20_000L);

        clock.set(23_000L);
        assertThat(controller.evaluate(1, 0).state()).isEqualTo(BackpressureState.REJECTING);
        assertThat(overloadSince(controller)).isEqualTo(20_000L);
    }

    private static long overloadSince(BackpressureController controller) throws Exception {
        Field field = BackpressureController.class.getDeclaredField("overloadSinceMillis");
        field.setAccessible(true);
        return field.getLong(controller);
    }

    private static BackpressureController controller(FixedLoadSampler sampler, long clock) {
        return controller(sampler, new AtomicLong(clock));
    }

    private static BackpressureController controller(FixedLoadSampler sampler, AtomicLong clock) {
        BackpressureConfig config = BackpressureConfig.builder()
                .isEnabled(true)
                .maxParallelAgents(10)
                .memoryUsageThreshold(0.85d)
                .cpuLoadThreshold(0.90d)
                .maxQueueDepth(50)
                .normalPrefetch(16)
                .throttledPrefetch(1)
                .sustainedOverloadMillis(3_000L)
                .build();
        return new BackpressureController(config, sampler, clock::get);
    }

    private static FixedLoadSampler sampler(double memory, double cpu) {
        return new FixedLoadSampler(memory, cpu);
    }

    private static final class FixedLoadSampler implements LoadSampler {
        private double memory;
        private double cpu;

        private FixedLoadSampler(double memory, double cpu) {
            this.memory = memory;
            this.cpu = cpu;
        }

        @Override
        public double memoryUsageRatio() {
            return memory;
        }

        @Override
        public double cpuLoadRatio() {
            return cpu;
        }
    }

    private static final class RecordingSubscription extends SubscriptionBase {
        private boolean paused;
        private int prefetch;

        @Override
        public void pause() {
            paused = true;
        }

        @Override
        public void resume() {
            paused = false;
        }

        @Override
        public boolean isPaused() {
            return paused;
        }

        @Override
        public void setPrefetch(int prefetch) {
            this.prefetch = prefetch;
        }

        @Override
        public int getPrefetch() {
            return prefetch;
        }
    }
}

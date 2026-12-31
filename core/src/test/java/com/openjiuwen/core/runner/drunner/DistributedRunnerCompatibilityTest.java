
package com.openjiuwen.core.runner.drunner;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.runner.BackpressureConfig;
import com.openjiuwen.core.runner.DistributedConfig;
import com.openjiuwen.core.runner.MessageQueueConfig;
import com.openjiuwen.core.runner.MessageQueueType;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureController;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureState;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureStatus;
import com.openjiuwen.core.runner.drunner.backpressure.LoadSampler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

class DistributedRunnerCompatibilityTest {
    @AfterEach
    void tearDown() {
        DistributedRunner.shutdown();
        RunnerConfig.setRunnerConfig(RunnerConfig.DEFAULT);
    }

    @Test
    void distributedRunnerShouldStartReplySubscriptionAndExposeTopics() {
        RunnerConfig.setRunnerConfig(RunnerConfig.builder().distributedMode(true).envPrefix("dev")
                .instanceId("instance-1")
                .distributedConfig(DistributedConfig.builder()
                        .messageQueueConfig(MessageQueueConfig.builder().type(MessageQueueType.FAKE.getValue()).build())
                        .requestTimeout(10.0).build())
                .build());

        DistributedRunner.ensureStarted();

        assertThat(DistributedRunner.messageQueue()).isNotNull();
        assertThat(DistributedRunner.replySubscription()).isNotNull();
        assertThat(DistributedRunner.replyTopic()).contains("instance-1");
        assertThat(DistributedRunner.agentTopic("agent-a", "v1")).contains("agent-a");
    }

    @Test
    void distributedRunnerShutdownShouldBeIdempotent() {
        DistributedRunner.ensureStarted();

        DistributedRunner.shutdown();
        DistributedRunner.shutdown();

        assertThat(DistributedRunner.replyTopic()).isNotBlank();
    }

    @Test
    void distributedRunnerShouldExposeBackpressureStatus() {
        RunnerConfig.setRunnerConfig(RunnerConfig.builder().distributedMode(true).envPrefix("dev")
                .instanceId("instance-bp")
                .distributedConfig(DistributedConfig.builder()
                        .messageQueueConfig(MessageQueueConfig.builder().type(MessageQueueType.FAKE.getValue()).build())
                        .requestTimeout(10.0).build())
                .build());

        DistributedRunner.ensureStarted();

        assertThat(DistributedRunner.backpressureController()).isNotNull();
        java.util.Map<String, Object> status = DistributedRunner.status(0, 0);
        assertThat(status.get("started")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> backpressure = (java.util.Map<String, Object>) status.get("backpressure");
        assertThat(backpressure.get("state")).isEqualTo("NORMAL");
        assertThat(backpressure.get("reason")).isEqualTo("unavailable");
        assertThat(backpressure.get("running_agents")).isEqualTo(0);
        assertThat(backpressure.get("queue_depth")).isEqualTo(0);
        assertThat(backpressure).containsKeys("running_agents", "queue_depth", "memory_usage", "prefetch", "paused");

        DistributedRunner.ensureStarted();
        assertThat(DistributedRunner.backpressureController()).isNotNull();

        DistributedRunner.shutdown();
        assertThat(DistributedRunner.backpressureController()).isNull();
    }

    @Test
    void statusProbesPublishLastSnapshotAndDoNotSample() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        CountingSampler sampler = new CountingSampler(0.99d, 0.1d);
        BackpressureController controller = new BackpressureController(overloadConfig(), sampler, clock::get);
        setBackpressure(controller);
        BackpressureStatus before = controller.lastStatus();
        int samples = sampler.samples();

        Map<String, Object> noArg = DistributedRunner.status();
        Map<String, Object> twoArg = DistributedRunner.status(7, 9);

        assertThat(controller.lastStatus()).isSameAs(before);
        assertThat(sampler.samples()).isEqualTo(samples);
        assertThat(overloadSince(controller)).isEqualTo(-1L);
        assertThat(noArg).containsKeys("started", "instance_id", "backpressure");
        @SuppressWarnings("unchecked")
        Map<String, Object> probed = (Map<String, Object>) noArg.get("backpressure");
        assertThat(probed.get("reason")).isEqualTo("unavailable");
        assertThat(probed.get("running_agents")).isEqualTo(0);
        assertThat(probed.get("queue_depth")).isEqualTo(0);
        assertThat(twoArg.get("backpressure")).isEqualTo(probed);

        BackpressureStatus paused = controller.evaluate(1, 0);
        assertThat(paused.state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(overloadSince(controller)).isEqualTo(1_000L);
        int samplesAfterOpen = sampler.samples();

        clock.set(10_000L);
        DistributedRunner.status();
        DistributedRunner.status(3, 4);

        assertThat(controller.lastStatus()).isSameAs(paused);
        assertThat(sampler.samples()).isEqualTo(samplesAfterOpen);
        assertThat(overloadSince(controller)).isEqualTo(1_000L);
        @SuppressWarnings("unchecked")
        Map<String, Object> stillPaused = (Map<String, Object>) DistributedRunner.status(8, 6).get("backpressure");
        assertThat(stillPaused.get("state")).isEqualTo("PAUSED");
        assertThat(stillPaused.get("running_agents")).isEqualTo(1);
        assertThat(stillPaused.get("queue_depth")).isEqualTo(0);
        assertThat(stillPaused.get("sampled_at_millis")).isEqualTo(1_000L);

        assertThat(controller.evaluate(1, 0).state()).isEqualTo(BackpressureState.REJECTING);
    }

    @Test
    void statusWithoutControllerReturnsUnavailable() {
        Map<String, Object> noArg = DistributedRunner.status();
        Map<String, Object> twoArg = DistributedRunner.status(2, 3);

        @SuppressWarnings("unchecked")
        Map<String, Object> noArgBackpressure = (Map<String, Object>) noArg.get("backpressure");
        @SuppressWarnings("unchecked")
        Map<String, Object> twoArgBackpressure = (Map<String, Object>) twoArg.get("backpressure");
        assertThat(noArg.get("started")).isEqualTo(false);
        assertThat(noArgBackpressure.get("reason")).isEqualTo("unavailable");
        assertThat(twoArgBackpressure.get("reason")).isEqualTo("unavailable");
        assertThat(twoArgBackpressure.get("running_agents")).isEqualTo(0);
        assertThat(twoArgBackpressure.get("queue_depth")).isEqualTo(0);
        assertThat(DistributedRunner.backpressureController()).isNull();
    }

    private static BackpressureConfig overloadConfig() {
        return BackpressureConfig.builder()
                .isEnabled(true)
                .memoryUsageThreshold(0.85d)
                .cpuLoadThreshold(0.90d)
                .sustainedOverloadMillis(3_000L)
                .normalPrefetch(16)
                .build();
    }

    private static void setBackpressure(BackpressureController controller) throws Exception {
        Field field = DistributedRunner.class.getDeclaredField("BACKPRESSURE");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<BackpressureController> ref =
                (AtomicReference<BackpressureController>) field.get(null);
        ref.set(controller);
    }

    private static long overloadSince(BackpressureController controller) throws Exception {
        Field field = BackpressureController.class.getDeclaredField("overloadSinceMillis");
        field.setAccessible(true);
        return field.getLong(controller);
    }

    private static final class CountingSampler implements LoadSampler {
        private final AtomicInteger samples = new AtomicInteger();
        private final double memory;
        private final double cpu;

        private CountingSampler(double memory, double cpu) {
            this.memory = memory;
            this.cpu = cpu;
        }

        private int samples() {
            return samples.get();
        }

        @Override
        public double memoryUsageRatio() {
            samples.incrementAndGet();
            return memory;
        }

        @Override
        public double cpuLoadRatio() {
            samples.incrementAndGet();
            return cpu;
        }
    }
}

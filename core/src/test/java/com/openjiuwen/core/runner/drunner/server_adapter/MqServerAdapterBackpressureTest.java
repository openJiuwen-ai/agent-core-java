/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.server_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.runner.BackpressureConfig;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureController;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureState;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureStatus;
import com.openjiuwen.core.runner.drunner.backpressure.LoadSampler;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DMessageType;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqRequestMessage;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqResponseMessage;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.ResultType;
import com.openjiuwen.core.runner.mq.MessageQueueBase;
import com.openjiuwen.core.runner.mq.QueueMessage;
import com.openjiuwen.core.runner.mq.SubscriptionBase;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class MqServerAdapterBackpressureTest {
    @Test
    void overLimitInputIsRejectedWithExplicitErrorAndDoesNotRun() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        adapter.setBackpressureController(rejectingController());
        RecordingSubscription subscription = new RecordingSubscription();
        subscription.depth = 8;
        setField(adapter, "subscription", subscription);

        DmqRequestMessage request = newRequest("msg-reject");
        invokeHandleMessage(adapter, request);

        assertThat(adapter.runningTaskCount()).isZero();
        assertThat(mq.produced).hasSize(1);
        DmqResponseMessage response = (DmqResponseMessage) mq.produced.get(0);
        assertThat(response.getResultType()).isEqualTo(ResultType.ERROR);
        assertThat(response.getErrorCode()).isEqualTo(StatusCode.DIST_MESSAGE_QUEUE_BACKPRESSURE_REJECTED.getCode());
        assertThat(response.getErrorMsg()).contains("queue_depth");
        assertThat(response.isLastChunk()).isTrue();
    }

    @Test
    void stopIsHonouredWhileRejecting() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        adapter.setBackpressureController(rejectingController());

        DmqRequestMessage stop = new DmqRequestMessage();
        stop.setMessageId("stop-1");
        stop.setType(DMessageType.STOP);
        stop.setReplyTopic("reply.topic");
        invokeHandleMessage(adapter, stop);

        assertThat(mq.produced).isEmpty();
        assertThat(adapter.runningTaskCount()).isZero();
    }

    @Test
    void healthyControllerStillRunsInput() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        adapter.setBackpressureController(healthyController());

        DmqRequestMessage request = newRequest("msg-ok");
        invokeProcessMessage(adapter, request);

        assertThat(mq.produced).isNotEmpty();
        DmqResponseMessage response = (DmqResponseMessage) mq.produced.get(0);
        assertThat(response.getResultType()).isNotEqualTo(ResultType.ERROR);
        assertThat(response.getBody()).isEqualTo(Map.of("ok", true));
    }

    @Test
    void statusExposesLastSnapshotWithoutEvaluating() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        CountingSampler sampler = new CountingSampler(0.1d, 0.1d);
        BackpressureController controller = new BackpressureController(
                BackpressureConfig.builder().isEnabled(true).maxParallelAgents(32).maxQueueDepth(1).build(),
                sampler,
                clock::get);
        controller.evaluate(0, 8);
        BackpressureStatus primed = controller.lastStatus();
        int samples = sampler.samples();

        MqServerAdapter adapter = newAdapter();
        RecordingSubscription subscription = new RecordingSubscription();
        subscription.depth = 0;
        setField(adapter, "subscription", subscription);
        setField(adapter, "active", true);
        adapter.setBackpressureController(controller);

        clock.set(9_000L);
        sampler.memory = 0.99d;
        Map<String, Object> status = adapter.status();

        assertThat(controller.lastStatus()).isSameAs(primed);
        assertThat(sampler.samples()).isEqualTo(samples);
        assertThat(overloadSince(controller)).isEqualTo(-1L);
        @SuppressWarnings("unchecked")
        Map<String, Object> backpressure = (Map<String, Object>) status.get("backpressure");
        assertThat(backpressure.get("state")).isEqualTo("REJECTING");
        assertThat(backpressure.get("reason")).isEqualTo("queue_depth");
        assertThat(backpressure.get("paused")).isEqualTo(true);
        assertThat(backpressure.get("sampled_at_millis")).isEqualTo(1_000L);
        assertThat(status.get("queue_depth")).isEqualTo(0);
        assertThat(status.get("started")).isEqualTo(true);
        assertThat(status.get("adapter_id")).isEqualTo("agent-1");
        assertThat(status.get("running_agents")).isEqualTo(0);
    }

    @Test
    void statusWithoutControllerReturnsUnavailable() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingSubscription subscription = new RecordingSubscription();
        subscription.depth = 4;
        setField(adapter, "subscription", subscription);
        setField(adapter, "active", true);

        Map<String, Object> status = adapter.status();

        @SuppressWarnings("unchecked")
        Map<String, Object> backpressure = (Map<String, Object>) status.get("backpressure");
        assertThat(backpressure.get("reason")).isEqualTo("unavailable");
        assertThat(backpressure.get("state")).isEqualTo("NORMAL");
        assertThat(backpressure.get("running_agents")).isEqualTo(0);
        assertThat(backpressure.get("queue_depth")).isEqualTo(0);
        assertThat(status.get("queue_depth")).isEqualTo(4);
        assertThat(status.get("running_agents")).isEqualTo(0);
        assertThat(status.get("adapter_id")).isEqualTo("agent-1");
        assertThat(status.get("started")).isEqualTo(true);
        assertThat(status).doesNotContainKey("instance_id");
    }

    @Test
    void statusDoesNotAdvanceOverloadWindow() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        CountingSampler sampler = new CountingSampler(0.95d, 0.1d);
        BackpressureController controller = new BackpressureController(
                BackpressureConfig.builder()
                        .isEnabled(true)
                        .memoryUsageThreshold(0.85d)
                        .cpuLoadThreshold(0.90d)
                        .sustainedOverloadMillis(3_000L)
                        .maxParallelAgents(32)
                        .build(),
                sampler,
                clock::get);
        controller.evaluate(1, 0);
        assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
        assertThat(overloadSince(controller)).isEqualTo(1_000L);
        int samples = sampler.samples();

        MqServerAdapter adapter = newAdapter();
        setField(adapter, "subscription", new RecordingSubscription());
        adapter.setBackpressureController(controller);

        clock.set(10_000L);
        adapter.status();

        assertThat(sampler.samples()).isEqualTo(samples);
        assertThat(overloadSince(controller)).isEqualTo(1_000L);
        assertThat(controller.lastStatus().sampledAtMillis()).isEqualTo(1_000L);
        assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
    }

    @Test
    void adapterIgnoresSnapshotLeftOnSharedControllerByAnotherStatusProbe() throws Exception {
        CountingSampler sampler = new CountingSampler(0.1d, 0.1d);
        BackpressureController shared = new BackpressureController(
                BackpressureConfig.builder().isEnabled(true).maxParallelAgents(32).maxQueueDepth(1).build(),
                sampler);
        MqServerAdapter probe = newAdapter();
        RecordingSubscription probeSubscription = new RecordingSubscription();
        probeSubscription.depth = 5;
        setField(probe, "subscription", probeSubscription);
        probe.setBackpressureController(shared);

        BackpressureStatus beforeProbe = shared.lastStatus();
        int samples = sampler.samples();
        probe.status();
        assertThat(shared.lastStatus()).isSameAs(beforeProbe);
        assertThat(sampler.samples()).isEqualTo(samples);

        // A real sample from another adapter leaves a paused snapshot. A status probe must not.
        shared.evaluate(0, 5);
        assertThat(shared.lastStatus().isPaused()).isTrue();

        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        adapter.setBackpressureController(shared);
        RecordingSubscription subscription = new RecordingSubscription();
        setField(adapter, "subscription", subscription);

        invokeHandleMessage(adapter, newRequest("msg-own-snapshot"));

        assertThat(subscription.actions).doesNotContain("pause").contains("resume");
        assertThat(subscription.prefetch).isEqualTo(32);
    }

    @Test
    void adapterPausesOwnSubscriptionWhenSharedSnapshotIsHealthy() throws Exception {
        BackpressureController shared = rejectingController();
        MqServerAdapter probe = newAdapter();
        setField(probe, "subscription", new RecordingSubscription());
        probe.setBackpressureController(shared);

        BackpressureStatus beforeProbe = shared.lastStatus();
        probe.status();
        assertThat(shared.lastStatus()).isSameAs(beforeProbe);

        shared.evaluate(0, 0);
        assertThat(shared.lastStatus().isPaused()).isFalse();

        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        adapter.setBackpressureController(shared);
        RecordingSubscription subscription = new RecordingSubscription();
        subscription.depth = 5;
        setField(adapter, "subscription", subscription);

        invokeHandleMessage(adapter, newRequest("msg-own-depth"));

        assertThat(adapter.runningTaskCount()).isZero();
        assertThat(subscription.actions).contains("pause").doesNotContain("resume");
        assertThat(subscription.prefetch).isZero();
    }

    @Test
    void taskFinishedInsideSubmitDoesNotStayInRunningTasks() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        BackpressureController controller = new BackpressureController(
                BackpressureConfig.builder()
                        .isEnabled(true)
                        .maxParallelAgents(4)
                        .normalPrefetch(1)
                        .build(),
                new FixedLoadSampler(0.1d, 0.1d));
        adapter.setBackpressureController(controller);
        RecordingSubscription subscription = new RecordingSubscription();
        setField(adapter, "subscription", subscription);
        installExecutor(adapter, new InlineExecutorService());

        invokeHandleMessage(adapter, newRequest("msg-fast"));

        assertThat(runningTasks(adapter)).isEmpty();
        assertThat(adapter.runningTaskCount()).isZero();
        assertThat(adapter.status().get("running_agents")).isEqualTo(0);
        assertThat(controller.lastStatus().runningAgents()).isZero();
        assertThat(controller.lastStatus().isPaused()).isFalse();
        assertThat(subscription.actions).contains("resume").doesNotContain("pause");
        assertThat(subscription.prefetch).isEqualTo(1);
        DmqResponseMessage response = (DmqResponseMessage) mq.produced.get(0);
        assertThat(response.getResultType()).isNotEqualTo(ResultType.ERROR);
        assertThat(response.getBody()).isEqualTo(Map.of("ok", true));
    }

    @Test
    void inFlightTaskStaysRegisteredUntilItFinishes() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        BackpressureController controller = healthyController();
        adapter.setBackpressureController(controller);
        setField(adapter, "subscription", new RecordingSubscription());
        DeferredExecutorService executor = new DeferredExecutorService();
        installExecutor(adapter, executor);

        invokeHandleMessage(adapter, newRequest("msg-held"));

        assertThat(runningTasks(adapter)).containsOnlyKeys("msg-held");
        assertThat(adapter.runningTaskCount()).isEqualTo(1);
        assertThat(adapter.status().get("running_agents")).isEqualTo(1);
        assertThat(controller.lastStatus().runningAgents()).isEqualTo(1);
        assertThat(mq.produced).isEmpty();

        executor.runSubmitted();

        assertThat(runningTasks(adapter)).isEmpty();
        assertThat(adapter.runningTaskCount()).isZero();
        assertThat(adapter.status().get("running_agents")).isEqualTo(0);
        assertThat(mq.produced).hasSize(1);
    }

    @Test
    void oldFinallyDoesNotRemoveReplacementTask() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingQueue mq = new RecordingQueue();
        setField(adapter, "mq", mq);
        setField(adapter, "active", true);
        adapter.setBackpressureController(healthyController());
        RecordingSubscription subscription = new RecordingSubscription();
        setField(adapter, "subscription", subscription);
        DeferredExecutorService executor = new DeferredExecutorService();
        installExecutor(adapter, executor);

        invokeHandleMessage(adapter, newRequest("msg-dup"));

        assertThat(runningTasks(adapter)).containsOnlyKeys("msg-dup");
        MessageTask first = runningTasks(adapter).get("msg-dup");
        assertThat(first.task().isDone()).isFalse();
        assertThat(adapter.runningTaskCount()).isEqualTo(1);

        invokeHandleMessage(adapter, newRequest("msg-dup"));

        MessageTask second = runningTasks(adapter).get("msg-dup");
        assertThat(executor.commands()).hasSize(2);
        assertThat(second).isNotNull().isNotSameAs(first);
        assertThat(second.message()).isNotSameAs(first.message());
        assertThat(first.task().isCancelled()).isTrue();
        assertThat(second.task().isCancelled()).isFalse();
        assertThat(adapter.runningTaskCount()).isEqualTo(1);

        // Duplicate path cancels the first future and returns. Its finally still runs
        // when that runnable starts, and must not take the new task with it.
        int actionsBeforeOldFinally = subscription.actions.size();
        executor.commands().get(0).run();

        assertThat(subscription.actions).hasSizeGreaterThan(actionsBeforeOldFinally);
        assertThat(runningTasks(adapter)).containsOnlyKeys("msg-dup");
        assertThat(runningTasks(adapter).get("msg-dup")).isSameAs(second);
        assertThat(adapter.runningTaskCount()).isEqualTo(1);
        assertThat(adapter.status().get("running_agents")).isEqualTo(1);
        assertThat(second.task().isCancelled()).isFalse();

        invokeTimeoutCancel(adapter, "msg-dup");

        assertThat(runningTasks(adapter).get("msg-dup")).isSameAs(second);
        assertThat(second.task().isCancelled()).isTrue();
        assertThat(adapter.runningTaskCount()).isEqualTo(1);

        executor.commands().get(1).run();

        assertThat(runningTasks(adapter)).isEmpty();
        assertThat(adapter.runningTaskCount()).isZero();
        assertThat(adapter.status().get("running_agents")).isEqualTo(0);
    }

    @Test
    void applyBackpressure_whenPausedAndIdle_resumesAfterLoadDrops() throws Exception {
        AdjustableSampler sampler = new AdjustableSampler(0.95d, 0.1d);
        BackpressureController controller = memoryPauseController(sampler, 60_000L);
        MqServerAdapter adapter = newAdapter();
        try {
            RecordingQueue mq = new RecordingQueue();
            setField(adapter, "mq", mq);
            setField(adapter, "active", true);
            adapter.setBackpressureController(controller);
            RecordingSubscription subscription = new RecordingSubscription();
            setField(adapter, "subscription", subscription);
            installExecutor(adapter, new InlineExecutorService());

            invokeHandleMessage(adapter, newRequest("msg-paused"));

            assertThat(adapter.runningTaskCount()).isZero();
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
            assertThat(controller.lastStatus().isPaused()).isTrue();
            assertThat(subscription.actions).contains("pause").doesNotContain("resume");
            ScheduledFuture<?> pending = recoveryFuture(adapter);
            assertThat((Object) pending).isNotNull();
            assertThat(pending.getDelay(TimeUnit.MILLISECONDS)).isBetween(500L, 1_000L);
            int samplesAfterPause = sampler.samples();

            sampler.memory = 0.1d;
            subscription.resumeLatch = new CountDownLatch(1);
            assertThat(subscription.resumeLatch.await(200, TimeUnit.MILLISECONDS))
                    .as("paused recovery is delayed by about one second")
                    .isFalse();
            assertThat(subscription.resumeLatch.await(5, TimeUnit.SECONDS))
                    .as("load drop resumes consumption")
                    .isTrue();

            assertThat(sampler.samples()).isEqualTo(samplesAfterPause + 1);
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.NORMAL);
            assertThat(controller.lastStatus().isPaused()).isFalse();
            assertThat(subscription.prefetch).isEqualTo(32);
            assertThat(subscription.actions.get(subscription.actions.size() - 1)).isEqualTo("resume");
            DmqResponseMessage response = (DmqResponseMessage) mq.produced.get(0);
            assertThat(response.getResultType()).isNotEqualTo(ResultType.ERROR);
        } finally {
            stopAdapter(adapter);
        }
    }

    @Test
    void applyBackpressure_whenRecoveryBecomesRejecting_doesNotQueueAnother() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        AdjustableSampler sampler = new AdjustableSampler(0.95d, 0.1d);
        BackpressureController controller = new BackpressureController(
                BackpressureConfig.builder()
                        .isEnabled(true)
                        .memoryUsageThreshold(0.85d)
                        .cpuLoadThreshold(0.90d)
                        .sustainedOverloadMillis(3_000L)
                        .maxParallelAgents(32)
                        .maxQueueDepth(4_096)
                        .build(),
                sampler,
                clock::get);
        MqServerAdapter adapter = newAdapter();
        try {
            RecordingSubscription subscription = new RecordingSubscription();
            setField(adapter, "subscription", subscription);
            setField(adapter, "active", true);
            adapter.setBackpressureController(controller);

            invokeApplyBackpressure(adapter);
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
            ScheduledFuture<?> pending = recoveryFuture(adapter);
            assertThat((Object) pending).isNotNull();
            int samplesAtPause = sampler.samples();

            clock.set(1_000L + 3_000L);
            assertThat((Object) pending.get(3, TimeUnit.SECONDS)).isNull();

            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.REJECTING);
            assertThat(sampler.samples()).isEqualTo(samplesAtPause + 1);
            assertThat((Object) recoveryFuture(adapter)).isNull();
            sampler.memory = 0.1d;
            assertThat((Object) recoveryFuture(adapter)).isNull();
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.REJECTING);
            assertThat(subscription.actions).contains("pause").doesNotContain("resume");
        } finally {
            stopAdapter(adapter);
        }
    }

    @Test
    void applyBackpressure_whenRejecting_doesNotScheduleRecovery() throws Exception {
        AdjustableSampler sampler = new AdjustableSampler(0.1d, 0.1d);
        BackpressureController controller = new BackpressureController(
                BackpressureConfig.builder()
                        .isEnabled(true)
                        .maxParallelAgents(32)
                        .maxQueueDepth(1)
                        .build(),
                sampler);
        MqServerAdapter adapter = newAdapter();
        ManualRecoveryScheduler manual = new ManualRecoveryScheduler();
        try {
            RecordingQueue mq = new RecordingQueue();
            setField(adapter, "mq", mq);
            setField(adapter, "active", true);
            adapter.setBackpressureController(controller);
            RecordingSubscription subscription = new RecordingSubscription();
            subscription.depth = 8;
            setField(adapter, "subscription", subscription);
            installScheduler(adapter, manual);

            invokeHandleMessage(adapter, newRequest("msg-reject-stuck"));

            assertThat(adapter.runningTaskCount()).isZero();
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.REJECTING);
            assertThat(manual.delays()).isEmpty();
            assertThat(subscription.actions).contains("pause").doesNotContain("resume");
            int samples = sampler.samples();

            subscription.depth = 0;
            sampler.memory = 0.1d;
            manual.runPending();

            assertThat(manual.delays()).isEmpty();
            assertThat(sampler.samples()).isEqualTo(samples);
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.REJECTING);
            assertThat(controller.lastStatus().isPaused()).isTrue();
            assertThat(subscription.actions).doesNotContain("resume");
        } finally {
            stopAdapter(adapter);
        }
    }

    @Test
    void applyBackpressure_whenRecoveryAlreadyQueued_keepsASingleTask() throws Exception {
        AdjustableSampler sampler = new AdjustableSampler(0.95d, 0.1d);
        BackpressureController controller = memoryPauseController(sampler, 60_000L);
        MqServerAdapter adapter = newAdapter();
        ManualRecoveryScheduler manual = new ManualRecoveryScheduler();
        try {
            setField(adapter, "active", true);
            adapter.setBackpressureController(controller);
            setField(adapter, "subscription", new RecordingSubscription());
            installScheduler(adapter, manual);

            invokeApplyBackpressure(adapter);
            invokeApplyBackpressure(adapter);
            invokeApplyBackpressure(adapter);

            assertThat(manual.delays()).containsExactly(1_000L);
            assertThat(manual.commands()).hasSize(1);
            assertThat(sampler.samples()).isEqualTo(3);
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
        } finally {
            stopAdapter(adapter);
        }
    }

    @Test
    void applyBackpressure_whenPausedRecoveryStillOverLimit_staysPausedThenResumes() throws Exception {
        AdjustableSampler sampler = new AdjustableSampler(0.95d, 0.1d);
        BackpressureController controller = memoryPauseController(sampler, 60_000L);
        MqServerAdapter adapter = newAdapter();
        ManualRecoveryScheduler manual = new ManualRecoveryScheduler();
        try {
            setField(adapter, "active", true);
            adapter.setBackpressureController(controller);
            RecordingSubscription subscription = new RecordingSubscription();
            setField(adapter, "subscription", subscription);
            installScheduler(adapter, manual);

            invokeApplyBackpressure(adapter);

            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
            assertThat(controller.lastStatus().isPaused()).isTrue();
            assertThat(subscription.actions).contains("pause").doesNotContain("resume");
            assertThat(manual.delays()).containsExactly(1_000L);
            assertThat(manual.commands()).hasSize(1);

            manual.commands().get(0).run();

            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
            assertThat(controller.lastStatus().isPaused()).isTrue();
            assertThat(subscription.actions).containsOnly("pause");
            assertThat(manual.delays()).containsExactly(1_000L, 1_000L);
            assertThat(manual.commands()).hasSize(2);
            assertThat((Object) recoveryFuture(adapter)).isNotNull();

            invokeApplyBackpressure(adapter);
            invokeApplyBackpressure(adapter);
            assertThat(manual.delays()).containsExactly(1_000L, 1_000L);
            assertThat(manual.commands()).hasSize(2);

            sampler.memory = 0.1d;
            manual.commands().get(1).run();

            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.NORMAL);
            assertThat(controller.lastStatus().isPaused()).isFalse();
            assertThat(subscription.actions.get(subscription.actions.size() - 1)).isEqualTo("resume");
            assertThat(subscription.prefetch).isEqualTo(32);
            assertThat((Object) recoveryFuture(adapter)).isNull();
            assertThat(manual.delays()).containsExactly(1_000L, 1_000L);
            assertThat(manual.commands()).hasSize(2);
        } finally {
            stopAdapter(adapter);
        }
    }

    @Test
    void stop_whenRecoveryPending_cancelsBeforeItRuns() throws Exception {
        AdjustableSampler sampler = new AdjustableSampler(0.95d, 0.1d);
        BackpressureController controller = memoryPauseController(sampler, 60_000L);
        MqServerAdapter adapter = newAdapter();
        ManualRecoveryScheduler manual = new ManualRecoveryScheduler();
        try {
            setField(adapter, "active", true);
            adapter.setBackpressureController(controller);
            setField(adapter, "subscription", new RecordingSubscription());
            installScheduler(adapter, manual);

            invokeApplyBackpressure(adapter);
            int samples = sampler.samples();
            ScheduledFuture<?> pending = manual.futures().get(0);
            assertThat(pending.isDone()).isFalse();

            adapter.stop().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertThat(pending.isCancelled()).isTrue();
            manual.commands().get(0).run();
            assertThat(sampler.samples()).isEqualTo(samples);
            assertThat(controller.lastStatus().state()).isEqualTo(BackpressureState.PAUSED);
        } finally {
            stopAdapter(adapter);
        }
    }

    private static MqServerAdapter newAdapter() {
        return new MqServerAdapter(
                "agent-1",
                "agent.topic",
                inputs -> Map.of("ok", true),
                inputs -> List.<Object>of("chunk").iterator());
    }

    private static DmqRequestMessage newRequest(String messageId) {
        DmqRequestMessage request = new DmqRequestMessage();
        request.setMessageId(messageId);
        request.setSenderId("caller");
        request.setReplyTopic("reply.topic");
        request.setType(DMessageType.INPUT);
        request.setBody(Map.of("query", "hello"));
        return request;
    }

    private static BackpressureController rejectingController() {
        return new BackpressureController(
                BackpressureConfig.builder()
                        .isEnabled(true)
                        .maxParallelAgents(32)
                        .maxQueueDepth(1)
                        .build(),
                new FixedLoadSampler(0.1d, 0.1d));
    }

    private static BackpressureController healthyController() {
        return new BackpressureController(
                BackpressureConfig.builder().isEnabled(true).maxParallelAgents(32).build(),
                new FixedLoadSampler(0.1d, 0.1d));
    }

    private static void invokeHandleMessage(MqServerAdapter adapter, DmqRequestMessage message) throws Exception {
        Method method = MqServerAdapter.class.getDeclaredMethod("handleMessage", DmqRequestMessage.class);
        method.setAccessible(true);
        method.invoke(adapter, message);
    }

    private static void invokeProcessMessage(MqServerAdapter adapter, DmqRequestMessage message) throws Exception {
        Method method = MqServerAdapter.class.getDeclaredMethod(
                "processMessage", DmqRequestMessage.class, MessageTask.class);
        method.setAccessible(true);
        method.invoke(adapter, message, new MessageTask(message, CompletableFuture.completedFuture(null)));
    }

    private static void invokeTimeoutCancel(MqServerAdapter adapter, String messageId) throws Exception {
        Method method = MqServerAdapter.class.getDeclaredMethod("timeoutCancel", String.class);
        method.setAccessible(true);
        method.invoke(adapter, messageId);
    }

    private static void invokeApplyBackpressure(MqServerAdapter adapter) throws Exception {
        Method method = MqServerAdapter.class.getDeclaredMethod("applyBackpressure");
        method.setAccessible(true);
        method.invoke(adapter);
    }

    private static BackpressureController memoryPauseController(LoadSampler sampler, long sustainedOverloadMillis) {
        return new BackpressureController(
                BackpressureConfig.builder()
                        .isEnabled(true)
                        .memoryUsageThreshold(0.85d)
                        .cpuLoadThreshold(0.90d)
                        .sustainedOverloadMillis(sustainedOverloadMillis)
                        .maxParallelAgents(32)
                        .normalPrefetch(32)
                        .maxQueueDepth(4_096)
                        .build(),
                sampler);
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void installExecutor(MqServerAdapter adapter, ExecutorService executor) throws Exception {
        Field field = MqServerAdapter.class.getDeclaredField("executor");
        field.setAccessible(true);
        Object current = field.get(adapter);
        field.set(adapter, executor);
        if (current instanceof ExecutorService previous) {
            previous.shutdownNow();
        }
    }

    private static void installScheduler(MqServerAdapter adapter, ScheduledExecutorService scheduler) throws Exception {
        replaceField(adapter, "scheduler", scheduler);
    }

    private static ScheduledFuture<?> recoveryFuture(MqServerAdapter adapter) throws Exception {
        Field field = MqServerAdapter.class.getDeclaredField("pausedRecovery");
        field.setAccessible(true);
        return (ScheduledFuture<?>) field.get(adapter);
    }

    private static void stopAdapter(MqServerAdapter adapter) throws Exception {
        Field activeField = MqServerAdapter.class.getDeclaredField("active");
        activeField.setAccessible(true);
        if (!activeField.getBoolean(adapter)) {
            activeField.setBoolean(adapter, true);
        }
        adapter.stop().toCompletableFuture().get(5, TimeUnit.SECONDS);
        Field schedulerField = MqServerAdapter.class.getDeclaredField("scheduler");
        schedulerField.setAccessible(true);
        ExecutorService scheduler = (ExecutorService) schedulerField.get(adapter);
        scheduler.shutdownNow();
        assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    private static void replaceField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        Object current = field.get(target);
        field.set(target, value);
        if (current instanceof ExecutorService previous && previous != value) {
            previous.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MessageTask> runningTasks(MqServerAdapter adapter) throws Exception {
        Field field = MqServerAdapter.class.getDeclaredField("runningTasks");
        field.setAccessible(true);
        return (Map<String, MessageTask>) field.get(adapter);
    }

    private static long overloadSince(BackpressureController controller) throws Exception {
        Field field = BackpressureController.class.getDeclaredField("overloadSinceMillis");
        field.setAccessible(true);
        return field.getLong(controller);
    }

    private static final class CountingSampler implements LoadSampler {
        private final AtomicInteger samples = new AtomicInteger();
        private double memory;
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

    private static final class FixedLoadSampler implements LoadSampler {
        private final double memory;
        private final double cpu;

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

    private static final class RecordingQueue extends MessageQueueBase {
        private final List<QueueMessage> produced = new CopyOnWriteArrayList<>();

        @Override
        public void start() {
            // Unused by these tests; the adapter is driven through handleMessage.
        }

        @Override
        public void stop() {
            // Unused by these tests.
        }

        @Override
        public SubscriptionBase subscribe(String topic) {
            return new RecordingSubscription();
        }

        @Override
        public void unsubscribe(String topic) {
            // Unused by these tests.
        }

        @Override
        public void produceMessage(String topic, QueueMessage message) {
            produced.add(message);
        }
    }

    private static final class RecordingSubscription extends SubscriptionBase {
        private final List<String> actions = new CopyOnWriteArrayList<>();
        private volatile CountDownLatch resumeLatch;
        private int depth;
        private int prefetch;

        @Override
        public void pause() {
            actions.add("pause");
        }

        @Override
        public void resume() {
            actions.add("resume");
            CountDownLatch latch = resumeLatch;
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public void setPrefetch(int prefetch) {
            this.prefetch = prefetch;
        }

        @Override
        public int queuedDepth() {
            return depth;
        }
    }

    /**
     * Runs the submitted task before {@code submit} returns, so {@code processMessage}'s
     * {@code finally} removes the id before {@code runningTasks.put}.
     */
    private static final class InlineExecutorService extends AbstractExecutorService {
        private boolean isShutdown;

        @Override
        public void shutdown() {
            isShutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            isShutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return isShutdown;
        }

        @Override
        public boolean isTerminated() {
            return isShutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isShutdown;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }

    /**
     * Holds every submitted task until the test runs it, so registration and completion
     * stay in a fixed order. Later submits do not drop earlier runnables.
     */
    private static final class DeferredExecutorService extends AbstractExecutorService {
        private final List<Runnable> commands = new ArrayList<>();
        private Runnable submitted;
        private boolean isShutdown;

        @Override
        public void shutdown() {
            isShutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            isShutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return isShutdown;
        }

        @Override
        public boolean isTerminated() {
            return isShutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isShutdown;
        }

        @Override
        public void execute(Runnable command) {
            submitted = command;
            commands.add(command);
        }

        private void runSubmitted() {
            submitted.run();
        }

        private List<Runnable> commands() {
            return commands;
        }
    }

    /**
     * Records delayed recovery tasks and runs them only when the test says so.
     */
    private static final class ManualRecoveryScheduler extends AbstractExecutorService
            implements ScheduledExecutorService {
        private final List<Runnable> commands = new CopyOnWriteArrayList<>();
        private final List<Long> delays = new CopyOnWriteArrayList<>();
        private final List<ManualFuture> futures = new CopyOnWriteArrayList<>();
        private boolean isShutdown;

        private List<Runnable> commands() {
            return commands;
        }

        private List<Long> delays() {
            return delays;
        }

        private List<ManualFuture> futures() {
            return futures;
        }

        private void runPending() {
            for (Runnable command : commands) {
                command.run();
            }
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (isShutdown) {
                throw new RejectedExecutionException("scheduler shut down");
            }
            ManualFuture future = new ManualFuture();
            commands.add(command);
            delays.add(unit.toMillis(delay));
            futures.add(future);
            return future;
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException("schedule callable");
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period,
                TimeUnit unit) {
            throw new UnsupportedOperationException("scheduleAtFixedRate");
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
                TimeUnit unit) {
            throw new UnsupportedOperationException("scheduleWithFixedDelay");
        }

        @Override
        public void execute(Runnable command) {
            throw new UnsupportedOperationException("execute");
        }

        @Override
        public void shutdown() {
            isShutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            isShutdown = true;
            return List.copyOf(commands);
        }

        @Override
        public boolean isShutdown() {
            return isShutdown;
        }

        @Override
        public boolean isTerminated() {
            return isShutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isShutdown;
        }
    }

    private static final class ManualFuture implements ScheduledFuture<Object> {
        private volatile boolean isCancelled;
        private volatile boolean isDone;

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (isDone) {
                return false;
            }
            isCancelled = true;
            isDone = true;
            return true;
        }

        @Override
        public boolean isCancelled() {
            return isCancelled;
        }

        @Override
        public boolean isDone() {
            return isDone;
        }

        @Override
        public Object get() throws InterruptedException, ExecutionException {
            return null;
        }

        @Override
        public Object get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException {
            return null;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0L;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }

    private static final class AdjustableSampler implements LoadSampler {
        private final AtomicInteger memorySamples = new AtomicInteger();
        private volatile double memory;
        private volatile double cpu;

        private AdjustableSampler(double memory, double cpu) {
            this.memory = memory;
            this.cpu = cpu;
        }

        private int samples() {
            return memorySamples.get();
        }

        @Override
        public double memoryUsageRatio() {
            memorySamples.incrementAndGet();
            return memory;
        }

        @Override
        public double cpuLoadRatio() {
            return cpu;
        }
    }
}

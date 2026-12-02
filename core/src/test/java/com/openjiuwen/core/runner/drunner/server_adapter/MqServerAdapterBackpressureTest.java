/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.server_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.runner.BackpressureConfig;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureController;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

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
    void statusExposesBackpressureSnapshot() throws Exception {
        MqServerAdapter adapter = newAdapter();
        RecordingSubscription subscription = new RecordingSubscription();
        subscription.depth = 8;
        setField(adapter, "subscription", subscription);
        adapter.setBackpressureController(rejectingController());

        Map<String, Object> status = adapter.status();
        @SuppressWarnings("unchecked")
        Map<String, Object> backpressure = (Map<String, Object>) status.get("backpressure");
        assertThat(backpressure.get("state")).isEqualTo("REJECTING");
        assertThat(backpressure.get("reason")).isEqualTo("queue_depth");
        assertThat(backpressure.get("paused")).isEqualTo(true);
        assertThat(status.get("queue_depth")).isEqualTo(8);
    }

    @Test
    void adapterIgnoresSnapshotLeftOnSharedControllerByAnotherStatusProbe() throws Exception {
        BackpressureController shared = rejectingController();
        MqServerAdapter probe = newAdapter();
        RecordingSubscription probeSubscription = new RecordingSubscription();
        probeSubscription.depth = 5;
        setField(probe, "subscription", probeSubscription);
        probe.setBackpressureController(shared);

        // status() on another adapter evaluates on the shared controller and leaves a paused snapshot.
        probe.status();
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

        probe.status();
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
        Method method = MqServerAdapter.class.getDeclaredMethod("processMessage", DmqRequestMessage.class);
        method.setAccessible(true);
        method.invoke(adapter, message);
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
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
        private int depth;
        private int prefetch;

        @Override
        public void pause() {
            actions.add("pause");
        }

        @Override
        public void resume() {
            actions.add("resume");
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
}

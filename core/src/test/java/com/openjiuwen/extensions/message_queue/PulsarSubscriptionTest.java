/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.message_queue;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.runner.drunner.dmessage_queue.MessageSerializer;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DMessageType;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqRequestMessage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

class PulsarSubscriptionTest {
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        return new Thread(runnable, "pulsar-subscription-test");
    });

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void messageReceivedWhilePausingIsStillHandledAndAcknowledged() throws Exception {
        FakeConsumer consumer = new FakeConsumer();
        CountDownLatch handled = new CountDownLatch(1);
        List<Object> payloads = new CopyOnWriteArrayList<>();
        PulsarSubscription subscription = newSubscription(consumer, payloads, handled);
        subscription.activate();
        // The consume loop is blocked inside receive() when pause() lands.
        assertThat(consumer.receiving.await(2, TimeUnit.SECONDS)).isTrue();

        subscription.pause();
        consumer.messages.add(message("paused-in-flight", "payload"));

        assertThat(handled.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(consumer.acknowledgedOnce.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(consumer.acknowledged).hasSize(1);
        assertThat(payloads).singleElement().isInstanceOf(DmqRequestMessage.class);
        assertThat(((DmqRequestMessage) payloads.get(0)).getMessageId()).isEqualTo("paused-in-flight");
        subscription.deactivate();
    }

    @Test
    void receiveTimeoutKeepsLoopPolling() throws Exception {
        FakeConsumer consumer = new FakeConsumer();
        CountDownLatch handled = new CountDownLatch(1);
        List<Object> payloads = new CopyOnWriteArrayList<>();
        PulsarSubscription subscription = newSubscription(consumer, payloads, handled);
        subscription.activate();
        assertThat(consumer.timedOut.await(2, TimeUnit.SECONDS)).isTrue();

        consumer.messages.add(message("after-timeout", "payload"));

        assertThat(handled.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(consumer.acknowledgedOnce.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(consumer.acknowledged).hasSize(1);
        assertThat(((DmqRequestMessage) payloads.get(0)).getMessageId()).isEqualTo("after-timeout");
        subscription.deactivate();
    }

    @Test
    void pausedLoopDoesNotPullUntilResumed() throws Exception {
        FakeConsumer consumer = new FakeConsumer();
        consumer.messages.add(message("held-1", "payload"));
        CountDownLatch handled = new CountDownLatch(1);
        List<Object> payloads = new CopyOnWriteArrayList<>();
        PulsarSubscription subscription = newSubscription(consumer, payloads, handled);

        subscription.pause();
        subscription.activate();

        TimeUnit.MILLISECONDS.sleep(200L);
        assertThat(consumer.receiveCalls.get()).isZero();
        assertThat(handled.getCount()).isEqualTo(1L);
        assertThat(consumer.acknowledged).isEmpty();

        subscription.resume();
        assertThat(handled.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(consumer.acknowledgedOnce.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(consumer.acknowledged).hasSize(1);
        assertThat(((DmqRequestMessage) payloads.get(0)).getMessageId()).isEqualTo("held-1");
        subscription.deactivate();
    }

    @Test
    void queuedDepthMatchesConsumerQueueSize() {
        FakeConsumer consumer = new FakeConsumer();
        consumer.queuedMessages = 6;
        PulsarSubscription subscription = new PulsarSubscription("topic-a", consumer, executor);

        assertThat(subscription.queuedDepth()).isEqualTo(6);
    }

    @Test
    void queuedDepthIsZeroWhenConsumerCannotReport() {
        PulsarSubscription unimplemented = new PulsarSubscription("topic-a", new DepthlessConsumer(), executor);
        assertThat(unimplemented.queuedDepth()).isZero();

        FakeConsumer failing = new FakeConsumer();
        failing.queueDepthError = new IllegalStateException("unavailable");
        PulsarSubscription subscription = new PulsarSubscription("topic-a", failing, executor);
        assertThat(subscription.queuedDepth()).isZero();
    }

    @Test
    void reflectiveConsumerQueueDepthIsSafe() throws Exception {
        Class<?> type = Class.forName(
                "com.openjiuwen.extensions.message_queue.MessageQueuePulsar$ReflectivePulsarConsumer");
        Constructor<?> constructor = type.getDeclaredConstructor(Object.class);
        constructor.setAccessible(true);
        Method depth = type.getDeclaredMethod("getNumMessagesInQueue");

        Object positive = constructor.newInstance(new QueueDepthDelegate(4, false));
        assertThat(depth.invoke(positive)).isEqualTo(4);

        Object negative = constructor.newInstance(new QueueDepthDelegate(-3, false));
        assertThat(depth.invoke(negative)).isEqualTo(0);

        Object missing = constructor.newInstance(new Object());
        assertThat(depth.invoke(missing)).isEqualTo(0);

        Object failing = constructor.newInstance(new QueueDepthDelegate(4, true));
        assertThat(depth.invoke(failing)).isEqualTo(0);
    }

    private PulsarSubscription newSubscription(FakeConsumer consumer, List<Object> payloads, CountDownLatch handled) {
        PulsarSubscription subscription = new PulsarSubscription("topic-a", consumer, executor);
        subscription.setMessageHandler(payload -> {
            payloads.add(payload);
            handled.countDown();
            return CompletableFuture.completedFuture(null);
        });
        return subscription;
    }

    private static MessageQueuePulsar.PulsarMessage message(String messageId, Object body) {
        DmqRequestMessage request = new DmqRequestMessage();
        request.setMessageId(messageId);
        request.setType(DMessageType.INPUT);
        request.setPayload(body);
        return new FakeMessage(MessageSerializer.serializeMessage(request));
    }

    /**
     * Pulsar consumer double: {@code receive()} blocks until a message shows up or the call
     * times out, mirroring the {@code TimeoutException} raised by the real client.
     */
    private static final class FakeConsumer implements MessageQueuePulsar.PulsarConsumer {
        private final BlockingQueue<MessageQueuePulsar.PulsarMessage> messages = new LinkedBlockingQueue<>();
        private final List<MessageQueuePulsar.PulsarMessage> acknowledged = new CopyOnWriteArrayList<>();
        private final CountDownLatch acknowledgedOnce = new CountDownLatch(1);
        private final AtomicInteger receiveCalls = new AtomicInteger();
        private final CountDownLatch receiving = new CountDownLatch(1);
        private final CountDownLatch timedOut = new CountDownLatch(1);
        private int queuedMessages;
        private RuntimeException queueDepthError;

        @Override
        public int getNumMessagesInQueue() {
            if (queueDepthError != null) {
                throw queueDepthError;
            }
            return queuedMessages;
        }

        @Override
        public MessageQueuePulsar.PulsarMessage receive(long timeoutMillis) throws Exception {
            receiveCalls.incrementAndGet();
            receiving.countDown();
            MessageQueuePulsar.PulsarMessage message =
                    messages.poll(Math.min(timeoutMillis, 20L), TimeUnit.MILLISECONDS);
            if (message == null) {
                timedOut.countDown();
                throw new TimeoutException("timeout");
            }
            return message;
        }

        @Override
        public void acknowledge(MessageQueuePulsar.PulsarMessage message) {
            acknowledged.add(message);
            acknowledgedOnce.countDown();
        }

        @Override
        public void close() {
            // The test shuts the executor down in tearDown.
        }
    }

    private record FakeMessage(byte[] data) implements MessageQueuePulsar.PulsarMessage {
    }

    /**
     * Consumer that leaves {@code getNumMessagesInQueue} to the interface default.
     */
    private static final class DepthlessConsumer implements MessageQueuePulsar.PulsarConsumer {
        @Override
        public MessageQueuePulsar.PulsarMessage receive(long timeoutMillis) {
            throw new UnsupportedOperationException("unused");
        }

        @Override
        public void acknowledge(MessageQueuePulsar.PulsarMessage message) {
            // Depth-only double.
        }

        @Override
        public void close() {
            // Depth-only double.
        }
    }

    /**
     * Stand-in for a runtime Pulsar consumer. The method name matches the client API.
     */
    private static final class QueueDepthDelegate {
        private final int depth;
        private final boolean shouldFail;

        private QueueDepthDelegate(int depth, boolean shouldFail) {
            this.depth = depth;
            this.shouldFail = shouldFail;
        }

        public int getNumMessagesInQueue() {
            if (shouldFail) {
                throw new IllegalStateException("unavailable");
            }
            return depth;
        }
    }
}

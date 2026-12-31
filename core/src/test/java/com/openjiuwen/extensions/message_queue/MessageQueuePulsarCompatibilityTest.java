package com.openjiuwen.extensions.message_queue;

import com.openjiuwen.core.runner.PulsarConfig;
import com.openjiuwen.core.runner.drunner.dmessage_queue.MessageQueueFactory;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DMessageType;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqRequestMessage;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqResponseMessage;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.ResultType;
import com.openjiuwen.core.runner.MessageQueueConfig;
import com.openjiuwen.core.runner.MessageQueueType;
import com.openjiuwen.core.runner.mq.SubscriptionBase;
import com.openjiuwen.extensions.message_queue.MessageQueuePulsar.PulsarClient;
import com.openjiuwen.extensions.message_queue.MessageQueuePulsar.PulsarClientFactory;
import com.openjiuwen.extensions.message_queue.MessageQueuePulsar.PulsarConsumer;
import com.openjiuwen.extensions.message_queue.MessageQueuePulsar.PulsarConsumerType;
import com.openjiuwen.extensions.message_queue.MessageQueuePulsar.PulsarMessage;
import com.openjiuwen.extensions.message_queue.MessageQueuePulsar.PulsarProducer;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class MessageQueuePulsarCompatibilityTest {

    @Test
    void factoryShouldInstantiatePulsarExtensionByReflection() {
        MessageQueueConfig config = MessageQueueConfig.builder()
                .type(MessageQueueType.PULSAR.getValue())
                .pulsarConfig(PulsarConfig.builder().url("pulsar://localhost:6650").build())
                .build();

        Object mq = MessageQueueFactory.create(config);

        assertThat(mq).isInstanceOf(MessageQueuePulsar.class);
    }

    @Test
    void pulsarExtensionShouldDispatchSerializedDistributedMessages() throws Exception {
        FakePulsarClientFactory factory = new FakePulsarClientFactory();
        MessageQueuePulsar mq = new MessageQueuePulsar(
                PulsarConfig.builder().url("pulsar://fake").build(), factory, 10);
        mq.start();

        SubscriptionBase subscription = mq.subscribe("reply-topic");
        BlockingQueue<DmqResponseMessage> received = new LinkedBlockingQueue<>();
        subscription.setMessageHandler(message -> {
            if (message instanceof DmqResponseMessage response) {
                received.add(response);
            }
            return CompletableFuture.completedFuture(null);
        });
        subscription.activate();

        DmqResponseMessage response = new DmqResponseMessage();
        response.setMessageId("msg-1");
        response.setSenderId("sender-1");
        response.setReceiverId("receiver-1");
        response.setRequestId("req-1");
        response.setType(DMessageType.OUTPUT);
        response.setResultType(ResultType.MESSAGE);
        response.setBody(Map.of("answer", "ok"));
        mq.produceMessage("reply-topic", response);

        DmqResponseMessage actual = received.poll(3, TimeUnit.SECONDS);
        assertThat(actual).isNotNull();
        assertThat(actual.getMessageId()).isEqualTo("msg-1");
        assertThat(actual.getBody()).isEqualTo(Map.of("answer", "ok"));

        mq.stop();
    }

    @Test
    void pulsarExtensionShouldRoundTripRequestMessages() throws Exception {
        FakePulsarClientFactory factory = new FakePulsarClientFactory();
        MessageQueuePulsar mq = new MessageQueuePulsar(
                PulsarConfig.builder().url("pulsar://fake").build(), factory, 10);
        mq.start();

        SubscriptionBase subscription = mq.subscribe("agent-topic");
        BlockingQueue<DmqRequestMessage> received = new LinkedBlockingQueue<>();
        subscription.setMessageHandler(message -> {
            if (message instanceof DmqRequestMessage request) {
                received.add(request);
            }
            return CompletableFuture.completedFuture(null);
        });
        subscription.activate();

        DmqRequestMessage request = new DmqRequestMessage();
        request.setMessageId("msg-2");
        request.setSenderId("sender-2");
        request.setReceiverId("receiver-2");
        request.setReplyTopic("reply-topic");
        request.setType(DMessageType.INPUT);
        request.setBody(Map.of("query", "hello"));
        mq.produceMessage("agent-topic", request);

        DmqRequestMessage actual = received.poll(3, TimeUnit.SECONDS);
        assertThat(actual).isNotNull();
        assertThat(actual.getReplyTopic()).isEqualTo("reply-topic");
        assertThat(actual.getBody()).isEqualTo(Map.of("query", "hello"));

        mq.stop();
    }

    @Test
    void pulsarSubscriptionPauseStopsFetchingUntilResume() throws Exception {
        FakePulsarClientFactory factory = new FakePulsarClientFactory();
        MessageQueuePulsar mq = new MessageQueuePulsar(
                PulsarConfig.builder().url("pulsar://fake").build(), factory, 10);
        mq.start();

        SubscriptionBase subscription = mq.subscribe("agent-topic");
        BlockingQueue<DmqRequestMessage> received = new LinkedBlockingQueue<>();
        subscription.setMessageHandler(message -> {
            if (message instanceof DmqRequestMessage request) {
                received.add(request);
            }
            return CompletableFuture.completedFuture(null);
        });
        subscription.activate();
        subscription.pause();

        DmqRequestMessage request = new DmqRequestMessage();
        request.setMessageId("paused-1");
        request.setSenderId("sender-2");
        request.setReplyTopic("reply-topic");
        request.setType(DMessageType.INPUT);
        request.setBody(Map.of("query", "hello"));
        mq.produceMessage("agent-topic", request);

        assertThat(received.poll(400, TimeUnit.MILLISECONDS)).isNull();
        assertThat(subscription.isPaused()).isTrue();

        subscription.resume();
        DmqRequestMessage actual = received.poll(3, TimeUnit.SECONDS);
        assertThat(actual).isNotNull();
        assertThat(actual.getMessageId()).isEqualTo("paused-1");
        mq.stop();
    }

    static final class FakePulsarClientFactory implements PulsarClientFactory {
        private final Map<String, BlockingQueue<byte[]>> topics = new ConcurrentHashMap<>();

        @Override
        public PulsarClient create(String url) {
            return new FakePulsarClient(topics);
        }

        private static final class FakePulsarClient implements PulsarClient {
            private final Map<String, BlockingQueue<byte[]>> topics;

            private FakePulsarClient(Map<String, BlockingQueue<byte[]>> topics) {
                this.topics = topics;
            }

            @Override
            public PulsarConsumer subscribe(String topic, String subscriptionName,
                    PulsarConsumerType consumerType) {
                BlockingQueue<byte[]> queue = topics.computeIfAbsent(topic, ignored -> new LinkedBlockingQueue<>());
                return new FakePulsarConsumer(queue);
            }

            @Override
            public PulsarProducer createProducer(String topic) {
                BlockingQueue<byte[]> queue = topics.computeIfAbsent(topic, ignored -> new LinkedBlockingQueue<>());
                return new FakePulsarProducer(queue);
            }

            @Override
            public void close() {
                topics.clear();
            }
        }

        private static final class FakePulsarConsumer implements PulsarConsumer {
            private static final long POLL_SLICE_MILLIS = 20L;

            private final BlockingQueue<byte[]> queue;
            private volatile boolean isPaused;

            private FakePulsarConsumer(BlockingQueue<byte[]> queue) {
                this.queue = queue;
            }

            @Override
            public PulsarMessage receive(long timeoutMillis) throws InterruptedException, TimeoutException {
                long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMillis);
                while (System.currentTimeMillis() < deadline) {
                    if (isPaused) {
                        TimeUnit.MILLISECONDS.sleep(POLL_SLICE_MILLIS);
                        continue;
                    }
                    byte[] data = queue.poll(POLL_SLICE_MILLIS, TimeUnit.MILLISECONDS);
                    if (data == null) {
                        continue;
                    }
                    if (isPaused) {
                        queue.offer(data);
                        continue;
                    }
                    return () -> data;
                }
                throw new TimeoutException("no message");
            }

            @Override
            public void acknowledge(PulsarMessage message) {
                // The compatibility test only checks delivery, not acknowledgements.
            }

            @Override
            public void pause() {
                isPaused = true;
            }

            @Override
            public void resume() {
                isPaused = false;
            }

            @Override
            public void close() {
                // The queue is owned by the factory and cleared when the client closes.
            }
        }

        private static final class FakePulsarProducer implements PulsarProducer {
            private final BlockingQueue<byte[]> queue;

            private FakePulsarProducer(BlockingQueue<byte[]> queue) {
                this.queue = queue;
            }

            @Override
            public void send(byte[] content, String partitionKey) {
                queue.add(content);
            }

            @Override
            public void close() {
                // The queue is owned by the factory and cleared when the client closes.
            }
        }
    }
}

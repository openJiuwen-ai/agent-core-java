/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.message_queue;

import com.openjiuwen.core.runner.drunner.dmessage_queue.MessageSerializer;
import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqMessage;
import com.openjiuwen.core.runner.mq.AsyncMessageHandler;
import com.openjiuwen.core.runner.mq.SubscriptionBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Pulsar-backed subscription consumer loop.
 *
 * <p>Mirrors Python's {@code PulsarSubscription} in
 * {@code openjiuwen/extensions/message_queue/message_queue_pulsar.py}.</p>
 */
public class PulsarSubscription extends SubscriptionBase {
    private static final Logger LOGGER = LoggerFactory.getLogger(PulsarSubscription.class);
    private static final Duration RECEIVE_TIMEOUT = Duration.ofSeconds(1);
    private static final int DEFAULT_PREFETCH = 32;
    private static final long PAUSED_POLL_INTERVAL_MILLIS = 50L;

    private final String topic;
    private final MessageQueuePulsar.PulsarConsumer consumer;
    private final ExecutorService executor;

    private AsyncMessageHandler<Object, Object> handler;
    private Future<?> task;
    private volatile boolean active;
    private volatile boolean isPaused;
    private volatile int prefetch = DEFAULT_PREFETCH;

    public PulsarSubscription(String topic, MessageQueuePulsar.PulsarConsumer consumer, ExecutorService executor) {
        this.topic = topic;
        this.consumer = Objects.requireNonNull(consumer, "consumer");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public void setMessageHandler(AsyncMessageHandler<Object, Object> handler) {
        this.handler = handler;
    }

    @Override
    public void activate() {
        if (!active) {
            active = true;
            task = executor.submit(this::consumeLoop);
            LOGGER.info("[PulsarSubscription] activated topic={}", topic);
        }
    }

    @Override
    public void deactivate() {
        if (!active) {
            return;
        }
        active = false;
        if (task != null) {
            task.cancel(true);
        }
        try {
            executor.submit(() -> {
                consumer.close();
                return null;
            }).get();
        } catch (Exception exception) {
            LOGGER.warn("[PulsarSubscription] close consumer failed topic={}", topic, exception);
        }
        awaitCancelledTask();
        task = null;
        LOGGER.info("[PulsarSubscription] deactivated topic={}", topic);
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public void pause() {
        isPaused = true;
        consumer.pause();
    }

    @Override
    public void resume() {
        isPaused = false;
        consumer.resume();
    }

    @Override
    public boolean isPaused() {
        return isPaused;
    }

    @Override
    public void setPrefetch(int prefetch) {
        this.prefetch = Math.max(0, prefetch);
        if (this.prefetch == 0) {
            pause();
        }
    }

    @Override
    public int getPrefetch() {
        return prefetch;
    }

    /**
     * Local messages the Pulsar consumer has pulled but not yet delivered.
     *
     * <p>Returns {@code 0} when the consumer cannot report a depth, so a health
     * probe keeps running.</p>
     *
     * @return non-negative unconsumed count
     */
    @Override
    public int queuedDepth() {
        try {
            int depth = consumer.getNumMessagesInQueue();
            if (depth < 0) {
                return 0;
            }
            return depth;
        } catch (IllegalStateException | UnsupportedOperationException exception) {
            LOGGER.warn("[PulsarSubscription] queued depth unavailable topic={}: {}",
                    topic, exception.getMessage());
            return 0;
        }
    }

    private void consumeLoop() {
        while (active) {
            try {
                if (isPaused) {
                    TimeUnit.MILLISECONDS.sleep(PAUSED_POLL_INTERVAL_MILLIS);
                    continue;
                }
                MessageQueuePulsar.PulsarMessage message = consumer.receive(RECEIVE_TIMEOUT.toMillis());
                // receive() already pulled this message from the broker: deliver and acknowledge it
                // even when a pause arrived meanwhile, otherwise it only comes back on redelivery
                // (persistent topics) or is lost outright (non-persistent).
                DmqMessage payload = MessageSerializer.deserializeMessage(message.data());
                LOGGER.info("[PulsarSubscription] Received message, topic={}, message_id={}, type:{}",
                        topic, payload.getMessageId(), payload.getClass().getSimpleName());
                AsyncMessageHandler<Object, Object> currentHandler = handler;
                if (currentHandler != null) {
                    currentHandler.handle(payload).get();
                }
                consumer.acknowledge(message);
            } catch (TimeoutException timeout) {
                // Python catches pulsar.Timeout and continues polling.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception exception) {
                LOGGER.warn("[PulsarSubscription] receive error: {}", exception.getMessage(), exception);
            }
        }
    }

    private void awaitCancelledTask() {
        if (task == null || task.isDone()) {
            return;
        }
        try {
            task.get(100, TimeUnit.MILLISECONDS);
        } catch (CancellationException ignored) {
            // Expected after deactivate cancels the consume loop.
        } catch (Exception ignored) {
            // Python swallows CancelledError during deactivation.
        }
    }
}

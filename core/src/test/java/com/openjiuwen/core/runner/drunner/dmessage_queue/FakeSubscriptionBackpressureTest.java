/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.dmessage_queue;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.runner.drunner.dmessage_queue.message.DmqResponseMessage;
import com.openjiuwen.core.runner.mq.SubscriptionBase;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

class FakeSubscriptionBackpressureTest {

    @Test
    void pauseRetainsMessagesUntilResume() throws Exception {
        FakeMessageQueue queue = new FakeMessageQueue();
        ArrayBlockingQueue<Object> received = new ArrayBlockingQueue<>(4);
        queue.start();
        SubscriptionBase subscription = queue.subscribe("topic-a");
        subscription.setMessageHandler(message -> {
            received.offer(message);
            return CompletableFuture.completedFuture(null);
        });
        subscription.activate();
        subscription.pause();

        DmqResponseMessage response = new DmqResponseMessage();
        response.setMessageId("held-1");
        queue.produceMessage("topic-a", response);

        assertThat(received.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(subscription.isPaused()).isTrue();
        assertThat(subscription.queuedDepth()).isGreaterThanOrEqualTo(1);

        subscription.resume();
        Object delivered = received.poll(2, TimeUnit.SECONDS);
        assertThat(delivered).isInstanceOf(DmqResponseMessage.class);
        assertThat(((DmqResponseMessage) delivered).getMessageId()).isEqualTo("held-1");
        queue.stop();
    }
}

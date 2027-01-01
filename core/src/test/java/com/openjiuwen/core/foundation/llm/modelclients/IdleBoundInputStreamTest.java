/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpResponse.BodySubscriber;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Flow;

import org.junit.jupiter.api.Test;

class IdleBoundInputStreamTest {
    @Test
    void completedBodyKeepsReturningEofAcrossReadMethods() throws IOException {
        BodySubscriber<InputStream> subscriber = subscribe();
        subscriber.onComplete();

        try (InputStream stream = subscriber.getBody().toCompletableFuture().join()) {
            assertThat(stream.read()).isEqualTo(-1);
            assertThat(stream.read(new byte[1])).isEqualTo(-1);
            assertThat(stream.read(new byte[0])).isZero();
        }
    }

    @Test
    void readerReturnsNullAfterFinalLineWithoutNewline() throws IOException {
        BodySubscriber<InputStream> subscriber = subscribe();
        subscriber.onNext(List.of(ByteBuffer.wrap("data: last".getBytes(StandardCharsets.UTF_8))));
        subscriber.onComplete();

        InputStream stream = subscriber.getBody().toCompletableFuture().join();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            assertThat(reader.readLine()).isEqualTo("data: last");
            assertThat(reader.readLine()).isNull();
        }
    }

    @Test
    void incompleteBodyStillTimesOutWhenIdle() throws IOException {
        BodySubscriber<InputStream> subscriber = subscribe();
        try (InputStream stream = subscriber.getBody().toCompletableFuture().join()) {
            assertThatThrownBy(() -> stream.read()).isInstanceOf(IdleTimeoutIOException.class);
        }
    }

    private static BodySubscriber<InputStream> subscribe() {
        BodySubscriber<InputStream> subscriber = IdleBoundInputStream.bodyHandler(0.1).apply(null);
        subscriber.onSubscribe(mock(Flow.Subscription.class));
        return subscriber;
    }
}

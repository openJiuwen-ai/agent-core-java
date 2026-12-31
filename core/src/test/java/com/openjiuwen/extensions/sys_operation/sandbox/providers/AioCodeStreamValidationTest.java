/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.result.ExecuteCodeStreamResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class AioCodeStreamValidationTest {
    @Test
    void blankCodeReturnsAnErrorChunk() throws Exception {
        assertValidationError(" ", "python", "code can not be empty");
    }

    @Test
    void unsupportedLanguageReturnsAnErrorChunk() throws Exception {
        assertValidationError("example", "unknown", "unknown is not supported");
    }

    private static void assertValidationError(String code, String language, String message) throws Exception {
        AioCodeProvider provider = new AioCodeProvider(null, null);
        Flow.Publisher<ExecuteCodeStreamResult> stream =
                provider.executeCodeStream(code, language, 5, Map.of(), null, Map.of());

        // Subscribe again after completion to exercise late registration without sleeps.
        for (int i = 0; i < 2; i++) {
            ResultSubscriber subscriber = new ResultSubscriber();
            stream.subscribe(subscriber);
            List<ExecuteCodeStreamResult> results = subscriber.completed.get(5, TimeUnit.SECONDS);
            assertThat(results).hasSize(1);
            ExecuteCodeStreamResult error = results.get(0);
            assertThat(error.getCode()).isEqualTo(StatusCode.SYS_OPERATION_CODE_EXECUTION_ERROR.getCode());
            assertThat(error.getMessage()).contains(message);
            assertThat(error.getData().getChunkIndex()).isZero();
            assertThat(error.getData().getExitCode()).isEqualTo(-1);
        }
    }

    private static final class ResultSubscriber implements Flow.Subscriber<ExecuteCodeStreamResult> {
        private final List<ExecuteCodeStreamResult> items = new ArrayList<>();
        private final CompletableFuture<List<ExecuteCodeStreamResult>> completed = new CompletableFuture<>();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(1);
        }

        @Override
        public void onNext(ExecuteCodeStreamResult item) {
            items.add(item);
        }

        @Override
        public void onError(Throwable error) {
            completed.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            completed.complete(items);
        }
    }
}

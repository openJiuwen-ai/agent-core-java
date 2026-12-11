/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncJob;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncOutcome;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AsyncProcessRegistryTest {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir
    Path tempDir;

    @Test
    void waitModeReturnsSuccessAndOutput() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncJob job = registry.start(javaVersionCommand(), tempDir, Duration.ofSeconds(30));

            AsyncOutcome outcome = job.await(WAIT);

            assertThat(outcome.status()).isEqualTo(AsyncStatus.SUCCEEDED);
            assertThat(outcome.exitCode()).isZero();
            assertThat(outcome.output().toLowerCase(java.util.Locale.ROOT)).contains("version");
        }
    }

    @Test
    void completionListenerReceivesOutcome() throws InterruptedException {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<AsyncOutcome> captured = new AtomicReference<>();
            registry.setCompletionListener(outcome -> {
                captured.set(outcome);
                latch.countDown();
            });

            AsyncJob job = registry.start(javaVersionCommand(), tempDir, Duration.ofSeconds(30));

            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(captured.get()).isNotNull();
            assertThat(captured.get().handleId()).isEqualTo(job.handleId());
            assertThat(captured.get().status()).isEqualTo(AsyncStatus.SUCCEEDED);
            assertThat(registry.completedOutcome(job.handleId())).isPresent();
        }
    }

    @Test
    void cancelStopsRunningCommand() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncJob job = registry.start(sleepCommand(), tempDir, Duration.ofSeconds(60));

            assertThat(registry.cancel(job.handleId())).isTrue();

            AsyncOutcome outcome = job.await(WAIT);
            assertThat(outcome.status()).isEqualTo(AsyncStatus.CANCELLED);
        }
    }

    @Test
    void timeoutProducesTimedOutOutcome() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncJob job = registry.start(sleepCommand(), tempDir, Duration.ofMillis(300));

            AsyncOutcome outcome = job.await(WAIT);

            assertThat(outcome.status()).isEqualTo(AsyncStatus.TIMED_OUT);
        }
    }

    @Test
    void emptyCommandIsRejected() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            assertThatThrownBy(() -> registry.start(List.of(), tempDir, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void closedRegistryRejectsStart() {
        AsyncProcessRegistry registry = new AsyncProcessRegistry();
        registry.close();

        assertThatThrownBy(() -> registry.start(javaVersionCommand(), tempDir, null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrencyLimitIsEnforced() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry(1, Duration.ofSeconds(60))) {
            AsyncJob first = registry.start(sleepCommand(), tempDir, Duration.ofSeconds(60));

            assertThatThrownBy(() -> registry.start(sleepCommand(), tempDir, Duration.ofSeconds(60)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("too many background tasks");

            registry.cancel(first.handleId());
        }
    }

    @Test
    void activeCountDropsAfterCompletion() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncJob job = registry.start(javaVersionCommand(), tempDir, Duration.ofSeconds(30));
            job.await(WAIT);

            assertThat(registry.activeCount()).isZero();
        }
    }

    private static List<String> javaVersionCommand() {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return List.of(java, "-version");
    }

    private static List<String> sleepCommand() {
        if (AsyncProcessRegistry.isWindows()) {
            return List.of("cmd", "/c", "ping -n 60 127.0.0.1 >nul");
        }
        return List.of("sh", "-c", "sleep 60");
    }
}

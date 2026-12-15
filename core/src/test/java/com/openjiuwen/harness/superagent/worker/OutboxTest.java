/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.WorkerState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Duration INTERVAL = Duration.ofSeconds(5);

    private final List<WorkerEventSink.WorkerProgress> emitted = new ArrayList<>();
    private final MutableClock clock = new MutableClock(NOW, ZoneOffset.UTC);
    private Outbox outbox;

    @BeforeEach
    void setUp() {
        outbox = new Outbox(emitted::add, INTERVAL, clock);
    }

    @Test
    void firstProgressEmitsImmediately() {
        outbox.progress("w1", WorkerState.RUNNING, "reading sources", List.of("src/A.java"));

        assertThat(emitted).singleElement().satisfies(progress -> {
            assertThat(progress.workerId()).isEqualTo("w1");
            assertThat(progress.state()).isEqualTo(WorkerState.RUNNING);
            assertThat(progress.summary()).isEqualTo("reading sources");
            assertThat(progress.artifacts()).containsExactly("src/A.java");
            assertThat(progress.at()).isEqualTo(NOW);
        });
    }

    @Test
    void progressWithinThrottleWindowIsCoalesced() {
        outbox.progress("w1", WorkerState.RUNNING, "first", List.of());
        clock.advance(Duration.ofSeconds(1));
        outbox.progress("w1", WorkerState.RUNNING, "second", List.of());

        assertThat(emitted).hasSize(1);

        clock.advance(Duration.ofSeconds(4));
        outbox.progress("w1", WorkerState.WAITING_INPUT, "third", List.of());

        assertThat(emitted).hasSize(2);
        assertThat(emitted.get(1).summary()).isEqualTo("third");
        assertThat(emitted.get(1).state()).isEqualTo(WorkerState.WAITING_INPUT);
    }

    @Test
    void flushEmitsLatestPendingProgressWithOriginalTimestamp() {
        outbox.progress("w1", WorkerState.RUNNING, "first", List.of());
        clock.advance(Duration.ofSeconds(1));
        outbox.progress("w1", WorkerState.RUNNING, "second", List.of());
        assertThat(emitted).hasSize(1);

        outbox.flush("w1");

        assertThat(emitted).hasSize(2);
        assertThat(emitted.get(1).summary()).isEqualTo("second");
        assertThat(emitted.get(1).at()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void flushUnknownWorkerIsNoOp() {
        outbox.flush("missing");

        assertThat(emitted).isEmpty();
    }

    @Test
    void resultDiscardsPendingProgress() {
        outbox.progress("w1", WorkerState.RUNNING, "first", List.of());
        clock.advance(Duration.ofSeconds(1));
        outbox.progress("w1", WorkerState.RUNNING, "pending", List.of());

        outbox.result(new WorkerEventSink.WorkerResult("w1", WorkerState.COMPLETED, "done",
                List.of(), NOW, "task-1"));
        outbox.flush("w1");

        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).summary()).isEqualTo("first");
    }

    @Test
    void discardDropsPendingProgress() {
        outbox.progress("w1", WorkerState.RUNNING, "first", List.of());
        clock.advance(Duration.ofSeconds(1));
        outbox.progress("w1", WorkerState.RUNNING, "pending", List.of());

        outbox.discard("w1");
        outbox.flush("w1");

        assertThat(emitted).hasSize(1);
    }

    @Test
    void throttleWindowsAreTrackedPerWorker() {
        outbox.progress("w1", WorkerState.RUNNING, "w1-first", List.of());
        outbox.progress("w2", WorkerState.RUNNING, "w2-first", List.of());
        assertThat(emitted).hasSize(2);

        clock.advance(Duration.ofSeconds(1));
        outbox.progress("w1", WorkerState.RUNNING, "w1-second", List.of());

        assertThat(emitted).hasSize(2);

        outbox.flush("w2");
        assertThat(emitted).hasSize(3);
        assertThat(emitted.get(2).workerId()).isEqualTo("w2");
    }

    @Test
    void defaultConstructorEmitsFirstProgress() {
        List<WorkerEventSink.WorkerProgress> events = new ArrayList<>();
        Outbox defaults = new Outbox(events::add);

        defaults.progress("w1", WorkerState.QUEUED, "queued", List.of());

        assertThat(events).hasSize(1);
    }

    private static final class MutableClock extends Clock {

        private final ZoneId zone;
        private Instant instant;

        private MutableClock(Instant start, ZoneId zone) {
            this.instant = start;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(instant, newZone);
        }

        @Override
        public Instant instant() {
            return instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }
    }
}

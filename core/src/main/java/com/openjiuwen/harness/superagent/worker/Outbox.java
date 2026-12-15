/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.WorkerState;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Aggregates worker progress before it reaches the master.
 *
 * <p>Progress is coalesced per worker so a chatty worker does not flood the
 * master; terminal results are always emitted immediately.</p>
 *
 * @since 0.1.17
 */
public final class Outbox {
    private final Consumer<WorkerEventSink.WorkerProgress> progressSink;
    private final Duration minInterval;
    private final Clock clock;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public Outbox(Consumer<WorkerEventSink.WorkerProgress> progressSink) {
        this(progressSink, Duration.ofSeconds(5), Clock.systemUTC());
    }

    public Outbox(Consumer<WorkerEventSink.WorkerProgress> progressSink, Duration minInterval, Clock clock) {
        this.progressSink = Objects.requireNonNull(progressSink, "progressSink must not be null");
        this.minInterval = minInterval == null ? Duration.ofSeconds(5) : minInterval;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Record progress; emits when the throttle window has elapsed.
     *
     * @param workerId worker identifier
     * @param state current state
     * @param summary short summary
     * @param artifacts touched artifacts
     */
    public void progress(String workerId, WorkerState state, String summary, List<String> artifacts) {
        Instant now = clock.instant();
        Pending current = pending.computeIfAbsent(workerId, ignored -> new Pending());
        synchronized (current) {
            current.latest = new WorkerEventSink.WorkerProgress(workerId, state, summary, artifacts, now);
            if (current.lastEmittedAt == null
                    || Duration.between(current.lastEmittedAt, now).compareTo(minInterval) >= 0) {
                current.lastEmittedAt = now;
                progressSink.accept(current.latest);
            }
        }
    }

    /**
     * Emit a terminal result immediately and drop any pending progress.
     *
     * @param result terminal result
     */
    public void result(WorkerEventSink.WorkerResult result) {
        pending.remove(result.workerId());
        // Result delivery is the supervisor's responsibility; the outbox only
        // guarantees that pending progress is discarded.
    }

    /**
     * Force-emit the pending progress of one worker, if any.
     *
     * @param workerId worker identifier
     */
    public void flush(String workerId) {
        Pending current = pending.get(workerId);
        if (current == null) {
            return;
        }
        synchronized (current) {
            if (current.latest != null) {
                current.lastEmittedAt = clock.instant();
                progressSink.accept(current.latest);
            }
        }
    }

    /**
     * Drop pending progress without emitting it.
     *
     * @param workerId worker identifier
     */
    public void discard(String workerId) {
        pending.remove(workerId);
    }

    private static final class Pending {
        private WorkerEventSink.WorkerProgress latest;
        private Instant lastEmittedAt;
    }
}

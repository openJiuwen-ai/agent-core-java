/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Priority queue feeding the master.
 *
 * <p>Lane order is fixed: direct user input first, then worker completion, then
 * conflicts, then environment events, then progress chatter. A drain returns at
 * most {@code maxBatch} triggers so a burst becomes one master turn.</p>
 *
 * @since 0.1.17
 */
public final class TriggerQueue {
    private final PriorityBlockingQueue<Entry> queue = new PriorityBlockingQueue<>(64,
            Comparator.comparingInt(Entry::priority).thenComparingLong(Entry::sequence));
    private final AtomicLong sequence = new AtomicLong();
    private final int maxBatch;

    public TriggerQueue() {
        this(20);
    }

    public TriggerQueue(int maxBatch) {
        if (maxBatch <= 0) {
            throw new IllegalArgumentException("maxBatch must be positive");
        }
        this.maxBatch = maxBatch;
    }

    /**
     * Add one trigger to a lane.
     *
     * @param lane lane determining priority
     * @param trigger trigger to queue
     */
    public void offer(Lane lane, Trigger trigger) {
        queue.offer(new Entry(lane.ordinal(), sequence.incrementAndGet(), trigger));
    }

    /**
     * Drain the next batch.
     *
     * @return up to {@code maxBatch} triggers in priority order; empty when idle
     */
    public List<Trigger> drain() {
        List<Trigger> batch = new ArrayList<>();
        Entry entry;
        while (batch.size() < maxBatch && (entry = queue.poll()) != null) {
            batch.add(entry.trigger());
        }
        return batch;
    }

    /**
     * Current number of queued triggers.
     *
     * @return number of triggers waiting in the queue
     */
    public int size() {
        return queue.size();
    }

    /**
     * Whether the queue holds no trigger.
     *
     * @return {@code true} when no trigger is queued
     */
    public boolean isEmpty() {
        return queue.isEmpty();
    }

    /** Priority lanes, declared in service order. */
    public enum Lane {
        USER_DIRECT,
        WORKER_REPORT,
        DECISION_CONFLICT,
        ENV_EVENT,
        PROGRESS
    }

    private record Entry(int priority, long sequence, Trigger trigger) {
    }
}

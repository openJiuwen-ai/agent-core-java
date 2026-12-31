/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.status;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Sender half of a watch-style status channel owned by one subagent instance.
 *
 * <p>Mirrors {@code StatusChannel} in {@code openjiuwen/harness/subagent_runtime/status.py}, with
 * Python's {@code asyncio.Condition} replaced by a {@link ReentrantLock} and {@link Condition}.</p>
 *
 * <p>Contract: {@link #set} advances the version and wakes waiters; {@link #close} only wakes
 * waiters and never advances the version, so a waiter that observes {@code closed} without a
 * version change knows the sender is gone. {@link #awaitChange} releases the lock while waiting so
 * a subscriber never blocks the worker thread that publishes status.</p>
 *
 * @since 0.1.19
 */
public final class StatusChannel {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();

    private volatile SubagentStatus status;
    private volatile int version;
    private volatile boolean closed;

    /**
     * Creates a channel starting in {@code PENDING_INIT} at version {@code 0}.
     */
    public StatusChannel() {
        this(SubagentStatus.pendingInit());
    }

    /**
     * Creates a channel starting at the given status.
     *
     * @param initial starting status, {@code PENDING_INIT} when {@code null}
     */
    public StatusChannel(SubagentStatus initial) {
        this.status = initial == null ? SubagentStatus.pendingInit() : initial;
    }

    /**
     * Returns the current status without blocking.
     *
     * @return current status, never {@code null}
     */
    public SubagentStatus current() {
        return status;
    }

    /**
     * Returns the number of published status changes.
     *
     * @return current version, {@code 0} before the first {@link #set}
     */
    public int version() {
        return version;
    }

    /**
     * Reports whether the sender has closed this channel.
     *
     * @return {@code true} after {@link #close()}
     */
    public boolean isClosed() {
        return closed;
    }

    /**
     * Creates a subscriber positioned at the current version.
     *
     * @return new receiver
     */
    public StatusReceiver newReceiver() {
        return new StatusReceiver(this);
    }

    /**
     * Publishes a new status and wakes all waiters.
     *
     * <p>Publishing after {@link #close()} is accepted and still advances the version, so a late
     * terminal status is never lost.</p>
     *
     * @param next new status, ignored when {@code null}
     */
    public void set(SubagentStatus next) {
        if (next == null) {
            return;
        }
        lock.lock();
        try {
            status = next;
            version = version + 1;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks the sender as finished: wakes waiters without advancing the version.
     *
     * <p>Idempotent.</p>
     */
    public void close() {
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until the version moves past {@code seen} or the channel closes.
     *
     * @param seen version the caller already observed
     * @param timeoutMillis maximum wait, {@code <= 0} meaning "do not wait"
     * @return {@code true} when the version advanced, {@code false} on timeout or close
     */
    public boolean awaitChange(int seen, long timeoutMillis) {
        if (version != seen) {
            return true;
        }
        if (timeoutMillis <= 0) {
            return false;
        }
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        lock.lock();
        try {
            while (version == seen && !closed) {
                try {
                    remainingNanos = changed.awaitNanos(remainingNanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return version != seen;
                }
                if (remainingNanos <= 0) {
                    break;
                }
            }
            return version != seen;
        } finally {
            lock.unlock();
        }
    }
}

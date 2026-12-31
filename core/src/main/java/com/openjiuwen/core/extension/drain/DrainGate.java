/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.drain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Tracks the number of in-flight invocations for a single plugin and supports waiting until it
 * reaches zero.
 *
 * <p>A naive latch is wrong here: once counted down it can never be reused, so a second drain of the
 * same plugin would return immediately even while new calls are running. This implementation pairs a
 * counter with a {@link Condition}, which makes the gate reusable and lets concurrent waiters all wake
 * when the count hits zero.</p>
 */
final class DrainGate {
    private static final Logger LOG = LoggerFactory.getLogger(DrainGate.class);

    private final String pluginId;
    private final AtomicInteger inflight = new AtomicInteger(0);
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition idle = lock.newCondition();

    /** Set once the plugin is being withdrawn, so new calls can be refused rather than raced. */
    private volatile boolean isClosed = false;

    DrainGate(String pluginId) {
        this.pluginId = pluginId;
    }

    String pluginId() {
        return pluginId;
    }

    /**
     * Registers the start of one invocation.
     *
     * @return {@code true} when the call was admitted, {@code false} when the gate is closed
     */
    boolean enter() {
        lock.lock();
        try {
            if (isClosed) {
                return false;
            }
            inflight.incrementAndGet();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Registers the end of one invocation, waking any drain waiter when the count reaches zero.
     */
    void exit() {
        lock.lock();
        try {
            int remaining = inflight.decrementAndGet();
            if (remaining < 0) {
                LOG.warn("unmatched endCall for plugin {}: in-flight count would go negative; clamped to 0",
                        pluginId);
                inflight.set(0);
                idle.signalAll();
                return;
            }
            if (remaining == 0) {
                idle.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Blocks until the in-flight count reaches zero or the deadline elapses.
     *
     * @param timeout maximum time to wait
     * @return the remaining in-flight count, {@code 0} meaning fully drained
     * @throws InterruptedException when the waiting thread is interrupted
     */
    int awaitIdle(Duration timeout) throws InterruptedException {
        long remainingNanos = timeout.toNanos();
        lock.lock();
        try {
            while (inflight.get() > 0) {
                if (remainingNanos <= 0L) {
                    return inflight.get();
                }
                remainingNanos = idle.awaitNanos(remainingNanos);
            }
            return 0;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Refuses further calls. Existing callers are unaffected and are still waited for.
     */
    void close() {
        lock.lock();
        try {
            isClosed = true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Re-admits calls after a close, keeping the in-flight count intact.
     *
     * <p>Used when a stale plugin is hot-updated back into service: the replacement generation must
     * be dispatchable, while calls that were already running are still counted so the retired
     * generation is not torn down underneath them.</p>
     */
    void reopen() {
        lock.lock();
        try {
            isClosed = false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether new calls are being refused.
     *
     * @return the closed flag
     */
    boolean isClosed() {
        return isClosed;
    }

    /**
     * Current in-flight count.
     *
     * @return the number of calls currently executing
     */
    int inflightCount() {
        return inflight.get();
    }
}

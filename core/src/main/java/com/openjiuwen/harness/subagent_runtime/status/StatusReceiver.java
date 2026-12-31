/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.status;

/**
 * Subscriber half of a {@link StatusChannel}; each receiver tracks its own seen version.
 *
 * <p>Mirrors {@code StatusReceiver} in {@code openjiuwen/harness/subagent_runtime/status.py}. A
 * receiver is not a one-shot future: after a terminal status the instance may accept new input
 * that moves the status back to {@code PENDING_INIT}, and a later {@link #waitForFinal} blocks again
 * because it re-reads {@link #current()} on every iteration.</p>
 *
 * @since 0.1.19
 */
public final class StatusReceiver {

    private final StatusChannel channel;
    private volatile int seen;

    /**
     * Creates a receiver positioned at the channel's current version.
     *
     * @param channel observed channel
     */
    public StatusReceiver(StatusChannel channel) {
        this.channel = channel;
        this.seen = channel.version();
    }

    /**
     * Returns the current status of the observed channel.
     *
     * @return current status, never {@code null}
     */
    public SubagentStatus current() {
        return channel.current();
    }

    /**
     * Waits for the next status change.
     *
     * @param timeoutMillis maximum wait, {@code <= 0} meaning "do not wait"
     * @return {@code true} when the version advanced, {@code false} on timeout or channel close
     */
    public boolean awaitChange(long timeoutMillis) {
        boolean advanced = channel.awaitChange(seen, timeoutMillis);
        seen = channel.version();
        return advanced;
    }

    /**
     * Blocks until the observed status becomes final or the wait times out.
     *
     * @param timeoutMillis maximum total wait, {@code <= 0} meaning "return the current status"
     * @return the final status, or the current status when the wait timed out or the channel closed
     */
    public SubagentStatus waitForFinal(long timeoutMillis) {
        SubagentStatus status = current();
        if (status.isFinal() || timeoutMillis <= 0) {
            return status;
        }
        long deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (!status.isFinal()) {
            long remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMillis <= 0) {
                return current();
            }
            if (!awaitChange(remainingMillis)) {
                return current();
            }
            status = current();
        }
        return status;
    }
}

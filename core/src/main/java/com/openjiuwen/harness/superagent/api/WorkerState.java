/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

/**
 * Lifecycle state of a worker.
 *
 * <p>A worker has exactly one terminal state: {@link #COMPLETED}, {@link #FAILED},
 * {@link #CANCELLED}, or {@link #STALLED}.</p>
 *
 * @since 0.1.17
 */
public enum WorkerState {
    CREATED,
    QUEUED,
    RUNNING,
    WAITING_INPUT,
    BLOCKED_APPROVAL,
    SUSPENDED,
    COMPLETED,
    FAILED,
    CANCELLED,
    STALLED;

    /**
     * True when the worker will not run again without an explicit new dispatch.
     *
     * @return {@code true} when the state is completed, failed, cancelled, or stalled
     */
    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED || this == STALLED;
    }
}

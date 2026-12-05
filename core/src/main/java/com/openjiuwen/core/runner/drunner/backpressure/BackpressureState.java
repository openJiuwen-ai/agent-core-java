/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

/**
 * Observable consumption state for a distributed runner.
 *
 * @since 0.1.18
 */
public enum BackpressureState {
    /** Pull at the configured normal prefetch. */
    NORMAL,
    /** Reduce prefetch because load is approaching a threshold. */
    THROTTLED,
    /** Pause pulling so the broker retains unconsumed messages. */
    PAUSED,
    /** Reject newly admitted tasks with an explicit error. */
    REJECTING
}

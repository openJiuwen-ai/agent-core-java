/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

/**
 * Supplies host-level load signals for {@link BackpressureController}.
 *
 * @since 0.1.18
 */
public interface LoadSampler {

    /**
     * Heap usage as used / max.
     *
     * @return ratio in {@code [0, 1]}, or {@link Double#NaN} when unknown
     */
    double memoryUsageRatio();

    /**
     * Process or system CPU load ratio.
     *
     * @return ratio in {@code [0, 1]}, or {@link Double#NaN} when unknown
     */
    double cpuLoadRatio();
}

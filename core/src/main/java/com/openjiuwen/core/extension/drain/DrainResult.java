/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.drain;

import java.time.Duration;

/**
 * Outcome of draining one plugin.
 *
 * @param pluginId      the drained plugin
 * @param isDrained     whether every in-flight call finished before the deadline
 * @param inflightCount calls still running when the wait ended
 * @param waited        wall-clock time spent waiting
 */
public record DrainResult(String pluginId, boolean isDrained, int inflightCount, Duration waited) {

    public DrainResult {
        waited = waited == null ? Duration.ZERO : waited;
    }

    /**
     * Result for a plugin that had no in-flight work at all.
     *
     * @param pluginId the plugin
     * @return a successful, zero-wait result
     */
    public static DrainResult alreadyDrained(String pluginId) {
        return new DrainResult(pluginId, true, 0, Duration.ZERO);
    }

    /**
     * Result for a drain that completed within the deadline.
     *
     * @param pluginId      the plugin
     * @param inflightCount calls observed at completion, normally zero
     * @param waited        time spent waiting
     * @return a successful result
     */
    public static DrainResult success(String pluginId, int inflightCount, Duration waited) {
        return new DrainResult(pluginId, true, inflightCount, waited);
    }

    /**
     * Result for a drain that exceeded its deadline.
     *
     * @param pluginId      the plugin
     * @param inflightCount calls still running
     * @param waited        the deadline that elapsed
     * @return a timed-out result
     */
    public static DrainResult timeout(String pluginId, int inflightCount, Duration waited) {
        return new DrainResult(pluginId, false, inflightCount, waited);
    }
}

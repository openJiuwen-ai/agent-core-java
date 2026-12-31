/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Point-in-time backpressure snapshot exposed by the runner status API.
 *
 * @param state current consumption state
 * @param runningAgents agents currently executing on this runner
 * @param queueDepth local unconsumed depth of the attached subscription
 * @param memoryUsage heap used / max, in {@code [0, 1]}
 * @param cpuLoad process or system CPU ratio; {@code NaN} when unavailable
 * @param prefetch target prefetch applied to the subscription
 * @param isPaused whether consumption is paused
 * @param reason machine-readable cause, empty when healthy
 * @param sampledAtMillis epoch millis of this sample
 * @since 0.1.18
 */
public record BackpressureStatus(
        BackpressureState state,
        int runningAgents,
        int queueDepth,
        double memoryUsage,
        double cpuLoad,
        int prefetch,
        boolean isPaused,
        String reason,
        long sampledAtMillis
) {
    /**
     * Builds the snapshot returned before any sample exists.
     *
     * @return a normal snapshot whose reason is {@code unavailable}
     */
    public static BackpressureStatus unavailable() {
        return new BackpressureStatus(
                BackpressureState.NORMAL,
                0,
                0,
                Double.NaN,
                Double.NaN,
                0,
                false,
                "unavailable",
                System.currentTimeMillis());
    }

    /**
     * Copies this snapshot into the status map published by the runner.
     *
     * @return ordered status fields; never {@code null}
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("state", state == null ? BackpressureState.NORMAL.name() : state.name());
        map.put("running_agents", runningAgents);
        map.put("queue_depth", queueDepth);
        map.put("memory_usage", memoryUsage);
        map.put("cpu_load", cpuLoad);
        map.put("prefetch", prefetch);
        map.put("paused", isPaused);
        map.put("reason", reason == null ? "" : reason);
        map.put("sampled_at_millis", sampledAtMillis);
        return map;
    }
}

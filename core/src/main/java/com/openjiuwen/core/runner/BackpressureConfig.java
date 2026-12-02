/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Thresholds for distributed-runner consumption backpressure.
 *
 * <p>When load stays above these limits the runner pauses prefetch, then
 * rejects new tasks with an explicit error instead of dropping them.</p>
 *
 * @since 0.1.18
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BackpressureConfig {
    @Builder.Default
    @JsonProperty("enabled")
    private boolean isEnabled = true;

    @Builder.Default
    @JsonProperty("max_parallel_agents")
    private int maxParallelAgents = 128;

    @Builder.Default
    @JsonProperty("memory_usage_threshold")
    private double memoryUsageThreshold = 0.85d;

    @Builder.Default
    @JsonProperty("cpu_load_threshold")
    private double cpuLoadThreshold = 0.90d;

    @Builder.Default
    @JsonProperty("max_queue_depth")
    private int maxQueueDepth = 4096;

    @Builder.Default
    @JsonProperty("normal_prefetch")
    private int normalPrefetch = 32;

    @Builder.Default
    @JsonProperty("throttled_prefetch")
    private int throttledPrefetch = 2;

    @Builder.Default
    @JsonProperty("sustained_overload_millis")
    private long sustainedOverloadMillis = 3000L;

    /**
     * Copies these thresholds.
     *
     * @return a configuration with the same values
     */
    public BackpressureConfig copy() {
        return BackpressureConfig.builder()
                .isEnabled(isEnabled)
                .maxParallelAgents(maxParallelAgents)
                .memoryUsageThreshold(memoryUsageThreshold)
                .cpuLoadThreshold(cpuLoadThreshold)
                .maxQueueDepth(maxQueueDepth)
                .normalPrefetch(normalPrefetch)
                .throttledPrefetch(throttledPrefetch)
                .sustainedOverloadMillis(sustainedOverloadMillis)
                .build();
    }
}

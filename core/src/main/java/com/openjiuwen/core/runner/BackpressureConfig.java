/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Thresholds for distributed-runner consumption backpressure.
 *
 * <p>When load stays above these limits the runner pauses prefetch, then
 * rejects new tasks with an explicit error instead of dropping them.</p>
 *
 * @since 0.1.18
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BackpressureConfig {
    @JsonProperty("enabled")
    private boolean isEnabled = true;

    @JsonProperty("max_parallel_agents")
    private int maxParallelAgents = 128;

    @JsonProperty("memory_usage_threshold")
    private double memoryUsageThreshold = 0.85d;

    @JsonProperty("cpu_load_threshold")
    private double cpuLoadThreshold = 0.90d;

    @JsonProperty("max_queue_depth")
    private int maxQueueDepth = 4096;

    @JsonProperty("normal_prefetch")
    private int normalPrefetch = 32;

    @JsonProperty("throttled_prefetch")
    private int throttledPrefetch = 2;

    @JsonProperty("sustained_overload_millis")
    private long sustainedOverloadMillis = 3000L;

    /**
     * Creates a configuration with the default thresholds.
     */
    public BackpressureConfig() {
    }

    /**
     * Creates a configuration with the given thresholds.
     *
     * @param isEnabled whether backpressure is enabled
     * @param maxParallelAgents maximum number of agents running in parallel
     * @param memoryUsageThreshold memory usage ratio above which consumption is throttled
     * @param cpuLoadThreshold CPU load ratio above which consumption is throttled
     * @param maxQueueDepth maximum number of queued tasks
     * @param normalPrefetch prefetch count in the normal state
     * @param throttledPrefetch prefetch count in the throttled state
     * @param sustainedOverloadMillis how long overload must last before new tasks are rejected
     */
    public BackpressureConfig(boolean isEnabled, int maxParallelAgents, double memoryUsageThreshold,
            double cpuLoadThreshold, int maxQueueDepth, int normalPrefetch, int throttledPrefetch,
            long sustainedOverloadMillis) {
        this.isEnabled = isEnabled;
        this.maxParallelAgents = maxParallelAgents;
        this.memoryUsageThreshold = memoryUsageThreshold;
        this.cpuLoadThreshold = cpuLoadThreshold;
        this.maxQueueDepth = maxQueueDepth;
        this.normalPrefetch = normalPrefetch;
        this.throttledPrefetch = throttledPrefetch;
        this.sustainedOverloadMillis = sustainedOverloadMillis;
    }

    /**
     * Creates a builder initialized with the default thresholds.
     *
     * @return a new builder
     */
    public static BackpressureConfigBuilder builder() {
        return new BackpressureConfigBuilder();
    }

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

    public boolean isEnabled() {
        return isEnabled;
    }

    @JsonProperty("enabled")
    public void setEnabled(boolean isEnabled) {
        this.isEnabled = isEnabled;
    }

    public int getMaxParallelAgents() {
        return maxParallelAgents;
    }

    @JsonProperty("max_parallel_agents")
    public void setMaxParallelAgents(int maxParallelAgents) {
        this.maxParallelAgents = maxParallelAgents;
    }

    public double getMemoryUsageThreshold() {
        return memoryUsageThreshold;
    }

    @JsonProperty("memory_usage_threshold")
    public void setMemoryUsageThreshold(double memoryUsageThreshold) {
        this.memoryUsageThreshold = memoryUsageThreshold;
    }

    public double getCpuLoadThreshold() {
        return cpuLoadThreshold;
    }

    @JsonProperty("cpu_load_threshold")
    public void setCpuLoadThreshold(double cpuLoadThreshold) {
        this.cpuLoadThreshold = cpuLoadThreshold;
    }

    public int getMaxQueueDepth() {
        return maxQueueDepth;
    }

    @JsonProperty("max_queue_depth")
    public void setMaxQueueDepth(int maxQueueDepth) {
        this.maxQueueDepth = maxQueueDepth;
    }

    public int getNormalPrefetch() {
        return normalPrefetch;
    }

    @JsonProperty("normal_prefetch")
    public void setNormalPrefetch(int normalPrefetch) {
        this.normalPrefetch = normalPrefetch;
    }

    public int getThrottledPrefetch() {
        return throttledPrefetch;
    }

    @JsonProperty("throttled_prefetch")
    public void setThrottledPrefetch(int throttledPrefetch) {
        this.throttledPrefetch = throttledPrefetch;
    }

    public long getSustainedOverloadMillis() {
        return sustainedOverloadMillis;
    }

    @JsonProperty("sustained_overload_millis")
    public void setSustainedOverloadMillis(long sustainedOverloadMillis) {
        this.sustainedOverloadMillis = sustainedOverloadMillis;
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) {
            return true;
        }
        if (!(o instanceof BackpressureConfig other)) {
            return false;
        }
        if (!other.canEqual(this)) {
            return false;
        }
        return isEnabled == other.isEnabled
                && maxParallelAgents == other.maxParallelAgents
                && Double.compare(memoryUsageThreshold, other.memoryUsageThreshold) == 0
                && Double.compare(cpuLoadThreshold, other.cpuLoadThreshold) == 0
                && maxQueueDepth == other.maxQueueDepth
                && normalPrefetch == other.normalPrefetch
                && throttledPrefetch == other.throttledPrefetch
                && sustainedOverloadMillis == other.sustainedOverloadMillis;
    }

    /**
     * Checks whether the other object can take part in equality with this configuration.
     *
     * @param other the object to check
     * @return {@code true} if the other object is a {@code BackpressureConfig}
     */
    protected boolean canEqual(Object other) {
        return other instanceof BackpressureConfig;
    }

    @Override
    public int hashCode() {
        final int prime = 59;
        int result = 1;
        result = result * prime + (isEnabled ? 79 : 97);
        result = result * prime + maxParallelAgents;
        long memoryBits = Double.doubleToLongBits(memoryUsageThreshold);
        result = result * prime + (int) (memoryBits >>> 32 ^ memoryBits);
        long cpuBits = Double.doubleToLongBits(cpuLoadThreshold);
        result = result * prime + (int) (cpuBits >>> 32 ^ cpuBits);
        result = result * prime + maxQueueDepth;
        result = result * prime + normalPrefetch;
        result = result * prime + throttledPrefetch;
        result = result * prime + (int) (sustainedOverloadMillis >>> 32 ^ sustainedOverloadMillis);
        return result;
    }

    @Override
    public String toString() {
        return "BackpressureConfig(isEnabled=" + isEnabled
                + ", maxParallelAgents=" + maxParallelAgents
                + ", memoryUsageThreshold=" + memoryUsageThreshold
                + ", cpuLoadThreshold=" + cpuLoadThreshold
                + ", maxQueueDepth=" + maxQueueDepth
                + ", normalPrefetch=" + normalPrefetch
                + ", throttledPrefetch=" + throttledPrefetch
                + ", sustainedOverloadMillis=" + sustainedOverloadMillis
                + ")";
    }

    /**
     * Builder for {@link BackpressureConfig}. Thresholds that are not set keep their default values.
     *
     * @since 0.1.18
     */
    public static class BackpressureConfigBuilder {
        private boolean isEnabledSet;
        private boolean isEnabledValue;
        private boolean maxParallelAgentsSet;
        private int maxParallelAgentsValue;
        private boolean memoryUsageThresholdSet;
        private double memoryUsageThresholdValue;
        private boolean cpuLoadThresholdSet;
        private double cpuLoadThresholdValue;
        private boolean maxQueueDepthSet;
        private int maxQueueDepthValue;
        private boolean normalPrefetchSet;
        private int normalPrefetchValue;
        private boolean throttledPrefetchSet;
        private int throttledPrefetchValue;
        private boolean sustainedOverloadMillisSet;
        private long sustainedOverloadMillisValue;

        BackpressureConfigBuilder() {
        }

        /**
         * Sets whether backpressure is enabled.
         *
         * @param isEnabled whether backpressure is enabled
         * @return this builder
         */
        @JsonProperty("enabled")
        public BackpressureConfigBuilder isEnabled(boolean isEnabled) {
            this.isEnabledValue = isEnabled;
            this.isEnabledSet = true;
            return this;
        }

        /**
         * Sets the maximum number of agents running in parallel.
         *
         * @param maxParallelAgents maximum number of agents running in parallel
         * @return this builder
         */
        @JsonProperty("max_parallel_agents")
        public BackpressureConfigBuilder maxParallelAgents(int maxParallelAgents) {
            this.maxParallelAgentsValue = maxParallelAgents;
            this.maxParallelAgentsSet = true;
            return this;
        }

        /**
         * Sets the memory usage ratio above which consumption is throttled.
         *
         * @param memoryUsageThreshold memory usage ratio threshold
         * @return this builder
         */
        @JsonProperty("memory_usage_threshold")
        public BackpressureConfigBuilder memoryUsageThreshold(double memoryUsageThreshold) {
            this.memoryUsageThresholdValue = memoryUsageThreshold;
            this.memoryUsageThresholdSet = true;
            return this;
        }

        /**
         * Sets the CPU load ratio above which consumption is throttled.
         *
         * @param cpuLoadThreshold CPU load ratio threshold
         * @return this builder
         */
        @JsonProperty("cpu_load_threshold")
        public BackpressureConfigBuilder cpuLoadThreshold(double cpuLoadThreshold) {
            this.cpuLoadThresholdValue = cpuLoadThreshold;
            this.cpuLoadThresholdSet = true;
            return this;
        }

        /**
         * Sets the maximum number of queued tasks.
         *
         * @param maxQueueDepth maximum number of queued tasks
         * @return this builder
         */
        @JsonProperty("max_queue_depth")
        public BackpressureConfigBuilder maxQueueDepth(int maxQueueDepth) {
            this.maxQueueDepthValue = maxQueueDepth;
            this.maxQueueDepthSet = true;
            return this;
        }

        /**
         * Sets the prefetch count in the normal state.
         *
         * @param normalPrefetch prefetch count in the normal state
         * @return this builder
         */
        @JsonProperty("normal_prefetch")
        public BackpressureConfigBuilder normalPrefetch(int normalPrefetch) {
            this.normalPrefetchValue = normalPrefetch;
            this.normalPrefetchSet = true;
            return this;
        }

        /**
         * Sets the prefetch count in the throttled state.
         *
         * @param throttledPrefetch prefetch count in the throttled state
         * @return this builder
         */
        @JsonProperty("throttled_prefetch")
        public BackpressureConfigBuilder throttledPrefetch(int throttledPrefetch) {
            this.throttledPrefetchValue = throttledPrefetch;
            this.throttledPrefetchSet = true;
            return this;
        }

        /**
         * Sets how long overload must last before new tasks are rejected.
         *
         * @param sustainedOverloadMillis overload duration in milliseconds
         * @return this builder
         */
        @JsonProperty("sustained_overload_millis")
        public BackpressureConfigBuilder sustainedOverloadMillis(long sustainedOverloadMillis) {
            this.sustainedOverloadMillisValue = sustainedOverloadMillis;
            this.sustainedOverloadMillisSet = true;
            return this;
        }

        /**
         * Builds the configuration.
         *
         * @return a configuration with the values set on this builder
         */
        public BackpressureConfig build() {
            boolean isEnabledValue = this.isEnabledValue;
            if (!this.isEnabledSet) {
                isEnabledValue = true;
            }
            int maxParallelAgentsValue = this.maxParallelAgentsValue;
            if (!this.maxParallelAgentsSet) {
                maxParallelAgentsValue = 128;
            }
            double memoryUsageThresholdValue = this.memoryUsageThresholdValue;
            if (!this.memoryUsageThresholdSet) {
                memoryUsageThresholdValue = 0.85d;
            }
            double cpuLoadThresholdValue = this.cpuLoadThresholdValue;
            if (!this.cpuLoadThresholdSet) {
                cpuLoadThresholdValue = 0.90d;
            }
            int maxQueueDepthValue = this.maxQueueDepthValue;
            if (!this.maxQueueDepthSet) {
                maxQueueDepthValue = 4096;
            }
            int normalPrefetchValue = this.normalPrefetchValue;
            if (!this.normalPrefetchSet) {
                normalPrefetchValue = 32;
            }
            int throttledPrefetchValue = this.throttledPrefetchValue;
            if (!this.throttledPrefetchSet) {
                throttledPrefetchValue = 2;
            }
            long sustainedOverloadMillisValue = this.sustainedOverloadMillisValue;
            if (!this.sustainedOverloadMillisSet) {
                sustainedOverloadMillisValue = 3000L;
            }
            return new BackpressureConfig(isEnabledValue, maxParallelAgentsValue, memoryUsageThresholdValue,
                    cpuLoadThresholdValue,
                    maxQueueDepthValue, normalPrefetchValue, throttledPrefetchValue, sustainedOverloadMillisValue);
        }

        @Override
        public String toString() {
            return "BackpressureConfig.BackpressureConfigBuilder(isEnabled$value=" + isEnabledValue
                    + ", maxParallelAgents$value=" + maxParallelAgentsValue
                    + ", memoryUsageThreshold$value=" + memoryUsageThresholdValue
                    + ", cpuLoadThreshold$value=" + cpuLoadThresholdValue
                    + ", maxQueueDepth$value=" + maxQueueDepthValue
                    + ", normalPrefetch$value=" + normalPrefetchValue
                    + ", throttledPrefetch$value=" + throttledPrefetchValue
                    + ", sustainedOverloadMillis$value=" + sustainedOverloadMillisValue
                    + ")";
        }
    }
}

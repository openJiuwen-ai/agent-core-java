/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

/**
 * Tunable limits for the subagent runtime.
 *
 * <p>Mirrors Python's {@code SubagentRuntimeConfig} in
 * {@code openjiuwen/harness/subagent_runtime/config.py}. Every default below is copied from that
 * file so a Java run and a Python run apply the same quotas and timeouts.</p>
 *
 * @since 0.1.19
 */
public final class SubagentRuntimeConfig {

    /** Maximum number of live subagent instances tracked per parent session. */
    public static final int DEFAULT_MAX_SUBAGENTS = 10;

    /** Maximum number of subagent turns executing at the same time. */
    public static final int DEFAULT_MAX_CONCURRENT_RUNNING = 5;

    /** Default single-turn timeout (40 minutes); a real research turn routinely exceeds 10. */
    public static final long DEFAULT_TURN_TIMEOUT_MS = 2_400_000L;

    /** Default bound on messages kept for one activity stream. */
    public static final int DEFAULT_ACTIVITY_QUEUE_SIZE = 256;

    /** Default maximum length of one activity summary. */
    public static final int DEFAULT_ACTIVITY_TEXT_MAX_LEN = 2000;

    /** Default minimum interval between two streamed thinking activities. */
    public static final long DEFAULT_ACTIVITY_THROTTLE_MS = 500L;

    /** Default parent wait timeout; aligned with the turn timeout so one wait covers one turn. */
    public static final long WAIT_TIMEOUT_MS_DEFAULT = DEFAULT_TURN_TIMEOUT_MS;

    /** Lower bound applied to a caller supplied wait timeout. */
    public static final long WAIT_TIMEOUT_MS_MIN = 10_000L;

    /** Upper bound applied to a caller supplied wait timeout. */
    public static final long WAIT_TIMEOUT_MS_MAX = 3_600_000L;

    private final int maxSubagents;
    private final int maxConcurrentRunning;
    private final long turnTimeoutMs;
    private final boolean enableLruEviction;
    private final boolean enableActivityStream;
    private final int activityQueueSize;
    private final int activityTextMaxLen;
    private final long activityThrottleMs;
    private final boolean enableTranscriptStream;

    private SubagentRuntimeConfig(Builder builder) {
        this.maxSubagents = builder.maxSubagents;
        this.maxConcurrentRunning = builder.maxConcurrentRunning;
        this.turnTimeoutMs = builder.turnTimeoutMs;
        this.enableLruEviction = builder.enableLruEviction;
        this.enableActivityStream = builder.enableActivityStream;
        this.activityQueueSize = builder.activityQueueSize;
        this.activityTextMaxLen = builder.activityTextMaxLen;
        this.activityThrottleMs = builder.activityThrottleMs;
        this.enableTranscriptStream = builder.enableTranscriptStream;
    }

    /**
     * Creates a configuration with every default applied.
     *
     * @return default configuration
     */
    public static SubagentRuntimeConfig defaults() {
        return builder().build();
    }

    /**
     * Creates a configuration builder.
     *
     * @return builder seeded with the defaults
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Clamps a caller supplied wait timeout into the accepted range.
     *
     * @param timeoutMs requested timeout in milliseconds, {@code null} meaning "use the default"
     * @return timeout clamped to {@code [WAIT_TIMEOUT_MS_MIN, WAIT_TIMEOUT_MS_MAX]}
     */
    public static long clampWaitTimeoutMs(Long timeoutMs) {
        long value = timeoutMs == null ? WAIT_TIMEOUT_MS_DEFAULT : timeoutMs;
        return Math.min(Math.max(value, WAIT_TIMEOUT_MS_MIN), WAIT_TIMEOUT_MS_MAX);
    }

    public int maxSubagents() {
        return maxSubagents;
    }

    public int maxConcurrentRunning() {
        return maxConcurrentRunning;
    }

    public long turnTimeoutMs() {
        return turnTimeoutMs;
    }

    public boolean enableLruEviction() {
        return enableLruEviction;
    }

    public boolean enableActivityStream() {
        return enableActivityStream;
    }

    public int activityQueueSize() {
        return activityQueueSize;
    }

    public int activityTextMaxLen() {
        return activityTextMaxLen;
    }

    public long activityThrottleMs() {
        return activityThrottleMs;
    }

    public boolean enableTranscriptStream() {
        return enableTranscriptStream;
    }

    /**
     * Builder for {@link SubagentRuntimeConfig}.
     */
    public static final class Builder {

        private int maxSubagents = DEFAULT_MAX_SUBAGENTS;
        private int maxConcurrentRunning = DEFAULT_MAX_CONCURRENT_RUNNING;
        private long turnTimeoutMs = DEFAULT_TURN_TIMEOUT_MS;
        private boolean enableLruEviction = true;
        private boolean enableActivityStream = true;
        private int activityQueueSize = DEFAULT_ACTIVITY_QUEUE_SIZE;
        private int activityTextMaxLen = DEFAULT_ACTIVITY_TEXT_MAX_LEN;
        private long activityThrottleMs = DEFAULT_ACTIVITY_THROTTLE_MS;
        private boolean enableTranscriptStream = true;

        private Builder() {
        }

        public Builder maxSubagents(int value) {
            this.maxSubagents = value;
            return this;
        }

        public Builder maxConcurrentRunning(int value) {
            this.maxConcurrentRunning = value;
            return this;
        }

        public Builder turnTimeoutMs(long value) {
            this.turnTimeoutMs = value;
            return this;
        }

        public Builder enableLruEviction(boolean value) {
            this.enableLruEviction = value;
            return this;
        }

        public Builder enableActivityStream(boolean value) {
            this.enableActivityStream = value;
            return this;
        }

        public Builder activityQueueSize(int value) {
            this.activityQueueSize = value;
            return this;
        }

        public Builder activityTextMaxLen(int value) {
            this.activityTextMaxLen = value;
            return this;
        }

        public Builder activityThrottleMs(long value) {
            this.activityThrottleMs = value;
            return this;
        }

        public Builder enableTranscriptStream(boolean value) {
            this.enableTranscriptStream = value;
            return this;
        }

        /**
         * Builds the configuration.
         *
         * @return immutable configuration
         */
        public SubagentRuntimeConfig build() {
            return new SubagentRuntimeConfig(this);
        }
    }
}

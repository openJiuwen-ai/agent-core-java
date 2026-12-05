/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Configuration for the super agent runtime.
 *
 * <p>Only the fields required by the first delivery slice are defined here; new
 * fields must remain backward compatible by providing defaults.</p>
 *
 * @since 0.1.17
 */
public final class SuperAgentConfig {

    /** Default upper bound for concurrently running workers. */
    public static final int DEFAULT_MAX_WORKERS = 8;

    /** Default upper bound for concurrent background commands per worker. */
    public static final int DEFAULT_MAX_BACKGROUND_TASKS = 4;

    /** Default timeout for a background command. */
    public static final Duration DEFAULT_BACKGROUND_TIMEOUT = Duration.ofSeconds(600);

    /** Default number of read-only tool calls the Master may run in one turn. */
    public static final int DEFAULT_MASTER_MAX_TOOL_CALLS_PER_TURN = 4;

    /** Default longest wait for one Master tool call before the call is abandoned. */
    public static final Duration DEFAULT_MASTER_TOOL_CALL_TIMEOUT = Duration.ofSeconds(20);

    /** Default character limit for the text of one tool result entering the Master's context. */
    public static final int DEFAULT_MASTER_TOOL_RESULT_MAX_CHARS = 12_000;

    private final Path dataDir;
    private final int maxWorkers;
    private final int maxBackgroundTasks;
    private final Duration backgroundTimeout;
    private final boolean asynchronousToolsEnabled;
    private final StateStoreType stateStoreType;
    private final boolean masterExecutionEnabled;
    private final int masterMaxToolCallsPerTurn;
    private final Duration masterToolCallTimeout;
    private final int masterToolResultMaxChars;

    private SuperAgentConfig(Builder builder) {
        this.dataDir = builder.dataDir;
        this.maxWorkers = builder.maxWorkers;
        this.maxBackgroundTasks = builder.maxBackgroundTasks;
        this.backgroundTimeout = builder.backgroundTimeout;
        this.asynchronousToolsEnabled = builder.asynchronousToolsEnabled;
        this.stateStoreType = builder.stateStoreType;
        this.masterExecutionEnabled = builder.masterExecutionEnabled;
        this.masterMaxToolCallsPerTurn = builder.masterMaxToolCallsPerTurn;
        this.masterToolCallTimeout = builder.masterToolCallTimeout;
        this.masterToolResultMaxChars = builder.masterToolResultMaxChars;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Path dataDir() {
        return dataDir;
    }

    public int maxWorkers() {
        return maxWorkers;
    }

    public int maxBackgroundTasks() {
        return maxBackgroundTasks;
    }

    public Duration backgroundTimeout() {
        return backgroundTimeout;
    }

    public boolean isAsynchronousToolsEnabled() {
        return asynchronousToolsEnabled;
    }

    /** Selected state backend; the host still supplies the concrete store for Redis. */
    public StateStoreType stateStoreType() {
        return stateStoreType;
    }

    /**
     * Whether the Master may run read-only tools itself.
     *
     * <p>It has no effect on a host that provides no execution tools through
     * {@code AgentFactoryPort#createMasterExecutionTools}; such a Master stays a
     * pure controller either way.</p>
     *
     * @return {@code true} when execution tools are registered on the Master
     */
    public boolean isMasterExecutionEnabled() {
        return masterExecutionEnabled;
    }

    /** @return most read-only tool calls the Master may make in one turn; always positive */
    public int masterMaxToolCallsPerTurn() {
        return masterMaxToolCallsPerTurn;
    }

    /** @return longest wait for one Master tool call; always positive */
    public Duration masterToolCallTimeout() {
        return masterToolCallTimeout;
    }

    /** @return character limit for the text of one tool result; always positive */
    public int masterToolResultMaxChars() {
        return masterToolResultMaxChars;
    }

    /** Backend selected for compute/state separation. */
    public enum StateStoreType {
        FILE,
        REDIS
    }

    /** Builder for {@link SuperAgentConfig}. */
    public static final class Builder {

        private Path dataDir;
        private int maxWorkers = DEFAULT_MAX_WORKERS;
        private int maxBackgroundTasks = DEFAULT_MAX_BACKGROUND_TASKS;
        private Duration backgroundTimeout = DEFAULT_BACKGROUND_TIMEOUT;
        private boolean asynchronousToolsEnabled = true;
        private StateStoreType stateStoreType = StateStoreType.FILE;
        private boolean masterExecutionEnabled = true;
        private int masterMaxToolCallsPerTurn = DEFAULT_MASTER_MAX_TOOL_CALLS_PER_TURN;
        private Duration masterToolCallTimeout = DEFAULT_MASTER_TOOL_CALL_TIMEOUT;
        private int masterToolResultMaxChars = DEFAULT_MASTER_TOOL_RESULT_MAX_CHARS;

        public Builder dataDir(Path value) {
            this.dataDir = value;
            return this;
        }

        public Builder maxWorkers(int value) {
            this.maxWorkers = value;
            return this;
        }

        public Builder maxBackgroundTasks(int value) {
            this.maxBackgroundTasks = value;
            return this;
        }

        public Builder backgroundTimeout(Duration value) {
            this.backgroundTimeout = value;
            return this;
        }

        public Builder asynchronousToolsEnabled(boolean value) {
            this.asynchronousToolsEnabled = value;
            return this;
        }

        /**
         * Select the state backend.
         *
         * @param value backend type; {@code REDIS} requires the host to provide a store
         * @return this builder
         */
        public Builder stateStoreType(StateStoreType value) {
            this.stateStoreType = value;
            return this;
        }

        /**
         * Let the Master run the read-only execution tools its host provides, or turn that off.
         *
         * @param value {@code true} to register the execution tools, {@code false} for a control-only Master
         * @return this builder
         */
        public Builder masterExecutionEnabled(boolean value) {
            this.masterExecutionEnabled = value;
            return this;
        }

        /**
         * Set how many read-only tool calls the Master may make in one turn.
         *
         * @param value call limit per turn; must be positive
         * @return this builder
         */
        public Builder masterMaxToolCallsPerTurn(int value) {
            this.masterMaxToolCallsPerTurn = value;
            return this;
        }

        /**
         * Set the longest wait for one Master tool call.
         *
         * @param value per-call timeout; must be positive
         * @return this builder
         */
        public Builder masterToolCallTimeout(Duration value) {
            this.masterToolCallTimeout = value;
            return this;
        }

        /**
         * Set the character limit for the text of one tool result entering the Master's context.
         *
         * @param value result size limit; must be positive
         * @return this builder
         */
        public Builder masterToolResultMaxChars(int value) {
            this.masterToolResultMaxChars = value;
            return this;
        }

        public SuperAgentConfig build() {
            Objects.requireNonNull(dataDir, "dataDir must not be null");
            if (maxWorkers <= 0) {
                throw new IllegalArgumentException("maxWorkers must be positive");
            }
            if (maxBackgroundTasks <= 0) {
                throw new IllegalArgumentException("maxBackgroundTasks must be positive");
            }
            Objects.requireNonNull(backgroundTimeout, "backgroundTimeout must not be null");
            if (backgroundTimeout.isNegative() || backgroundTimeout.isZero()) {
                throw new IllegalArgumentException("backgroundTimeout must be positive");
            }
            if (masterMaxToolCallsPerTurn <= 0) {
                throw new IllegalArgumentException("masterMaxToolCallsPerTurn must be positive");
            }
            Objects.requireNonNull(masterToolCallTimeout, "masterToolCallTimeout must not be null");
            if (masterToolCallTimeout.isNegative() || masterToolCallTimeout.isZero()) {
                throw new IllegalArgumentException("masterToolCallTimeout must be positive");
            }
            if (masterToolResultMaxChars <= 0) {
                throw new IllegalArgumentException("masterToolResultMaxChars must be positive");
            }
            Objects.requireNonNull(stateStoreType, "stateStoreType must not be null");
            return new SuperAgentConfig(this);
        }
    }
}

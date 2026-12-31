/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Construction inputs for {@link SubagentInstance}.
 *
 * <p>Mirrors the keyword-only constructor of {@code SubagentInstance} in
 * {@code openjiuwen/harness/subagent_runtime/instance.py}. Hand-written builder (no Lombok, per
 * the repository convention for new files).</p>
 *
 * @since 0.1.19
 */
public final class SubagentInstanceParams {

    private final String subagentId;
    private final String subagentType;
    private final String displayName;
    private final String role;
    private final String parentSessionId;
    private final AgentSessionApi parentSession;
    private final DeepAgent agent;
    private final Supplier<AgentSessionApi> sessionFactory;
    private final Semaphore runningSemaphore;
    private final ExecutorService workerPool;
    private final ExecutorService turnPool;
    private final long turnTimeoutMillis;
    private final boolean includeParentSessionId;

    private SubagentInstanceParams(Builder builder) {
        this.subagentId = builder.subagentId;
        this.subagentType = builder.subagentType;
        this.displayName = builder.displayName;
        this.role = builder.role;
        this.parentSessionId = builder.parentSessionId;
        this.parentSession = builder.parentSession;
        this.agent = builder.agent;
        this.sessionFactory = builder.sessionFactory;
        this.runningSemaphore = builder.runningSemaphore;
        this.workerPool = builder.workerPool;
        this.turnPool = builder.turnPool;
        this.turnTimeoutMillis = builder.turnTimeoutMillis;
        this.includeParentSessionId = builder.includeParentSessionId;
    }

    /**
     * Creates a builder.
     *
     * @return empty builder
     */
    public static Builder builder() {
        return new Builder();
    }

    public String subagentId() {
        return subagentId;
    }

    public String subagentType() {
        return subagentType;
    }

    public String displayName() {
        return displayName;
    }

    public String role() {
        return role;
    }

    public String parentSessionId() {
        return parentSessionId;
    }

    public AgentSessionApi parentSession() {
        return parentSession;
    }

    public DeepAgent agent() {
        return agent;
    }

    public Supplier<AgentSessionApi> sessionFactory() {
        return sessionFactory;
    }

    public Semaphore runningSemaphore() {
        return runningSemaphore;
    }

    public ExecutorService workerPool() {
        return workerPool;
    }

    public ExecutorService turnPool() {
        return turnPool;
    }

    public long turnTimeoutMillis() {
        return turnTimeoutMillis;
    }

    public boolean includeParentSessionId() {
        return includeParentSessionId;
    }

    /**
     * Builder for {@link SubagentInstanceParams}.
     */
    public static final class Builder {
        private String subagentId = "";
        private String subagentType = "";
        private String displayName = "";
        private String role = "";
        private String parentSessionId = "";
        private AgentSessionApi parentSession;
        private DeepAgent agent;
        private Supplier<AgentSessionApi> sessionFactory;
        private Semaphore runningSemaphore;
        private ExecutorService workerPool;
        private ExecutorService turnPool;
        private long turnTimeoutMillis;
        private boolean includeParentSessionId;

        private Builder() {
        }

        public Builder subagentId(String value) {
            this.subagentId = value == null ? "" : value;
            return this;
        }

        public Builder subagentType(String value) {
            this.subagentType = value == null ? "" : value;
            return this;
        }

        public Builder displayName(String value) {
            this.displayName = value == null ? "" : value;
            return this;
        }

        public Builder role(String value) {
            this.role = value == null ? "" : value;
            return this;
        }

        public Builder parentSessionId(String value) {
            this.parentSessionId = value == null ? "" : value;
            return this;
        }

        public Builder parentSession(AgentSessionApi value) {
            this.parentSession = value;
            return this;
        }

        public Builder agent(DeepAgent value) {
            this.agent = value;
            return this;
        }

        public Builder sessionFactory(Supplier<AgentSessionApi> value) {
            this.sessionFactory = value;
            return this;
        }

        public Builder runningSemaphore(Semaphore value) {
            this.runningSemaphore = value;
            return this;
        }

        public Builder workerPool(ExecutorService value) {
            this.workerPool = value;
            return this;
        }

        public Builder turnPool(ExecutorService value) {
            this.turnPool = value;
            return this;
        }

        public Builder turnTimeoutMillis(long value) {
            this.turnTimeoutMillis = value;
            return this;
        }

        public Builder includeParentSessionId(boolean value) {
            this.includeParentSessionId = value;
            return this;
        }

        /**
         * Builds the parameters.
         *
         * @return immutable parameters
         */
        public SubagentInstanceParams build() {
            return new SubagentInstanceParams(this);
        }
    }
}

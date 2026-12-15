/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.superagent.rails.WorkerObservationRail;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry;
import com.openjiuwen.harness.superagent.worker.WorkerTelemetry;
import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

/**
 * Everything one worker owns: agent, session, workspace, thread and telemetry.
 *
 * <p>Each worker gets its own single-thread executor so the agent loop never
 * shares a thread (and therefore a working directory) with another worker.</p>
 *
 * @since 0.1.17
 */
public final class InvocationContext implements AutoCloseable {
    private static final String SESSION_PREFIX = "superagent:w:";

    private final WorkerSpec spec;
    private final DeepAgent agent;
    private final AgentSession session;
    private final ExecutorService executor;
    private final WorkerTelemetry telemetry;
    private final AsyncProcessRegistry asyncProcesses;

    private InvocationContext(WorkerSpec spec, DeepAgent agent, AgentSession session,
                              ExecutorService executor, WorkerTelemetry telemetry,
                              AsyncProcessRegistry asyncProcesses) {
        this.spec = spec;
        this.agent = agent;
        this.session = session;
        this.executor = executor;
        this.telemetry = telemetry;
        this.asyncProcesses = asyncProcesses;
    }

    /**
     * Create a context for one worker with the default background-command policy.
     *
     * @param spec worker description
     * @param agent worker agent
     * @return context owning the session and executor
     */
    public static InvocationContext create(WorkerSpec spec, DeepAgent agent) {
        return create(spec, agent, AsyncProcessRegistry.DEFAULT_MAX_CONCURRENT,
                AsyncProcessRegistry.DEFAULT_TIMEOUT);
    }

    /**
     * Create a context for one worker.
     *
     * @param spec worker description
     * @param agent worker agent
     * @param maxBackgroundTasks concurrent background commands for this worker
     * @param backgroundTimeout default timeout for a background command
     * @return context owning the session, executor and background registry
     */
    public static InvocationContext create(WorkerSpec spec, DeepAgent agent,
                                           int maxBackgroundTasks, Duration backgroundTimeout) {
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(agent, "agent must not be null");
        String sessionId = SESSION_PREFIX + spec.workerId();
        AgentSession session = AgentSession.createAgentSession(sessionId, Map.of(), agent.getCard());
        ExecutorService executor = OpenJiuwenExecutors.newSingleThreadExecutor(
                "superagent-worker-" + spec.workerId(), true);
        AsyncProcessRegistry asyncProcesses = new AsyncProcessRegistry(maxBackgroundTasks, backgroundTimeout);
        WorkerTelemetry telemetry = new WorkerTelemetry(spec.workerId());
        registerTelemetryRail(agent, telemetry);
        return new InvocationContext(spec, agent, session, executor, telemetry, asyncProcesses);
    }

    /**
     * Attach the observation rail to the worker's inner ReAct agent.
     *
     * <p>Sentinel stall detectors read this telemetry; without the rail the
     * baseline stays at worker construction time and an active worker looks
     * idle once half the deadline elapses.</p>
     *
     * @param agent worker agent whose inner ReAct agent receives the rail
     * @param telemetry telemetry sink the rail records into
     */
    private static void registerTelemetryRail(DeepAgent agent, WorkerTelemetry telemetry) {
        Object inner = agent.reactAgent();
        if (!(inner instanceof BaseAgent reactAgent)) {
            com.openjiuwen.core.common.logging.Loggers.AGENT.warning(
                    "worker agent has no inner ReAct agent; sentinel telemetry is not attached");
            return;
        }
        reactAgent.registerRail(new WorkerObservationRail(telemetry)).toCompletableFuture().join();
    }

    public WorkerSpec spec() {
        return spec;
    }

    public DeepAgent agent() {
        return agent;
    }

    public AgentSession session() {
        return session;
    }

    public AgentSessionApi sessionApi() {
        return session;
    }

    public ExecutorService executor() {
        return executor;
    }

    public WorkerTelemetry telemetry() {
        return telemetry;
    }

    /**
     * Background command registry owned by this worker.
     *
     * @return registry of this worker's background commands
     */
    public AsyncProcessRegistry asyncProcesses() {
        return asyncProcesses;
    }

    /**
     * Get the identifier of the worker session.
     *
     * @return session identifier
     */
    public String sessionId() {
        return session.getSessionId();
    }

    @Override
    public void close() {
        asyncProcesses.close();
        executor.shutdownNow();
        try {
            agent.close();
        } catch (IllegalStateException error) {
            com.openjiuwen.core.common.logging.Loggers.AGENT
                    .warning("worker agent close failed: " + spec.workerId(), error);
        }
    }
}

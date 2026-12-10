/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.harness.superagent.api.SuperAgentConfig;
import com.openjiuwen.harness.superagent.api.SuperAgentEvent;
import com.openjiuwen.harness.superagent.api.SuperAgentRuntime;
import com.openjiuwen.harness.superagent.api.SuperAgentState;
import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.utils.IsolatedActions;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Default super agent runtime: owns the lifecycle and the shared worker executor.
 *
 * <p>Additional domains (proactive, memory, security, distributed) attach to this
 * runtime through the lifecycle registry.</p>
 *
 * @since 0.1.17
 */
public final class SuperAgentRuntimeImpl implements SuperAgentRuntime {
    private static final String EXECUTOR_NAME = "superagent-runtime";

    private final SuperAgentConfig config;
    private final SuperAgentLifecycle lifecycle = new SuperAgentLifecycle();
    private final List<Consumer<SuperAgentEvent>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicReference<SuperAgentState> state = new AtomicReference<>(SuperAgentState.CREATED);

    private volatile ExecutorService executor;

    public SuperAgentRuntimeImpl(SuperAgentConfig config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    @Override
    public void start() {
        if (!state.compareAndSet(SuperAgentState.CREATED, SuperAgentState.RUNNING)) {
            if (state.get() == SuperAgentState.RUNNING) {
                return;
            }
            throw new IllegalStateException("cannot start runtime in state " + state.get());
        }
        try {
            executor = OpenJiuwenExecutors.newBoundedModulePool(EXECUTOR_NAME, true);
            lifecycle.register(EXECUTOR_NAME, executor::shutdownNow);
            Loggers.AGENT.info("superagent runtime started: executor={}", EXECUTOR_NAME);
            emit(new SuperAgentEvent.Started(Instant.now()));
        } catch (RuntimeException | Error error) {
            state.set(SuperAgentState.FAILED);
            lifecycle.closeAll();
            emit(new SuperAgentEvent.Failed(Instant.now(), "START_FAILED", message(error)));
            throw error;
        }
    }

    @Override
    public void stop() {
        SuperAgentState current = state.get();
        if (current == SuperAgentState.STOPPED || current == SuperAgentState.CREATED) {
            state.set(SuperAgentState.STOPPED);
            return;
        }
        if (!state.compareAndSet(current, SuperAgentState.STOPPING)) {
            return;
        }
        lifecycle.closeAll();
        state.set(SuperAgentState.STOPPED);
        Loggers.AGENT.info("superagent runtime stopped");
        emit(new SuperAgentEvent.Stopped(Instant.now()));
    }

    @Override
    public SuperAgentState state() {
        return state.get();
    }

    @Override
    public void addEventListener(Consumer<SuperAgentEvent> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /**
     * Acquired on {@link #start()}; {@code null} before start and after stop.
     *
     * @return shared worker executor, or {@code null} when not running
     */
    public ExecutorService executor() {
        return executor;
    }

    public SuperAgentConfig config() {
        return config;
    }

    /**
     * Publish a domain event to registered listeners.
     *
     * @param event event to publish
     */
    public void publish(SuperAgentEvent event) {
        if (event != null) {
            emit(event);
        }
    }

    private void emit(SuperAgentEvent event) {
        for (Consumer<SuperAgentEvent> listener : listeners) {
            Optional<Throwable> failure = IsolatedActions.runIsolated(() -> listener.accept(event));
            if (failure.isPresent()) {
                Throwable error = failure.get();
                if (error instanceof Error fatal) {
                    throw fatal;
                }
                // A broken listener must not break lifecycle transitions.
                com.openjiuwen.core.common.logging.Loggers.AGENT
                        .warning("superagent event listener failed: " + event.getClass().getSimpleName(), error);
            }
        }
    }

    private static String message(Throwable error) {
        String text = error.getMessage();
        return text == null || text.isBlank() ? error.getClass().getSimpleName() : text;
    }
}

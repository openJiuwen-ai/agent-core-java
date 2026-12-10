/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.util.function.Consumer;

/**
 * Facade of the super agent runtime.
 *
 * <p>Implementations own the lifecycle of workers, rails, and tool registries.
 * Callers must {@link #start()} before submitting inputs and {@link #stop()}
 * before dropping the reference.</p>
 *
 * @since 0.1.17
 */
public interface SuperAgentRuntime extends AutoCloseable {
    /**
     * Start the runtime. Idempotent.
     */
    void start();

    /**
     * Stop the runtime and release owned resources. Idempotent.
     */
    void stop();

    /**
     * Current lifecycle state.
     *
     * @return the current lifecycle state
     */
    SuperAgentState state();

    /**
     * Subscribe to domain notifications.
     *
     * @param listener consumer invoked for every published event
     */
    void addEventListener(Consumer<SuperAgentEvent> listener);

    @Override
    default void close() {
        stop();
    }
}

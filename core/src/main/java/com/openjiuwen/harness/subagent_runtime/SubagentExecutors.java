/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;

import java.util.concurrent.ExecutorService;

/**
 * Thread pool factory for the subagent runtime.
 *
 * <p>All pools go through {@link OpenJiuwenExecutors} so naming, exception logging and JVM exit
 * cleanup stay uniform across the repository (creating pools with {@code Executors} directly is
 * forbidden by the project conventions).</p>
 *
 * @since 0.1.19
 */
public final class SubagentExecutors {

    /** Queue depth of the per-control worker pool; ops beyond it are rejected. */
    public static final int WORKER_QUEUE_CAPACITY = 64;

    /** Queue depth of the per-control turn pool. */
    public static final int TURN_QUEUE_CAPACITY = 16;

    private static final String WORKER_PREFIX = "subagent-worker";
    private static final String TURN_PREFIX = "subagent-turn";
    private static final String EVENT_PREFIX = "subagent-events-";

    private SubagentExecutors() {
    }

    /**
     * Creates the pool that runs each instance's serial op loop.
     *
     * @param maxSize maximum number of worker threads, must be positive
     * @return daemon pool named {@code subagent-worker-N}
     */
    public static ExecutorService workerPool(int maxSize) {
        int size = Math.max(1, maxSize);
        return OpenJiuwenExecutors.newBoundedModulePool(WORKER_PREFIX, size, WORKER_QUEUE_CAPACITY, true);
    }

    /**
     * Creates the pool that runs the actual subagent turns.
     *
     * @param maxSize maximum number of concurrently executing turns, must be positive
     * @return daemon pool named {@code subagent-turn-N}
     */
    public static ExecutorService turnPool(int maxSize) {
        int size = Math.max(1, maxSize);
        return OpenJiuwenExecutors.newBoundedModulePool(TURN_PREFIX, size, TURN_QUEUE_CAPACITY, true);
    }

    /**
     * Creates the single-threaded pool that serializes writes to the parent session stream.
     *
     * @param sessionId parent session id, used for the thread name suffix
     * @return daemon single thread executor named {@code subagent-events-&lt;sid8&gt;-N}
     */
    public static ExecutorService eventPool(String sessionId) {
        return OpenJiuwenExecutors.newSingleThreadExecutor(
                EVENT_PREFIX + SubagentIds.shortSuffix(sessionId), true);
    }
}

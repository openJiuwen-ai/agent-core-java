/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.core.common.logging.Loggers;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Tracks owned resources and releases them in reverse creation order.
 *
 * <p>Shutdown failures are logged and never interrupt the remaining releases.</p>
 *
 * @since 0.1.17
 */
public final class SuperAgentLifecycle {
    private final Deque<Resource> resources = new ArrayDeque<>();

    /**
     * Register a resource for later release.
     *
     * @param name resource name used in logs
     * @param resource resource to close; {@code null} is ignored
     */
    public synchronized void register(String name, AutoCloseable resource) {
        if (resource != null) {
            resources.push(new Resource(name, resource));
        }
    }

    /**
     * Release all registered resources in reverse creation order.
     */
    public void closeAll() {
        while (true) {
            Resource next;
            synchronized (this) {
                next = resources.poll();
            }
            if (next == null) {
                return;
            }
            try {
                next.resource().close();
            } catch (RuntimeException | Error error) {
                Loggers.AGENT.warning("superagent resource close failed: " + next.name(), error);
            } catch (Exception exception) {
                // Checked exceptions from AutoCloseable.close are reported, never swallowed.
                Loggers.AGENT.warning("superagent resource close failed: " + next.name(), exception);
            }
        }
    }

    /**
     * Registered resource count; intended for diagnostics and tests.
     *
     * @return the number of resources currently registered
     */
    public synchronized int size() {
        return resources.size();
    }

    private record Resource(String name, AutoCloseable resource) {
    }
}

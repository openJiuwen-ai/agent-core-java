/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.thread;

import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.utils.IsolatedActions;

import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Delivers thread triggers straight to subscribed workers.
 *
 * <p>This is the fast path that keeps the master out of routine follow-ups.
 * Delivery to one worker never blocks delivery to another.</p>
 *
 * @since 0.1.17
 */
public final class EventFanout {
    private final ThreadRegistry registry;
    private final Map<String, Consumer<Trigger>> sinks = new ConcurrentHashMap<>();

    public EventFanout(ThreadRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    /**
     * Bind a worker sink; replaces any previous binding.
     *
     * @param workerId worker identifier
     * @param sink sink receiving triggers; {@code null} removes the binding
     */
    public void bind(String workerId, Consumer<Trigger> sink) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        if (sink == null) {
            sinks.remove(workerId);
            return;
        }
        sinks.put(workerId, sink);
    }

    /**
     * Remove the sink binding of one worker.
     *
     * @param workerId worker identifier; ignored when {@code null}
     */
    public void unbind(String workerId) {
        if (workerId != null) {
            sinks.remove(workerId);
        }
    }

    /**
     * Deliver one trigger to every subscribed worker that has a sink.
     *
     * @param trigger trigger to fan out
     * @return number of workers the trigger was delivered to
     */
    public int fanout(Trigger trigger) {
        if (trigger == null) {
            return 0;
        }
        List<String> subscribers = registry.subscribersOf(trigger.thread().key());
        int delivered = 0;
        for (String workerId : subscribers) {
            Consumer<Trigger> sink = sinks.get(workerId);
            if (sink == null) {
                continue;
            }
            Optional<Throwable> failure = IsolatedActions.runIsolated(() -> sink.accept(trigger));
            if (failure.isPresent()) {
                Throwable error = failure.get();
                if (error instanceof Error fatal) {
                    throw fatal;
                }
                Loggers.AGENT.warning("fanout to worker failed: " + workerId, error);
            } else {
                delivered++;
            }
        }
        return delivered;
    }
}

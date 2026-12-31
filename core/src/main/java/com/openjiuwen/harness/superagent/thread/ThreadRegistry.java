/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.thread;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Many-to-many subscription between threads and workers.
 *
 * <p>When a thread has subscribers, later triggers under that thread bypass the
 * master entirely. A worker may subscribe to several threads, and a thread
 * may be observed by several workers so they can see each other's actions.</p>
 *
 * @since 0.1.17
 */
public final class ThreadRegistry {
    private final Map<String, Set<String>> subscribersByThread = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> threadsByWorker = new ConcurrentHashMap<>();

    /**
     * Subscribe a worker to a thread.
     *
     * @param threadKey thread key, e.g. {@code pr:42}
     * @param workerId worker identifier
     * @return {@code true} when the subscription is new
     */
    public boolean subscribe(String threadKey, String workerId) {
        requireText(threadKey, "threadKey");
        requireText(workerId, "workerId");
        boolean isAdded = subscribersByThread
                .computeIfAbsent(threadKey, ignored -> ConcurrentHashMap.newKeySet())
                .add(workerId);
        threadsByWorker.computeIfAbsent(workerId, ignored -> ConcurrentHashMap.newKeySet()).add(threadKey);
        return isAdded;
    }

    /**
     * Remove one subscription.
     *
     * @param threadKey thread key
     * @param workerId worker identifier
     * @return {@code true} when a subscription existed
     */
    public boolean unsubscribe(String threadKey, String workerId) {
        Set<String> subscribers = subscribersByThread.get(threadKey);
        boolean isRemoved = subscribers != null && subscribers.remove(workerId);
        Set<String> threads = threadsByWorker.get(workerId);
        if (threads != null) {
            threads.remove(threadKey);
            if (threads.isEmpty()) {
                threadsByWorker.remove(workerId);
            }
        }
        if (subscribers != null && subscribers.isEmpty()) {
            subscribersByThread.remove(threadKey);
        }
        return isRemoved;
    }

    /**
     * Remove every subscription of a worker.
     *
     * @param workerId worker identifier
     * @return thread keys the worker was subscribed to
     */
    public List<String> unsubscribeAll(String workerId) {
        Set<String> threads = threadsByWorker.remove(workerId);
        if (threads == null) {
            return List.of();
        }
        for (String threadKey : threads) {
            Set<String> subscribers = subscribersByThread.get(threadKey);
            if (subscribers != null) {
                subscribers.remove(workerId);
                if (subscribers.isEmpty()) {
                    subscribersByThread.remove(threadKey);
                }
            }
        }
        return new ArrayList<>(threads);
    }

    /**
     * Subscribers of a thread in insertion order.
     *
     * @param threadKey thread key
     * @return subscriber worker identifiers, never {@code null}
     */
    public List<String> subscribersOf(String threadKey) {
        Set<String> subscribers = subscribersByThread.get(threadKey);
        return subscribers == null ? List.of() : new ArrayList<>(subscribers);
    }

    /**
     * Threads a worker follows.
     *
     * @param workerId worker identifier
     * @return thread keys the worker subscribes to, never {@code null}
     */
    public List<String> threadsOf(String workerId) {
        Set<String> threads = threadsByWorker.get(workerId);
        return threads == null ? List.of() : new ArrayList<>(threads);
    }

    /**
     * Whether a thread currently has subscribers.
     *
     * @param threadKey thread key
     * @return {@code true} when at least one worker subscribes to the thread
     */
    public boolean isSubscribed(String threadKey) {
        Set<String> subscribers = subscribersByThread.get(threadKey);
        return subscribers != null && !subscribers.isEmpty();
    }

    /**
     * Snapshot for persistence or diagnostics.
     *
     * @return copy of thread key to ordered subscriber list
     */
    public Map<String, List<String>> snapshot() {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : subscribersByThread.entrySet()) {
            copy.put(entry.getKey(), new ArrayList<>(new LinkedHashSet<>(entry.getValue())));
        }
        return copy;
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}

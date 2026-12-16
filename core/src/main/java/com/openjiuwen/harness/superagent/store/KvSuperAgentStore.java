/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.store;

import com.openjiuwen.harness.superagent.api.TaskView;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.core.foundation.store.BaseKVStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

/**
 * KV-backed super agent store for compute/state separation.
 *
 * <p>Works with any {@link BaseKVStore} the host provides, including the Redis
 * provider. There is no local cache: every read goes to the backend, so a
 * restarted process sees the same state and a second process cannot diverge
 * silently.</p>
 *
 * <p>Backend failures surface as {@link IllegalStateException}. Returning empty
 * results on failure would look like "no state", which is exactly the silent
 * loss the design forbids.</p>
 *
 * @since 0.1.17
 */
public final class KvSuperAgentStore implements SuperAgentStore {
    /** Default key prefix. */
    public static final String DEFAULT_PREFIX = "superagent:";

    private static final String WORKER_SEGMENT = "w:";
    private static final String TASK_SEGMENT = "t:";

    private final BaseKVStore store;
    private final String prefix;

    /**
     * Create a store with the default prefix.
     *
     * @param store KV backend
     */
    public KvSuperAgentStore(BaseKVStore store) {
        this(store, DEFAULT_PREFIX);
    }

    /**
     * Create a store.
     *
     * @param store KV backend
     * @param prefix key prefix used to isolate this deployment
     */
    public KvSuperAgentStore(BaseKVStore store, String prefix) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.prefix = prefix == null || prefix.isBlank() ? DEFAULT_PREFIX : prefix;
    }

    @Override
    public void saveWorker(WorkerSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        write(workerKey(snapshot.workerId()), StateMaps.toWorkerMap(snapshot));
    }

    @Override
    public Optional<WorkerSnapshot> worker(String workerId) {
        if (workerId == null) {
            return Optional.empty();
        }
        Object value = read(workerKey(workerId));
        if (value == null) {
            return Optional.empty();
        }
        return Optional.of(StateMaps.fromWorkerMap(asMap(value, workerKey(workerId))));
    }

    @Override
    public List<WorkerSnapshot> workers() {
        List<WorkerSnapshot> out = new ArrayList<>();
        for (Map.Entry<String, Object> entry : readPrefix(prefix + WORKER_SEGMENT).entrySet()) {
            out.add(StateMaps.fromWorkerMap(asMap(entry.getValue(), entry.getKey())));
        }
        return out;
    }

    @Override
    public void removeWorker(String workerId) {
        if (workerId == null) {
            return;
        }
        try {
            store.delete(workerKey(workerId)).join();
        } catch (CompletionException | CancellationException error) {
            throw new IllegalStateException("superagent state delete failed: " + workerKey(workerId), error);
        }
    }

    @Override
    public void saveTask(TaskView view) {
        Objects.requireNonNull(view, "view must not be null");
        write(taskKey(view.taskId()), StateMaps.toTaskMap(view));
    }

    @Override
    public Optional<TaskView> task(String taskId) {
        if (taskId == null) {
            return Optional.empty();
        }
        Object value = read(taskKey(taskId));
        if (value == null) {
            return Optional.empty();
        }
        return Optional.of(StateMaps.fromTaskMap(asMap(value, taskKey(taskId))));
    }

    @Override
    public List<TaskView> tasks() {
        List<TaskView> out = new ArrayList<>();
        for (Map.Entry<String, Object> entry : readPrefix(prefix + TASK_SEGMENT).entrySet()) {
            out.add(StateMaps.fromTaskMap(asMap(entry.getValue(), entry.getKey())));
        }
        return out;
    }

    private String workerKey(String workerId) {
        return prefix + WORKER_SEGMENT + workerId;
    }

    private String taskKey(String taskId) {
        return prefix + TASK_SEGMENT + taskId;
    }

    private void write(String key, Map<String, Object> data) {
        try {
            store.set(key, data).join();
        } catch (CompletionException | CancellationException error) {
            throw new IllegalStateException("superagent state write failed: " + key, error);
        }
    }

    private Object read(String key) {
        try {
            return store.get(key).join();
        } catch (CompletionException | CancellationException error) {
            throw new IllegalStateException("superagent state read failed: " + key, error);
        }
    }

    private Map<String, Object> readPrefix(String keyPrefix) {
        try {
            Map<String, Object> values = store.getByPrefix(keyPrefix).join();
            return values == null ? Map.of() : values;
        } catch (CompletionException | CancellationException error) {
            throw new IllegalStateException("superagent state scan failed: " + keyPrefix, error);
        }
    }

    private static Map<String, Object> asMap(Object value, String key) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return out;
        }
        throw new IllegalStateException("superagent state has unexpected type for " + key + ": "
                + (value == null ? "null" : value.getClass().getName()));
    }
}

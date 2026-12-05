/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.harness.superagent.api.TaskView;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.core.common.logging.Loggers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * File-backed super agent store.
 *
 * <p>Each worker and task is one JSON file written atomically (temporary file +
 * move). Instants are stored as epoch millis and paths as strings so the format
 * does not depend on optional Jackson modules.</p>
 *
 * @since 0.1.17
 */
public final class FileSuperAgentStore implements SuperAgentStore {

    private static final String WORKERS_DIR = "workers";
    private static final String TASKS_DIR = "tasks";

    private final Path root;
    private final ObjectMapper mapper;
    private final Map<String, WorkerSnapshot> workerCache = new ConcurrentHashMap<>();
    private final Map<String, TaskView> taskCache = new ConcurrentHashMap<>();

    public FileSuperAgentStore(Path root) {
        this(root, new ObjectMapper());
    }

    public FileSuperAgentStore(Path root, ObjectMapper mapper) {
        this.root = Objects.requireNonNull(root, "root must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        load();
    }

    @Override
    public void saveWorker(WorkerSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        workerCache.put(snapshot.workerId(), snapshot);
        write(workerPath(snapshot.workerId()), StateMaps.toWorkerMap(snapshot));
    }

    @Override
    public Optional<WorkerSnapshot> worker(String workerId) {
        return workerId == null ? Optional.empty() : Optional.ofNullable(workerCache.get(workerId));
    }

    @Override
    public List<WorkerSnapshot> workers() {
        return new ArrayList<>(workerCache.values());
    }

    @Override
    public void removeWorker(String workerId) {
        if (workerId == null) {
            return;
        }
        workerCache.remove(workerId);
        try {
            Files.deleteIfExists(workerPath(workerId));
        } catch (IOException error) {
            Loggers.AGENT.warning("remove worker state failed: " + workerId, error);
        }
    }

    @Override
    public void saveTask(TaskView view) {
        Objects.requireNonNull(view, "view must not be null");
        taskCache.put(view.taskId(), view);
        write(taskPath(view.taskId()), StateMaps.toTaskMap(view));
    }

    @Override
    public Optional<TaskView> task(String taskId) {
        return taskId == null ? Optional.empty() : Optional.ofNullable(taskCache.get(taskId));
    }

    @Override
    public List<TaskView> tasks() {
        return new ArrayList<>(taskCache.values());
    }

    private void load() {
        loadDir(root.resolve(WORKERS_DIR), path -> {
            Map<String, Object> data = read(path);
            if (data != null) {
                WorkerSnapshot snapshot = StateMaps.fromWorkerMap(data);
                workerCache.put(snapshot.workerId(), snapshot);
            }
        });
        loadDir(root.resolve(TASKS_DIR), path -> {
            Map<String, Object> data = read(path);
            if (data != null) {
                TaskView view = StateMaps.fromTaskMap(data);
                taskCache.put(view.taskId(), view);
            }
        });
    }

    private void loadDir(Path dir, java.util.function.Consumer<Path> consumer) {
        try {
            Files.createDirectories(dir);
            try (var stream = Files.list(dir)) {
                stream.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(consumer);
            }
        } catch (IOException error) {
            Loggers.AGENT.warning("load autonomy state failed: " + dir, error);
        }
    }

    private Map<String, Object> read(Path path) {
        try {
            String json = Files.readString(path, StandardCharsets.UTF_8);
            return mapper.readValue(json, Map.class);
        } catch (IOException error) {
            Loggers.AGENT.warning("read autonomy state failed: " + path, error);
            return null;
        }
    }

    private void write(Path path, Map<String, Object> data) {
        try {
            Files.createDirectories(path.getParent());
            Path temp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(temp, mapper.writeValueAsString(data), StandardCharsets.UTF_8);
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) {
            Loggers.AGENT.warning("write autonomy state failed: " + path, error);
        }
    }

    private Path workerPath(String workerId) {
        return root.resolve(WORKERS_DIR).resolve(workerId + ".json");
    }

    private Path taskPath(String taskId) {
        return root.resolve(TASKS_DIR).resolve(taskId + ".json");
    }
}

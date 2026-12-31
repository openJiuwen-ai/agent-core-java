/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.store;

import com.openjiuwen.harness.superagent.api.TaskView;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerState;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Converts persisted super agent state to and from Jackson-friendly maps.
 *
 * <p>Instants are epoch millis and paths are strings, so the format works with
 * any {@code ObjectMapper} and with KV backends that store JSON values.</p>
 *
 * @since 0.1.17
 */
final class StateMaps {
    private StateMaps() {
    }

    static Map<String, Object> toWorkerMap(WorkerSnapshot snapshot) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workerId", snapshot.workerId());
        data.put("kind", snapshot.kind().name());
        data.put("state", snapshot.state().name());
        data.put("title", snapshot.title());
        data.put("workspace", snapshot.workspace() == null ? null : snapshot.workspace().toString());
        data.put("taskId", snapshot.taskId());
        data.put("lastMessage", snapshot.lastMessage());
        data.put("startedAt", snapshot.startedAt() == null ? null : snapshot.startedAt().toEpochMilli());
        data.put("updatedAt", snapshot.updatedAt() == null ? null : snapshot.updatedAt().toEpochMilli());
        return data;
    }

    static Map<String, Object> toTaskMap(TaskView view) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", view.taskId());
        data.put("title", view.title());
        data.put("state", view.state().name());
        data.put("workerIds", view.workerIds());
        data.put("artifacts", view.artifacts());
        data.put("updatedAt", view.updatedAt() == null ? null : view.updatedAt().toEpochMilli());
        return data;
    }

    static WorkerSnapshot fromWorkerMap(Map<String, Object> data) {
        return new WorkerSnapshot(
                String.valueOf(data.get("workerId")),
                WorkerKind.valueOf(String.valueOf(data.get("kind"))),
                WorkerState.valueOf(String.valueOf(data.get("state"))),
                String.valueOf(data.get("title")),
                data.get("workspace") == null ? null : Path.of(String.valueOf(data.get("workspace"))),
                data.get("taskId") == null ? null : String.valueOf(data.get("taskId")),
                data.get("lastMessage") == null ? null : String.valueOf(data.get("lastMessage")),
                instantOf(data.get("startedAt")).orElse(null),
                instantOf(data.get("updatedAt")).orElse(null));
    }

    static TaskView fromTaskMap(Map<String, Object> data) {
        return new TaskView(
                String.valueOf(data.get("taskId")),
                String.valueOf(data.get("title")),
                WorkerState.valueOf(String.valueOf(data.get("state"))),
                stringList(data.get("workerIds")),
                stringList(data.get("artifacts")),
                instantOf(data.get("updatedAt")).orElse(null));
    }

    static Optional<Instant> instantOf(Object value) {
        if (value instanceof Number number) {
            return Optional.of(Instant.ofEpochMilli(number.longValue()));
        }
        return Optional.empty();
    }

    static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(String.valueOf(item));
        }
        return out;
    }
}

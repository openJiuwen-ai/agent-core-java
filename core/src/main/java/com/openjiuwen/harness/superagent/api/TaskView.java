/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.time.Instant;
import java.util.List;

/**
 * Task-level projection used by host UIs and the task board.
 *
 * @param taskId task identifier
 * @param title human-readable title
 * @param state aggregate state
 * @param workerIds workers attached to the task
 * @param artifacts produced artifacts (paths or media references)
 * @param updatedAt last update
 * @since 0.1.17
 */
public record TaskView(
        String taskId,
        String title,
        WorkerState state,
        List<String> workerIds,
        List<String> artifacts,
        Instant updatedAt) {

    public TaskView {
        workerIds = workerIds == null ? List.of() : List.copyOf(workerIds);
        artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
    }
}

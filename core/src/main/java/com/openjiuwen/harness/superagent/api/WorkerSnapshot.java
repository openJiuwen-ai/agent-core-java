/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.nio.file.Path;
import java.time.Instant;

/**
 * Point-in-time view of one worker.
 *
 * @param workerId worker identifier
 * @param kind execution shape
 * @param state current lifecycle state
 * @param title human-readable name
 * @param workspace workspace root
 * @param taskId task the worker is working on
 * @param lastMessage most recent progress summary, or {@code null}
 * @param startedAt creation time
 * @param updatedAt last state change
 * @since 0.1.17
 */
public record WorkerSnapshot(
        String workerId,
        WorkerKind kind,
        WorkerState state,
        String title,
        Path workspace,
        String taskId,
        String lastMessage,
        Instant startedAt,
        Instant updatedAt) {
}

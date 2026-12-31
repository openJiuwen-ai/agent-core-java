/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;

/**
 * Control-layer spawn response shape.
 *
 * <p>Mirrors {@code SpawnResult} in {@code openjiuwen/harness/subagent_runtime/models.py}.</p>
 *
 * @param subagentId created instance id
 * @param taskId task id assigned to the first turn
 * @param status status right after the first op was queued, i.e. {@code PENDING_INIT} or
 *        {@code RUNNING}
 * @since 0.1.19
 */
public record SpawnResult(String subagentId, String taskId, SubagentStatus status) {
}

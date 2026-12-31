/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

/**
 * Queued user input that starts one subagent turn.
 *
 * <p>Mirrors {@code UserInputOp} in {@code openjiuwen/harness/subagent_runtime/models.py}.</p>
 *
 * @param query user query for this turn
 * @param taskId opaque task identifier correlating the turn with its status events
 * @since 0.1.19
 */
public record UserInputOp(String query, String taskId) implements SubagentOp {
}

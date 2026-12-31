/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

/**
 * An operation queued for one subagent instance's serial worker.
 *
 * <p>Mirrors Python's {@code SubagentOp = Union[UserInputOp, ShutdownOp]} in
 * {@code openjiuwen/harness/subagent_runtime/models.py}. Sealing the hierarchy lets the worker
 * branch exhaustively on the op kind.</p>
 *
 * @since 0.1.19
 */
public sealed interface SubagentOp permits UserInputOp, ShutdownOp {
}

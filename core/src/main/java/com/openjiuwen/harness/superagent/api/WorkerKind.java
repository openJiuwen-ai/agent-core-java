/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

/**
 * Execution shape of a worker.
 *
 * @since 0.1.17
 */
public enum WorkerKind {
    /** A single agent with its own session and tools. */
    SOLO_AGENT,
    /** A team runtime; team members stay invisible to the master. */
    AGENT_TEAM
}

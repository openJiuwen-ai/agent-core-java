/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.status;

/**
 * Lifecycle status kinds of a subagent instance.
 *
 * <p>Mirrors {@code SubagentStatusKind} in {@code openjiuwen/harness/subagent_runtime/models.py}.</p>
 *
 * @since 0.1.19
 */
public enum SubagentStatusKind {

    PENDING_INIT("pending_init"),
    RUNNING("running"),
    COMPLETED("completed"),
    INTERRUPTED("interrupted"),
    ERRORED("errored"),
    CLOSED("closed"),
    NOT_FOUND("not_found");

    private final String wireName;

    SubagentStatusKind(String wireName) {
        this.wireName = wireName;
    }

    /**
     * Returns the lowercase name used in stream events and tool payloads.
     *
     * @return wire name of this kind
     */
    public String wireName() {
        return wireName;
    }
}

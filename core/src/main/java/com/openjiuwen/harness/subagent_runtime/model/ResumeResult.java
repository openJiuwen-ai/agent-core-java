/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;

/**
 * Control-layer resume response shape.
 *
 * @param status status the resumed instance exposes, or the idle status returned when the instance
 *        was already live
 * @param restored {@code true} when this call rebuilt the instance from the checkpointer
 * @param message additional detail for the already-live case, {@code null} otherwise
 * @since 0.1.19
 */
public record ResumeResult(SubagentStatus status, boolean restored, String message) {

    /**
     * Creates a result without an informational message.
     *
     * @param status resulting status
     * @param restored whether the instance was rebuilt
     */
    public ResumeResult(SubagentStatus status, boolean restored) {
        this(status, restored, null);
    }
}

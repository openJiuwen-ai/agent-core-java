/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

/**
 * Inputs for constructing live subagent registry metadata.
 *
 * <p>Mirrors {@code SubagentMetadataBuildParams} in
 * {@code openjiuwen/harness/subagent_runtime/models.py}.</p>
 *
 * @param subagentId instance id
 * @param subagentType registered subagent type
 * @param taskId task the first turn will run, may be {@code null} after a resume
 * @param displayName display name shown to the parent
 * @param role role description, may be empty
 * @param taskDescription truncated task description, may be empty
 * @since 0.1.19
 */
public record SubagentMetadataBuildParams(String subagentId, String subagentType, String taskId,
        String displayName, String role, String taskDescription) {

    /**
     * Builds metadata stamped with a single pair of clock readings.
     *
     * <p>Creation and last-use share one {@code System.nanoTime()} sample so a freshly created
     * instance never sorts before an older one, and creation/update share one wall-clock sample so
     * {@code created_at} always equals {@code updated_at}.</p>
     *
     * @param parentSessionId owning parent session id
     * @return live registry metadata
     */
    public SubagentMetadata toMetadata(String parentSessionId) {
        long nowNanos = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        return new SubagentMetadata(subagentId, subagentType, displayName, role, parentSessionId,
                nowNanos, nowNanos, taskId, taskDescription, nowMs, nowMs);
    }
}

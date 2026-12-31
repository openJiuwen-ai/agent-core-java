/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

/**
 * Registry metadata for one live subagent instance.
 *
 * <p>Mirrors {@code SubagentMetadata} in
 * {@code openjiuwen/harness/subagent_runtime/models.py}. The fields are deliberately mutable: the
 * registry updates {@code lastUsedAtNanos} on every touch and the control layer advances
 * {@code currentTaskId} / {@code taskDescription} / {@code updatedAtMs} / {@code closedAtMs} as the
 * instance lifecycle moves.</p>
 *
 * @since 0.1.19
 */
public final class SubagentMetadata {

    private final String subagentId;
    private final String subagentType;
    private final String displayName;
    private final String role;
    private final String parentSessionId;
    private final long createdAtNanos;
    private long lastUsedAtNanos;
    private String currentTaskId;
    private String taskDescription;
    private final long createdAtMs;
    private long updatedAtMs;
    private Long closedAtMs;

    /**
     * Creates metadata for a live instance.
     *
     * @param subagentId instance id
     * @param subagentType registered subagent type
     * @param displayName display name shown to the parent
     * @param role role description, may be empty
     * @param parentSessionId owning parent session id
     * @param createdAtNanos creation time on the monotonic clock, used for {@code listLive} ordering
     * @param lastUsedAtNanos last-use time on the monotonic clock, used for LRU ordering
     * @param currentTaskId task currently associated with the instance, may be {@code null}
     * @param taskDescription truncated task description, may be empty
     * @param createdAtMs creation wall-clock time in milliseconds
     * @param updatedAtMs last wall-clock update in milliseconds
     */
    public SubagentMetadata(String subagentId, String subagentType, String displayName, String role,
            String parentSessionId, long createdAtNanos, long lastUsedAtNanos, String currentTaskId,
            String taskDescription, long createdAtMs, long updatedAtMs) {
        this.subagentId = subagentId == null ? "" : subagentId;
        this.subagentType = subagentType == null ? "" : subagentType;
        this.displayName = displayName == null ? "" : displayName;
        this.role = role == null ? "" : role;
        this.parentSessionId = parentSessionId == null ? "" : parentSessionId;
        this.createdAtNanos = createdAtNanos;
        this.lastUsedAtNanos = lastUsedAtNanos;
        this.currentTaskId = currentTaskId;
        this.taskDescription = taskDescription == null ? "" : taskDescription;
        this.createdAtMs = createdAtMs;
        this.updatedAtMs = updatedAtMs;
    }

    public String getSubagentId() {
        return subagentId;
    }

    public String getSubagentType() {
        return subagentType;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getRole() {
        return role;
    }

    public String getParentSessionId() {
        return parentSessionId;
    }

    public long getCreatedAtNanos() {
        return createdAtNanos;
    }

    public long getLastUsedAtNanos() {
        return lastUsedAtNanos;
    }

    public void setLastUsedAtNanos(long value) {
        this.lastUsedAtNanos = value;
    }

    public String getCurrentTaskId() {
        return currentTaskId;
    }

    public void setCurrentTaskId(String value) {
        this.currentTaskId = value;
    }

    public String getTaskDescription() {
        return taskDescription;
    }

    public void setTaskDescription(String value) {
        this.taskDescription = value == null ? "" : value;
    }

    public long getCreatedAtMs() {
        return createdAtMs;
    }

    public long getUpdatedAtMs() {
        return updatedAtMs;
    }

    public void setUpdatedAtMs(long value) {
        this.updatedAtMs = value;
    }

    public Long getClosedAtMs() {
        return closedAtMs;
    }

    public void setClosedAtMs(Long value) {
        this.closedAtMs = value;
    }

    @Override
    public String toString() {
        return "SubagentMetadata{subagentId='" + subagentId + "', subagentType='" + subagentType
                + "', displayName='" + displayName + "'}";
    }
}

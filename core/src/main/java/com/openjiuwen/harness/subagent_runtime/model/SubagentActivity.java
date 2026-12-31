/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One subagent activity milestone for the parent-session activity stream.
 *
 * <p>Mirrors {@code SubagentActivity} in
 * {@code openjiuwen/harness/subagent_runtime/models.py}. Optional fields are omitted from the map
 * when absent, so a bucket written here reads back identically in Python.</p>
 *
 * @since 0.1.19
 */
public final class SubagentActivity {

    /** Activity kinds that are persisted into the parent session bucket. */
    public static final Set<String> PERSISTABLE_KINDS = Set.of("tool_call", "tool_result", "error");

    private final String subagentId;
    private final String taskId;
    private final int seq;
    private final String kind;
    private final String summary;
    private final String toolName;
    private final String toolCallId;
    private final Boolean ok;
    private final double atMs;
    private final Integer dropped;
    private final int phaseId;
    private final List<Map<String, String>> todoSnapshot;

    private SubagentActivity(Builder builder) {
        this.subagentId = builder.subagentId;
        this.taskId = builder.taskId;
        this.seq = builder.seq;
        this.kind = builder.kind;
        this.summary = builder.summary;
        this.toolName = builder.toolName;
        this.toolCallId = builder.toolCallId;
        this.ok = builder.ok;
        this.atMs = builder.atMs;
        this.dropped = builder.dropped;
        this.phaseId = builder.phaseId;
        this.todoSnapshot = builder.todoSnapshot;
    }

    /**
     * Creates an activity builder.
     *
     * @return builder with every optional field unset
     */
    public static Builder builder() {
        return new Builder();
    }

    public String subagentId() {
        return subagentId;
    }

    public String taskId() {
        return taskId;
    }

    public int seq() {
        return seq;
    }

    public String kind() {
        return kind;
    }

    public String summary() {
        return summary;
    }

    public String toolName() {
        return toolName;
    }

    public String toolCallId() {
        return toolCallId;
    }

    public Boolean ok() {
        return ok;
    }

    public double atMs() {
        return atMs;
    }

    public Integer dropped() {
        return dropped;
    }

    public int phaseId() {
        return phaseId;
    }

    public List<Map<String, String>> todoSnapshot() {
        return todoSnapshot;
    }

    /**
     * Reports whether this activity is worth persisting into the parent session bucket.
     *
     * <p>Assistant thinking text is streamed live but never archived; only tool calls, tool results
     * and errors are written back into the checkpoint.</p>
     *
     * @return {@code true} for {@code tool_call}, {@code tool_result} and {@code error}
     */
    public boolean isPersistable() {
        return PERSISTABLE_KINDS.contains(kind);
    }

    /**
     * Returns a copy carrying a different sequence number.
     *
     * @param value new sequence number
     * @return copy with the new sequence number
     */
    public SubagentActivity withSeq(int value) {
        Builder builder = toBuilder();
        builder.seq = value;
        return new SubagentActivity(builder);
    }

    /**
     * Returns a copy carrying a different task id.
     *
     * @param value new task id
     * @return copy with the new task id
     */
    public SubagentActivity withTaskId(String value) {
        Builder builder = toBuilder();
        builder.taskId = value == null ? "" : value;
        return new SubagentActivity(builder);
    }

    /**
     * Serializes the activity for the parent session bucket.
     *
     * @return mutable map, omitting unset optional fields
     */
    public Map<String, Object> toMap() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subagent_id", subagentId);
        payload.put("task_id", taskId);
        payload.put("seq", seq);
        payload.put("kind", kind);
        payload.put("summary", summary);
        payload.put("at_ms", atMs);
        payload.put("phase_id", phaseId);
        if (toolName != null) {
            payload.put("tool_name", toolName);
        }
        if (toolCallId != null) {
            payload.put("tool_call_id", toolCallId);
        }
        if (ok != null) {
            payload.put("ok", ok);
        }
        if (dropped != null) {
            payload.put("dropped", dropped);
        }
        if (todoSnapshot != null) {
            payload.put("todo_snapshot", todoSnapshot);
        }
        return payload;
    }

    /**
     * Reads an activity back from the parent session bucket.
     *
     * @param raw raw map, may be {@code null}
     * @return parsed activity, never {@code null}
     */
    public static SubagentActivity fromMap(Map<String, Object> raw) {
        Map<String, Object> source = raw == null ? Map.of() : raw;
        Builder builder = builder()
                .subagentId(SubagentRecord.stringValue(source.get("subagent_id")))
                .taskId(SubagentRecord.stringValue(source.get("task_id")))
                .seq((int) SubagentRecord.doubleValue(source.get("seq"), 0.0d))
                .kind(SubagentRecord.stringValue(source.get("kind")))
                .summary(SubagentRecord.stringValue(source.get("summary")))
                .atMs(SubagentRecord.doubleValue(source.get("at_ms"), 0.0d))
                .phaseId((int) SubagentRecord.doubleValue(source.get("phase_id"), 0.0d));
        Object okRaw = source.get("ok");
        if (okRaw instanceof Boolean flag) {
            builder.ok(flag);
        }
        Double droppedRaw = SubagentRecord.optionalDouble(source.get("dropped"));
        if (droppedRaw != null) {
            builder.dropped(droppedRaw.intValue());
        }
        builder.toolName(SubagentRecord.optionalString(source.get("tool_name")));
        builder.toolCallId(SubagentRecord.optionalString(source.get("tool_call_id")));
        builder.todoSnapshot(todoSnapshotOf(source.get("todo_snapshot")));
        return builder.build();
    }

    private static List<Map<String, String>> todoSnapshotOf(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return null;
        }
        List<Map<String, String>> snapshot = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, String> entry = new LinkedHashMap<>();
            for (Map.Entry<?, ?> pair : map.entrySet()) {
                entry.put(String.valueOf(pair.getKey()),
                        pair.getValue() == null ? "" : String.valueOf(pair.getValue()));
            }
            snapshot.add(entry);
        }
        return snapshot;
    }

    private Builder toBuilder() {
        Builder builder = new Builder();
        builder.subagentId = subagentId;
        builder.taskId = taskId;
        builder.seq = seq;
        builder.kind = kind;
        builder.summary = summary;
        builder.toolName = toolName;
        builder.toolCallId = toolCallId;
        builder.ok = ok;
        builder.atMs = atMs;
        builder.dropped = dropped;
        builder.phaseId = phaseId;
        builder.todoSnapshot = todoSnapshot;
        return builder;
    }

    @Override
    public String toString() {
        return "SubagentActivity{subagentId='" + subagentId + "', seq=" + seq + ", kind='" + kind
                + "', summary='" + summary + "'}";
    }

    /**
     * Builder for {@link SubagentActivity}.
     */
    public static final class Builder {
        private String subagentId = "";
        private String taskId = "";
        private int seq;
        private String kind = "";
        private String summary = "";
        private String toolName;
        private String toolCallId;
        private Boolean ok;
        private double atMs;
        private Integer dropped;
        private int phaseId;
        private List<Map<String, String>> todoSnapshot;

        private Builder() {
        }

        public Builder subagentId(String value) {
            this.subagentId = value == null ? "" : value;
            return this;
        }

        public Builder taskId(String value) {
            this.taskId = value == null ? "" : value;
            return this;
        }

        public Builder seq(int value) {
            this.seq = value;
            return this;
        }

        public Builder kind(String value) {
            this.kind = value == null ? "" : value;
            return this;
        }

        public Builder summary(String value) {
            this.summary = value == null ? "" : value;
            return this;
        }

        public Builder toolName(String value) {
            this.toolName = value;
            return this;
        }

        public Builder toolCallId(String value) {
            this.toolCallId = value;
            return this;
        }

        public Builder ok(Boolean value) {
            this.ok = value;
            return this;
        }

        public Builder atMs(double value) {
            this.atMs = value;
            return this;
        }

        public Builder dropped(Integer value) {
            this.dropped = value;
            return this;
        }

        public Builder phaseId(int value) {
            this.phaseId = value;
            return this;
        }

        public Builder todoSnapshot(List<Map<String, String>> value) {
            this.todoSnapshot = value;
            return this;
        }

        /**
         * Builds the activity.
         *
         * @return immutable activity
         */
        public SubagentActivity build() {
            return new SubagentActivity(this);
        }
    }
}

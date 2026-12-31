/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Full-fidelity subagent transcript event for durable history.
 *
 * <p>Mirrors {@code SubagentMessage} in {@code openjiuwen/harness/subagent_runtime/models.py}. The
 * transcript is emitted live to the parent stream and is not persisted into the session bucket, so
 * this model only carries the wire shape.</p>
 *
 * @since 0.1.19
 */
public final class SubagentMessage {

    private final String subagentId;
    private final String parentSessionId;
    private final String taskId;
    private final int seq;
    private final String role;
    private final String eventType;
    private final String content;
    private final String reasoningContent;
    private final String toolName;
    private final String toolCallId;
    private final Boolean success;
    private final Map<String, Object> extra;
    private final double atMs;
    private final int phaseId;

    private SubagentMessage(Builder builder) {
        this.subagentId = builder.subagentId;
        this.parentSessionId = builder.parentSessionId;
        this.taskId = builder.taskId;
        this.seq = builder.seq;
        this.role = builder.role;
        this.eventType = builder.eventType;
        this.content = builder.content;
        this.reasoningContent = builder.reasoningContent;
        this.toolName = builder.toolName;
        this.toolCallId = builder.toolCallId;
        this.success = builder.success;
        this.extra = builder.extra;
        this.atMs = builder.atMs;
        this.phaseId = builder.phaseId;
    }

    /**
     * Creates a message builder.
     *
     * @return builder with {@code role=assistant} and every optional field unset
     */
    public static Builder builder() {
        return new Builder();
    }

    public String subagentId() {
        return subagentId;
    }

    public String parentSessionId() {
        return parentSessionId;
    }

    public String taskId() {
        return taskId;
    }

    public int seq() {
        return seq;
    }

    public String role() {
        return role;
    }

    public String eventType() {
        return eventType;
    }

    public String content() {
        return content;
    }

    public String reasoningContent() {
        return reasoningContent;
    }

    public String toolName() {
        return toolName;
    }

    public String toolCallId() {
        return toolCallId;
    }

    public Boolean success() {
        return success;
    }

    public Map<String, Object> extra() {
        return extra;
    }

    public double atMs() {
        return atMs;
    }

    public int phaseId() {
        return phaseId;
    }

    /**
     * Serializes the message into the parent-stream payload shape.
     *
     * @return mutable map, omitting unset optional fields
     */
    public Map<String, Object> toMap() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subagent_id", subagentId);
        payload.put("parent_session_id", parentSessionId);
        payload.put("task_id", taskId);
        payload.put("seq", seq);
        payload.put("role", role);
        payload.put("event_type", eventType);
        payload.put("content", content);
        payload.put("at_ms", atMs);
        payload.put("phase_id", phaseId);
        if (reasoningContent != null && !reasoningContent.isEmpty()) {
            payload.put("reasoning_content", reasoningContent);
        }
        if (toolName != null) {
            payload.put("tool_name", toolName);
        }
        if (toolCallId != null) {
            payload.put("tool_call_id", toolCallId);
        }
        if (success != null) {
            payload.put("success", success);
        }
        if (extra != null && !extra.isEmpty()) {
            payload.put("extra", extra);
        }
        return payload;
    }

    /**
     * Reads a message back from a serialized payload.
     *
     * @param raw raw map, may be {@code null}
     * @return parsed message, never {@code null}
     */
    public static SubagentMessage fromMap(Map<String, Object> raw) {
        Map<String, Object> source = raw == null ? Map.of() : raw;
        Builder builder = builder()
                .subagentId(SubagentRecord.stringValue(source.get("subagent_id")))
                .parentSessionId(SubagentRecord.stringValue(source.get("parent_session_id")))
                .taskId(SubagentRecord.stringValue(source.get("task_id")))
                .seq((int) SubagentRecord.doubleValue(source.get("seq"), 0.0d))
                .eventType(SubagentRecord.stringValue(source.get("event_type")))
                .content(SubagentRecord.stringValue(source.get("content")))
                .reasoningContent(SubagentRecord.optionalString(source.get("reasoning_content")))
                .toolName(SubagentRecord.optionalString(source.get("tool_name")))
                .toolCallId(SubagentRecord.optionalString(source.get("tool_call_id")))
                .atMs(SubagentRecord.doubleValue(source.get("at_ms"), 0.0d))
                .phaseId((int) SubagentRecord.doubleValue(source.get("phase_id"), 0.0d));
        Object roleRaw = source.get("role");
        builder.role(roleRaw == null || String.valueOf(roleRaw).isBlank()
                ? "assistant" : String.valueOf(roleRaw));
        Object successRaw = source.get("success");
        if (successRaw instanceof Boolean flag) {
            builder.success(flag);
        }
        Object extraRaw = source.get("extra");
        if (extraRaw instanceof Map<?, ?> map) {
            Map<String, Object> extra = new LinkedHashMap<>();
            for (Map.Entry<?, ?> pair : map.entrySet()) {
                extra.put(String.valueOf(pair.getKey()), pair.getValue());
            }
            builder.extra(extra);
        }
        return builder.build();
    }

    @Override
    public String toString() {
        return "SubagentMessage{subagentId='" + subagentId + "', seq=" + seq + ", eventType='"
                + eventType + "'}";
    }

    /**
     * Builder for {@link SubagentMessage}.
     */
    public static final class Builder {
        private String subagentId = "";
        private String parentSessionId = "";
        private String taskId = "";
        private int seq;
        private String role = "assistant";
        private String eventType = "";
        private String content = "";
        private String reasoningContent;
        private String toolName;
        private String toolCallId;
        private Boolean success;
        private Map<String, Object> extra;
        private double atMs;
        private int phaseId;

        private Builder() {
        }

        public Builder subagentId(String value) {
            this.subagentId = value == null ? "" : value;
            return this;
        }

        public Builder parentSessionId(String value) {
            this.parentSessionId = value == null ? "" : value;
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

        public Builder role(String value) {
            this.role = value == null || value.isBlank() ? "assistant" : value;
            return this;
        }

        public Builder eventType(String value) {
            this.eventType = value == null ? "" : value;
            return this;
        }

        public Builder content(String value) {
            this.content = value == null ? "" : value;
            return this;
        }

        public Builder reasoningContent(String value) {
            this.reasoningContent = value;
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

        public Builder success(Boolean value) {
            this.success = value;
            return this;
        }

        public Builder extra(Map<String, Object> value) {
            this.extra = value;
            return this;
        }

        public Builder atMs(double value) {
            this.atMs = value;
            return this;
        }

        public Builder phaseId(int value) {
            this.phaseId = value;
            return this;
        }

        /**
         * Builds the message.
         *
         * @return immutable message
         */
        public SubagentMessage build() {
            return new SubagentMessage(this);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persistable record for one subagent under a parent session.
 *
 * <p>Mirrors {@code SubagentRecord} in {@code openjiuwen/harness/subagent_runtime/models.py}.
 * Timestamps are {@code double} milliseconds to match Python's {@code time.time() * 1000}, so a
 * bucket written by either language reads back identically.</p>
 *
 * @param subagentId instance id
 * @param subagentType registered subagent type
 * @param displayName display name shown to the parent
 * @param role role description
 * @param taskDescription truncated task description
 * @param createdAtMs creation wall-clock time
 * @param updatedAtMs last wall-clock update
 * @param closedAtMs close time, {@code null} while the instance is live
 * @param closedReason close reason, {@code null} while live
 * @since 0.1.19
 */
public record SubagentRecord(String subagentId, String subagentType, String displayName, String role,
        String taskDescription, double createdAtMs, double updatedAtMs, Double closedAtMs, String closedReason) {

    /**
     * Reports whether the record marks a closed instance.
     *
     * @return {@code true} when {@code closedAtMs} is set
     */
    public boolean isClosed() {
        return closedAtMs != null;
    }

    /**
     * Serializes the record for the parent session bucket.
     *
     * @return mutable map with every field, {@code null} values preserved
     */
    public Map<String, Object> toMap() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subagent_id", subagentId);
        payload.put("subagent_type", subagentType);
        payload.put("display_name", displayName);
        payload.put("role", role);
        payload.put("task_description", taskDescription);
        payload.put("created_at_ms", createdAtMs);
        payload.put("updated_at_ms", updatedAtMs);
        payload.put("closed_at_ms", closedAtMs);
        payload.put("closed_reason", closedReason);
        return payload;
    }

    /**
     * Reads a record back from the parent session bucket, tolerating missing or mistyped fields.
     *
     * @param raw raw map, may be {@code null}
     * @return parsed record, never {@code null}
     */
    public static SubagentRecord fromMap(Map<String, Object> raw) {
        Map<String, Object> source = raw == null ? Map.of() : raw;
        return new SubagentRecord(
                stringValue(source.get("subagent_id")),
                stringValue(source.get("subagent_type")),
                stringValue(source.get("display_name")),
                stringValue(source.get("role")),
                stringValue(source.get("task_description")),
                doubleValue(source.get("created_at_ms"), 0.0d),
                doubleValue(source.get("updated_at_ms"), 0.0d),
                optionalDouble(source.get("closed_at_ms")),
                optionalString(source.get("closed_reason"))
        );
    }

    static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    static double doubleValue(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Double.parseDouble(text.strip());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    static Double optionalDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Double.parseDouble(text.strip());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    static String optionalString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }
}

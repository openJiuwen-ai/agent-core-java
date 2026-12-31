/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One subagent turn: the parent prompt and the final answer.
 *
 * <p>Mirrors {@code SubagentTurn} in {@code openjiuwen/harness/subagent_runtime/models.py}. The
 * optional {@code outputFile} is omitted from the map when absent so persisted buckets keep the
 * exact Python shape.</p>
 *
 * @param subagentId instance id
 * @param taskId task id of this turn
 * @param seq monotonic per-instance sequence number
 * @param prompt truncated prompt the parent sent
 * @param answer final answer, {@code null} unless the turn completed
 * @param closedReason one of {@code completed}/{@code cancelled}/{@code failed}, {@code null} otherwise
 * @param createdAtMs creation wall-clock time
 * @param outputFile output file path when the answer was written to disk
 * @since 0.1.19
 */
public record SubagentTurn(String subagentId, String taskId, int seq, String prompt, String answer,
        String closedReason, double createdAtMs, String outputFile) {

    /**
     * Serializes the turn for the parent session bucket.
     *
     * @return mutable map, omitting {@code output_file} when it is absent
     */
    public Map<String, Object> toMap() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subagent_id", subagentId);
        payload.put("task_id", taskId);
        payload.put("seq", seq);
        payload.put("prompt", prompt);
        payload.put("answer", answer);
        payload.put("closed_reason", closedReason);
        payload.put("created_at_ms", createdAtMs);
        if (outputFile != null) {
            payload.put("output_file", outputFile);
        }
        return payload;
    }

    /**
     * Reads a turn back from the parent session bucket.
     *
     * @param raw raw map, may be {@code null}
     * @return parsed turn, never {@code null}
     */
    public static SubagentTurn fromMap(Map<String, Object> raw) {
        Map<String, Object> source = raw == null ? Map.of() : raw;
        return new SubagentTurn(
                SubagentRecord.stringValue(source.get("subagent_id")),
                SubagentRecord.stringValue(source.get("task_id")),
                (int) SubagentRecord.doubleValue(source.get("seq"), 0.0d),
                SubagentRecord.stringValue(source.get("prompt")),
                SubagentRecord.optionalString(source.get("answer")),
                SubagentRecord.optionalString(source.get("closed_reason")),
                SubagentRecord.doubleValue(source.get("created_at_ms"), 0.0d),
                SubagentRecord.optionalString(source.get("output_file"))
        );
    }
}

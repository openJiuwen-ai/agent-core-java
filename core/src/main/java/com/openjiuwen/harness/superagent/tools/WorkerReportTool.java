/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.worker.WorkerEventSink;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * The only outbound tool a worker owns.
 *
 * <p>Reports status to the runtime; it never writes to a channel.</p>
 *
 * @since 0.1.17
 */
public final class WorkerReportTool extends AbstractHarnessTool {
    /**
     * Stable identifier of the worker report tool.
     */
    public static final String TOOL_ID = "superagent_worker_report";

    /**
     * Stable display name of the worker report tool.
     */
    public static final String TOOL_NAME = "worker_report";

    private final String workerId;
    private final String taskId;
    private final Consumer<WorkerEventSink.WorkerResult> reporter;

    public WorkerReportTool(String workerId, Consumer<WorkerEventSink.WorkerResult> reporter) {
        this(workerId, null, reporter);
    }

    /**
     * Create a report tool bound to a task.
     *
     * @param workerId worker identifier
     * @param taskId task identifier, or {@code null}
     * @param reporter result consumer
     */
    public WorkerReportTool(String workerId, String taskId,
                            Consumer<WorkerEventSink.WorkerResult> reporter) {
        super(reportCard());
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        this.workerId = workerId;
        this.taskId = taskId;
        this.reporter = Objects.requireNonNull(reporter, "reporter must not be null");
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        String summary = inputs == null ? "" : String.valueOf(inputs.getOrDefault("summary", ""));
        List<String> artifacts = strings(inputs == null ? null : inputs.get("artifacts"));
        WorkerState state = parseState(inputs == null ? null : inputs.get("status"));
        reporter.accept(new WorkerEventSink.WorkerResult(workerId, state, summary, artifacts,
                Instant.now(), taskId));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reported", true);
        payload.put("state", state.name());
        return ToolOutput.success(payload);
    }

    private static WorkerState parseState(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return WorkerState.RUNNING;
        }
        try {
            return WorkerState.valueOf(String.valueOf(value).strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException error) {
            return WorkerState.RUNNING;
        }
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(String.valueOf(item));
        }
        return out;
    }

    private static ToolCard reportCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("summary", Map.of("type", "string", "description", "Progress or result summary."));
        properties.put("status", Map.of("type", "string", "description", "RUNNING, COMPLETED, FAILED."));
        Map<String, Object> artifacts = new LinkedHashMap<>();
        artifacts.put("type", "array");
        artifacts.put("items", Map.of("type", "string"));
        artifacts.put("description", "Produced artifacts.");
        properties.put("artifacts", artifacts);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("summary"));
        return ToolCard.builder()
                .id(TOOL_ID)
                .name(TOOL_NAME)
                .description("Report progress or the final result to the master.")
                .inputParams(schema)
                .build();
    }
}

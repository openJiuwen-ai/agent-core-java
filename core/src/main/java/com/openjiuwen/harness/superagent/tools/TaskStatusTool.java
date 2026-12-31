/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncJobSnapshot;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncOutcome;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reports the state of a background command.
 *
 * @since 0.1.17
 */
public final class TaskStatusTool extends AbstractHarnessTool {
    /** Stable tool card identifier. */
    public static final String TOOL_ID = "superagent_task_status";

    /** Stable tool card name. */
    public static final String TOOL_NAME = "task_status";

    private final AsyncProcessRegistry registry;

    public TaskStatusTool(AsyncProcessRegistry registry) {
        super(statusCard());
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        Object handle = inputs == null ? null : inputs.get("handle_id");
        if (handle == null || String.valueOf(handle).isBlank()) {
            return ToolOutput.failure("task_status: handle_id must not be blank");
        }
        String handleId = String.valueOf(handle).strip();
        AsyncOutcome completed = registry.completedOutcome(handleId).orElse(null);
        if (completed != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("handle_id", completed.handleId());
            payload.put("status", completed.status().name().toLowerCase(java.util.Locale.ROOT));
            payload.put("exit_code", completed.exitCode());
            payload.put("duration_ms", completed.durationMillis());
            return ToolOutput.success(payload);
        }
        AsyncJobSnapshot running = registry.runningSnapshot(handleId).orElse(null);
        if (running != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("handle_id", running.handleId());
            payload.put("status", "running");
            payload.put("cancelled", running.isCancelled());
            return ToolOutput.success(payload);
        }
        return ToolOutput.failure("task_status: unknown handle " + handleId);
    }

    private static ToolCard statusCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("handle_id", Map.of("type", "string", "description", "Handle returned by exec."));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("handle_id"));
        return ToolCard.builder()
                .id(TOOL_ID)
                .name(TOOL_NAME)
                .description("Report the state of a background command.")
                .inputParams(schema)
                .build();
    }
}

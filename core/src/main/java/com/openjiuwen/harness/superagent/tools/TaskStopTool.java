/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Cancels a background command.
 *
 * @since 0.1.17
 */
public final class TaskStopTool extends AbstractHarnessTool {
    /** Stable tool id; also used in event payloads. */
    public static final String TOOL_ID = "superagent_task_stop";

    /** Stable tool name exposed to the model. */
    public static final String TOOL_NAME = "task_stop";

    private final AsyncProcessRegistry registry;

    public TaskStopTool(AsyncProcessRegistry registry) {
        super(stopCard());
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        Object handle = inputs == null ? null : inputs.get("handle_id");
        if (handle == null || String.valueOf(handle).isBlank()) {
            return ToolOutput.failure("task_stop: handle_id must not be blank");
        }
        boolean isCancelled = registry.cancel(String.valueOf(handle).strip());
        return ToolOutput.success(Map.of("cancelled", isCancelled));
    }

    private static ToolCard stopCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("handle_id", Map.of("type", "string", "description", "Handle returned by exec."));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("handle_id"));
        return ToolCard.builder()
                .id(TOOL_ID)
                .name(TOOL_NAME)
                .description("Stop a running background command.")
                .inputParams(schema)
                .build();
    }
}

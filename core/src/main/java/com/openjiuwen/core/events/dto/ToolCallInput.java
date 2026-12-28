/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Map;
import java.util.Objects;

/**
 * Input payload for {@code tool.call}.
 *
 * @param toolName  name of the tool being invoked
 * @param arguments invocation arguments keyed by parameter name
 * @param callId    correlation id shared with the surrounding turn
 */
public record ToolCallInput(String toolName, Map<String, Object> arguments, String callId) {

    public ToolCallInput {
        Objects.requireNonNull(toolName, "toolName");
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
        Objects.requireNonNull(callId, "callId");
    }

    /**
     * Returns an argument by name.
     *
     * @param name the argument name
     * @return the argument value, or {@code null} when absent
     */
    public Object argument(String name) {
        return arguments.get(name);
    }
}

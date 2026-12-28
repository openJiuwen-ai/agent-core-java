/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Map;
import java.util.Objects;

/**
 * Input payload for {@code tool.check}.
 *
 * @param toolName  name of the tool being checked
 * @param arguments the arguments that would be passed to the tool
 * @param callId    correlation id shared with the surrounding turn
 */
public record ToolCheckInput(String toolName, Map<String, Object> arguments, String callId) {

    public ToolCheckInput {
        Objects.requireNonNull(toolName, "toolName");
        arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
    }
}

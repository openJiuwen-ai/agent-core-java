/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Objects;

/**
 * Input payload for {@code mcp.call}.
 *
 * @param serverName the MCP server exposing the tool
 * @param toolName   the tool name within that server
 * @param arguments  invocation arguments
 */
public record McpCallInput(String serverName, String toolName, java.util.Map<String, Object> arguments) {

    public McpCallInput {
        Objects.requireNonNull(serverName, "serverName");
        Objects.requireNonNull(toolName, "toolName");
        arguments = arguments == null ? java.util.Map.of() : java.util.Map.copyOf(arguments);
    }
}

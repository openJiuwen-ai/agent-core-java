/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.List;
import java.util.Objects;

/**
 * Input payload for {@code tool.register}.
 *
 * @param toolName    name the tool will be published under
 * @param description human-readable description used for tool selection
 * @param parameters  parameter schema names, in declaration order
 */
public record ToolRegisterInput(String toolName, String description, List<String> parameters) {

    public ToolRegisterInput {
        Objects.requireNonNull(toolName, "toolName");
        parameters = parameters == null ? List.of() : List.copyOf(parameters);
    }
}

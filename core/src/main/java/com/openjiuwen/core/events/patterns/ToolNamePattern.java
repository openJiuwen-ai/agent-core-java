/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.patterns;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCheckInput;

import java.util.Objects;

/**
 * Routes {@code tool.call} and {@code tool.check} events to a single named tool.
 *
 * @param toolName the tool name to match, for example {@code read_file}
 */
public record ToolNamePattern(String toolName) implements MatchPattern {

    public ToolNamePattern {
        Objects.requireNonNull(toolName, "toolName");
    }

    @Override
    public boolean matches(Event<?, ?> event) {
        Object input = event.input();
        if (input instanceof ToolCallInput call) {
            return toolName.equals(call.toolName());
        }
        if (input instanceof ToolCheckInput check) {
            return toolName.equals(check.toolName());
        }
        return false;
    }
}

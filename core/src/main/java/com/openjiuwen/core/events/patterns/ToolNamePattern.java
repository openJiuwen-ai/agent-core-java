package com.openjiuwen.core.events.patterns;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.dto.ToolCallInput;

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
        return event.input() instanceof ToolCallInput input && toolName.equals(input.toolName());
    }
}

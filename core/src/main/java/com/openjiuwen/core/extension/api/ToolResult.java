/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.api;

import java.util.Map;
import java.util.Objects;

/**
 * Result of a tool invocation.
 *
 * <p>Plugin developers build instances via the static factories {@link #ok} / {@link #error};
 * {@link Plugin#registerTool} translates these into the underlying {@code ToolCallOutput}.
 *
 * @param data  result data; business data on success, error detail on failure
 * @param isError whether this represents a failure rather than a result
 */
public record ToolResult(Map<String, Object> data, boolean isError) {

    public ToolResult {
        data = data == null ? Map.of() : Map.copyOf(data);
    }

    /**
     * Creates a success result.
     *
     * @param data business data
     * @return a non-error result
     */
    public static ToolResult ok(Map<String, Object> data) {
        return new ToolResult(data, false);
    }

    /**
     * Creates an error result.
     *
     * @param message error message
     * @return an error result whose data contains an {@code error} key
     */
    public static ToolResult error(String message) {
        Objects.requireNonNull(message, "message");
        return new ToolResult(Map.of("error", message), true);
    }
}

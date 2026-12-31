/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

/**
 * Output payload for {@code tool.call}.
 *
 * @param result  the tool result, typically a structured value or plain string
 * @param isError whether the tool reported a failure rather than a result
 */
public record ToolCallOutput(Object result, boolean isError) {

    /**
     * Convenience factory for a successful result.
     *
     * @param result the tool result
     * @return a non-error output
     */
    public static ToolCallOutput success(Object result) {
        return new ToolCallOutput(result, false);
    }

    /**
     * Convenience factory for a failure.
     *
     * @param result failure detail, usually a message
     * @return an error output
     */
    public static ToolCallOutput error(Object result) {
        return new ToolCallOutput(result, true);
    }
}

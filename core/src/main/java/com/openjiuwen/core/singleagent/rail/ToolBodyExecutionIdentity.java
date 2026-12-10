/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.rail;

/**
 * Execution identity delivered to a selected session-local tool body.
 * The body can record this value when it starts.
 *
 * @param invocationId identifier shared by the owning agent invocation
 * @param executionOrdinal ordinal reserved within the invocation
 * @param retryIndex retry index for this tool call
 * @param toolCallId identifier of the selected tool call
 * @param toolName name of the selected tool after rail rewrites
 */
public record ToolBodyExecutionIdentity(String invocationId, int executionOrdinal, int retryIndex,
                                        String toolCallId, String toolName) {
    /**
     * Key for the execution identity in a context-aware local tool's invocation arguments.
     */
    public static final String KWARG = "openjiuwen.tool.body.execution";
}

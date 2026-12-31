/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.agents;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds a model-visible tool-call pairing projection without changing persisted history.
 */
final class ExecutionScopedMessageHistory {
    private static final String PENDING_TOOL_RESULT = "Tool call is still pending; no result is available yet.";

    private ExecutionScopedMessageHistory() {
    }

    static List<BaseMessage> projectForModel(List<BaseMessage> messages) {
        Set<String> toolCallIds = new HashSet<>();
        Map<String, ToolMessage> toolResults = new HashMap<>();
        for (BaseMessage message : messages) {
            collectToolCallIds(message, toolCallIds);
            collectToolResult(message, toolResults);
        }
        if (toolCallIds.isEmpty()) {
            return messages;
        }

        List<BaseMessage> projected = new ArrayList<>(messages.size() + toolCallIds.size());
        for (BaseMessage message : messages) {
            if (message instanceof ToolMessage toolMessage && toolCallIds.contains(toolMessage.getToolCallId())) {
                continue;
            }
            projected.add(message);
            appendToolResults(projected, message, toolCallIds, toolResults);
        }
        return projected;
    }

    private static void collectToolCallIds(BaseMessage message, Set<String> toolCallIds) {
        if (!(message instanceof AssistantMessage assistantMessage) || assistantMessage.getToolCalls() == null) {
            return;
        }
        for (ToolCall toolCall : assistantMessage.getToolCalls()) {
            if (toolCall != null && toolCall.getId() != null) {
                toolCallIds.add(toolCall.getId());
            }
        }
    }

    private static void collectToolResult(BaseMessage message, Map<String, ToolMessage> toolResults) {
        if (message instanceof ToolMessage toolMessage && toolMessage.getToolCallId() != null) {
            toolResults.putIfAbsent(toolMessage.getToolCallId(), toolMessage);
        }
    }

    private static void appendToolResults(List<BaseMessage> projected, BaseMessage message, Set<String> toolCallIds,
                                          Map<String, ToolMessage> toolResults) {
        if (!(message instanceof AssistantMessage assistantMessage) || assistantMessage.getToolCalls() == null) {
            return;
        }
        for (ToolCall toolCall : assistantMessage.getToolCalls()) {
            if (toolCall == null || !toolCallIds.contains(toolCall.getId())) {
                continue;
            }
            ToolMessage result = toolResults.get(toolCall.getId());
            projected.add(result == null
                    ? new ToolMessage(PENDING_TOOL_RESULT, toolCall.getId(), toolCall.getName())
                    : result);
        }
    }
}

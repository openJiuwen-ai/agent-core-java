/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.agents;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.context.context.ContextUtils;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
        Map<String, List<ToolMessage>> toolResults = new HashMap<>();
        for (BaseMessage message : messages) {
            collectToolCallIds(message, toolCallIds);
            collectToolResult(message, toolResults);
        }
        if (toolCallIds.isEmpty()) {
            return messages;
        }

        Map<String, Deque<ToolMessage>> remainingResults = new HashMap<>();
        toolResults.forEach((id, results) -> remainingResults.put(id, new ArrayDeque<>(results)));
        List<BaseMessage> projected = new ArrayList<>(messages.size() + toolCallIds.size());
        for (BaseMessage message : messages) {
            if (message instanceof ToolMessage toolMessage && toolCallIds.contains(toolMessage.getToolCallId())) {
                continue;
            }
            projected.add(message);
            for (Object toolCall : ContextUtils.extractToolCalls(message)) {
                String id = ContextUtils.extractToolCallId(toolCall);
                if (id == null || !toolCallIds.contains(id)) {
                    continue;
                }
                Deque<ToolMessage> queue = remainingResults.get(id);
                ToolMessage result = queue == null ? null : queue.pollFirst();
                projected.add(result == null
                        ? new ToolMessage(PENDING_TOOL_RESULT, id,
                        ContextUtils.extractToolName(toolCall).orElse(null))
                        : result);
            }
        }
        return projected;
    }

    private static void collectToolCallIds(BaseMessage message, Set<String> toolCallIds) {
        toolCallIds.addAll(ContextUtils.extractToolCallIds(message));
    }

    private static void collectToolResult(BaseMessage message, Map<String, List<ToolMessage>> toolResults) {
        if (message instanceof ToolMessage toolMessage && toolMessage.getToolCallId() != null) {
            toolResults.computeIfAbsent(toolMessage.getToolCallId(), key -> new ArrayList<>()).add(toolMessage);
        }
    }
}

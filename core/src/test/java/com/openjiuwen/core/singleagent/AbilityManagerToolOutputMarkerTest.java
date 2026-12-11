/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Production marker coverage for the tool-output guard identification: the
 * local tool-execution collection point must mark its result message so the
 * guard pipeline can tell real tool output from framework reply texts. If
 * the marker write is removed or renamed, the guard silently passes
 * everything through — this test is the regression lock for that switch.
 */
class AbilityManagerToolOutputMarkerTest {

    /**
     * A successful local tool execution must return a tool message carrying
     * the tool-output marker. Uses the per-session tool binding so the
     * execution resolves the tool instance without the Runner resource
     * registry.
     */
    @Test
    void invokeTool_success_marksToolOutputOnResultMessage() {
        AbilityManager manager = new AbilityManager();
        ToolCard card = ToolCard.builder()
                .id("tool-echo-1")
                .name("echo")
                .description("echo tool")
                .build();
        LocalFunction tool = new LocalFunction(card, inputs -> "tool result text");
        manager.registerSessionTool("session-marker", tool);
        AgentSessionApi session = AgentSession.createAgentSession("session-marker", null, null);

        ToolCall toolCall = ToolCall.builder()
                .id("call_marker_1")
                .name("echo")
                .arguments("{}")
                .build();
        List<AbilityManager.ExecutionResult> results =
                manager.execute(null, List.of(toolCall), session, false, null, null);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).toolMessage()).isNotNull();
        assertThat(results.get(0).toolMessage().getMetadata())
                .containsEntry(BaseMessage.TOOL_OUTPUT_KEY, Boolean.TRUE);
        assertThat(results.get(0).toolMessage().getContent()).isEqualTo("tool result text");
    }
}

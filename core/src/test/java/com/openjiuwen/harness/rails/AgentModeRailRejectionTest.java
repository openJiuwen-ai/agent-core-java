/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager.ExecutionResult;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

class AgentModeRailRejectionTest {
    @Test
    void rejectedCallReturnsMatchingToolMessageWithoutResolvingTool() {
        ToolCall call = ToolCall.builder().id("spec1").name("lookup_refund_spec").arguments("{}").build();
        AgentCard card = AgentCard.builder().id("mode-rejection").name("reviewer").build();
        try (ReActAgent agent = new ReActAgent(card)) {
            agent.registerRail(new AgentModeRail()).toCompletableFuture().join();
            AgentCallbackContext context = new AgentCallbackContext(agent);
            context.getExtra().put("mode", "plan");

            List<ExecutionResult> results = agent.getAbilityManager().execute(context, call, false,
                    ignored -> fail("A denied tool must not be resolved"));

            assertThat(results).hasSize(1);
            ToolMessage message = results.get(0).toolMessage();
            assertThat(message).isNotNull();
            assertThat(message.getToolCallId()).isEqualTo(call.getId());
            assertThat(message.getName()).isEqualTo(call.getName());
            assertThat(message.getContentAsString()).containsIgnoringCase("denied");
        }
    }

    @Test
    void rejectionKeepsCommandDetailsOutOfModelFeedback() {
        String command = "git add internal-file.txt";
        ToolCall call = ToolCall.builder().id("git1").name("bash").build();
        CallbackContext context = new CallbackContext(null, Map.of("mode", "plan", "tool_call", call,
                "tool_name", call.getName(), "tool_args", Map.of("command", command)));

        new AgentModeRail().beforeToolCall(context);

        assertThat(context.getRejectionMessage()).contains(command);
        assertThat(context.get("tool_msg")).isInstanceOfSatisfying(ToolMessage.class,
                message -> assertThat(message.getContentAsString()).doesNotContain("internal-file.txt"));
    }

    @Test
    void rejectionPreservesExistingToolMessage() {
        ToolCall call = ToolCall.builder().id("todo1").name("todo_create").build();
        ToolMessage existing = new ToolMessage("Denied by policy", call.getId(), call.getName());
        CallbackContext context = new CallbackContext(null, Map.of("mode", "plan", "tool_call", call,
                "tool_name", call.getName(), "tool_msg", existing));

        new AgentModeRail().beforeToolCall(context);

        assertThat(context.isRejected()).isTrue();
        assertThat(context.get("tool_msg")).isSameAs(existing);
    }
}

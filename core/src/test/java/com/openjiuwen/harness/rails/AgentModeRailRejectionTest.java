/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager.ExecutionResult;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

class AgentModeRailRejectionTest {
    @ParameterizedTest
    @CsvSource({"plan,lookup_refund_spec", "normal,enter_plan_mode", "normal,exit_plan_mode"})
    void rejectedCallReturnsMatchingToolMessageWithoutResolvingTool(String mode, String name) {
        ToolCall call = ToolCall.builder().id("spec1").name(name).arguments("{}").build();

        ExecutionResult result = execute(call, mode);
        ToolMessage message = result.toolMessage();

        assertThat(message).isNotNull();
        assertThat(message.getToolCallId()).isEqualTo(call.getId());
        assertThat(message.getName()).isEqualTo(call.getName());
        assertThat(message.getContentAsString()).contains(name);
        assertThat(result.result()).isEqualTo(Map.of("error", message.getContentAsString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"enter_plan_mode", "exit_plan_mode"})
    void earlierSkipKeepsItsResultWithoutAddingModeRejection(String name) {
        ToolCall call = ToolCall.builder().id("skip1").name(name).arguments("{}").build();
        DeepAgentRail skip = new DeepAgentRail() {
            @Override
            public void beforeToolCall(CallbackContext ctx) {
                ctx.put("_skip_tool", true);
                ctx.put("tool_result", "handled by earlier rail");
            }
        };

        ExecutionResult result = execute(call, "normal", skip);

        assertThat(result.toolMessage()).isNull();
        assertThat(result.result()).isEqualTo("handled by earlier rail");
    }

    @Test
    void rejectionPreservesEarlierRailsToolMessage() {
        ToolCall call = ToolCall.builder().id("todo1").name("todo_create").arguments("{}").build();
        ToolMessage existing = new ToolMessage("Denied by policy", call.getId(), call.getName());
        DeepAgentRail policy = new DeepAgentRail() {
            @Override
            public void beforeToolCall(CallbackContext ctx) {
                ctx.put("tool_msg", existing);
            }
        };

        ExecutionResult result = execute(call, "plan", policy);

        assertThat(result.result()).asString().contains("hidden in plan mode");
        assertThat(result.toolMessage()).isSameAs(existing);
    }

    @Test
    void pendingApprovalDoesNotProduceModeRejection() {
        ToolCall call = ToolCall.builder().id("approval1").name("enter_plan_mode").arguments("{}").build();
        BaseInterruptRail approval = new BaseInterruptRail(List.of(call.getName()));

        ExecutionResult result = execute(call, "normal", approval);

        assertThat(result.result()).isInstanceOfSatisfying(ToolInterruptException.class,
                interrupt -> assertThat(interrupt.getToolCall()).contains(call));
        assertThat(result.toolMessage()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"bash,command,git add example.txt,Git write operations are blocked",
            "write_file,file_path,other.md,can only target the plan file"})
    void rejectionReturnsTheOriginalModeReason(String name, String arg, String value, String reason) {
        ToolCall call = ToolCall.builder().id("write1").name(name).build();
        CallbackContext context = new CallbackContext(null, Map.of("mode", "plan", "tool_call", call,
                "tool_name", name, "tool_args", Map.of(arg, value), "plan_file_path", "plan.md"));

        new AgentModeRail().beforeToolCall(context);

        assertThat(context.getRejectionMessage()).contains(reason);
        assertThat(context.get("tool_msg")).isInstanceOfSatisfying(ToolMessage.class,
                message -> assertThat(message.getContentAsString()).isEqualTo(context.getRejectionMessage()));
    }

    private static ExecutionResult execute(ToolCall call, String mode, AgentRail... earlierRails) {
        AgentCard card = AgentCard.builder().id("mode-rejection").name("reviewer").build();
        try (ReActAgent agent = new ReActAgent(card)) {
            AgentModeRail modeRail = new AgentModeRail();
            for (AgentRail rail : earlierRails) {
                rail.setPriority(modeRail.getPriority() + 1);
                agent.registerInstanceRail(rail).toCompletableFuture().join();
            }
            agent.registerInstanceRail(modeRail).toCompletableFuture().join();
            AgentCallbackContext context = new AgentCallbackContext(agent);
            context.getExtra().put("mode", mode);
            List<ExecutionResult> results = agent.getAbilityManager().execute(context, call, false,
                    ignored -> fail("A skipped tool must not be resolved"));
            assertThat(results).hasSize(1);
            return results.get(0);
        }
    }
}

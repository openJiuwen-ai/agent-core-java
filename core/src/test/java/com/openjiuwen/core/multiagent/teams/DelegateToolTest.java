/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.multiagent.teams;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.multiagent.runtime.TeamRuntime;
import com.openjiuwen.core.multiagent.teams.hierarchical_msgbus.DelegateTool;
import com.openjiuwen.core.multiagent.teams.hierarchical_tools.HierarchicalDelegateTool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DelegateToolTest {
    private final TeamRuntime runtime = new TeamRuntime("delegate-test");

    @Test
    void messageBusDelegatesTheAdvertisedMessageToReAct() throws Exception {
        String id = "delegate-msgbus-react";
        Tool tool = new DelegateTool(id, "", runtime, "supervisor", "delegate-test");
        assertReply(new AgentCard(id, id, ""), tool, Map.of("message", "summarize"), "summarize");
    }

    @Test
    void hierarchicalToolsDelegateTheAdvertisedMessageToReAct() throws Exception {
        AgentCard card = new AgentCard("delegate-tools-react", "worker", "");
        Tool tool = new HierarchicalDelegateTool(card.getId(), card, runtime, "supervisor", "delegate-test");
        assertReply(card, tool, Map.of("message", "translate"), "translate");
    }

    @Test
    void explicitQueryTakesPrecedence() throws Exception {
        String id = "delegate-explicit-query";
        Tool tool = new DelegateTool(id, "", runtime, "supervisor", "delegate-test");
        assertReply(new AgentCard(id, id, ""), tool, Map.of("message", "other", "query", "task"), "task");
    }

    @Test
    void otherAgentsReceiveTheOriginalMessageMap() throws Exception {
        String id = "delegate-custom-agent";
        BaseAgent child = mock(BaseAgent.class);
        when(child.invoke(any(), any(AgentSessionApi.class))).thenAnswer(call -> call.getArgument(0));
        Map<String, Object> inputs = Map.of("message", "task");
        try {
            runtime.registerAgent(new AgentCard(id, id, ""), () -> child);
            Tool tool = new DelegateTool(id, "", runtime, "supervisor", "delegate-test");
            assertThat(tool.invoke(inputs, Map.of())).isEqualTo(inputs);
        } finally {
            Runner.resourceMgr().removeAgent(id);
        }
    }

    private void assertReply(AgentCard card, Tool tool, Map<String, Object> inputs, String expected) throws Exception {
        Model model = mock(Model.class);
        when(model.invoke(anyList(), any(ModelInvokeOptions.class))).thenAnswer(call -> {
            List<BaseMessage> messages = call.getArgument(0);
            String text = messages.get(messages.size() - 1).getContentAsString();
            return CompletableFuture.completedFuture(new AssistantMessage(text));
        });
        try (ReActAgent child = new ReActAgent(card)) {
            child.configure(ReActAgentConfig.builder().maxIterations(2).build());
            child.setLlm(model);
            runtime.registerAgent(card, () -> child);
            Map<?, ?> result = (Map<?, ?>) tool.invoke(inputs, Map.of());
            assertThat(result.get("output")).isEqualTo(expected);
        } finally {
            Runner.resourceMgr().removeAgent(card.getId());
        }
    }
}

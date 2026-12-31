/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Production marker coverage for the tool-output guard identification: the
 * sub-agent and workflow execution collection points must mark their result
 * messages so the guard pipeline can tell real execution output from
 * framework reply texts. Companion to {@code AbilityManagerToolOutputMarkerTest}
 * (local tool execution); the three collection points together close the
 * six-source coverage of the tool-result guard.
 */
class AgentAndWorkflowToolOutputMarkerTest {

    /**
     * A successful agent-as-tool execution must return a tool message carrying
     * the tool-output marker. The stub agent is registered in the resource
     * manager and invoked through the real runner dispatch.
     */
    @Test
    void agentAsToolExecution_marksToolOutputOnResultMessage() {
        AbilityManager manager = new AbilityManager();
        AgentCard card = new AgentCard("agent-marker-1", "sub_agent_marker", "stub sub agent");
        BaseAgent stubAgent = new BaseAgent(card) {
            @Override
            public Object invoke(Object inputs, AgentSessionApi session) {
                return Map.of("output", "subagent result text");
            }

            @Override
            public BaseAgent configure(Object config) {
                return this;
            }
        };
        Runner.resourceMgr().addAgent(card, () -> stubAgent);
        manager.add(card);
        try {
            ToolCall toolCall = ToolCall.builder()
                    .id("call_agent_marker_1")
                    .name("sub_agent_marker")
                    .arguments("{}")
                    .build();
            List<AbilityManager.ExecutionResult> results =
                    manager.execute(null, List.of(toolCall), null, false, null, null);

            assertThat(results).hasSize(1);
            assertThat(results.get(0).toolMessage()).isNotNull();
            assertThat(results.get(0).toolMessage().getMetadata())
                    .containsEntry(BaseMessage.TOOL_OUTPUT_KEY, Boolean.TRUE);
            assertThat(results.get(0).toolMessage().getContent().toString())
                    .contains("subagent result text");
        } finally {
            Runner.resourceMgr().removeAgent(card.getId());
        }
    }

    /**
     * A successful workflow-as-tool execution must return a tool message
     * carrying the tool-output marker. The stub workflow returns a completed
     * output and is invoked through the real runner dispatch.
     */
    @Test
    void workflowAsToolExecution_marksToolOutputOnResultMessage() {
        AbilityManager manager = new AbilityManager();
        WorkflowCard card = new WorkflowCard("workflow-marker-1", "plan_flow_marker", "stub flow", "1");
        Workflow stubWorkflow = new Workflow(card) {
            @Override
            public WorkflowOutput invoke(Object inputs, Object session, ModelContext context) {
                return new WorkflowOutput(Map.of("output", "workflow result text"),
                        WorkflowExecutionState.COMPLETED);
            }
        };
        Runner.resourceMgr().addWorkflow(card, () -> stubWorkflow);
        manager.add(card);
        try {
            ToolCall toolCall = ToolCall.builder()
                    .id("call_workflow_marker_1")
                    .name("plan_flow_marker")
                    .arguments("{}")
                    .build();
            List<AbilityManager.ExecutionResult> results =
                    manager.execute(null, List.of(toolCall), null, false, null, null);

            assertThat(results).hasSize(1);
            assertThat(results.get(0).toolMessage()).isNotNull();
            assertThat(results.get(0).toolMessage().getMetadata())
                    .containsEntry(BaseMessage.TOOL_OUTPUT_KEY, Boolean.TRUE);
            assertThat(results.get(0).toolMessage().getContent().toString())
                    .contains("workflow result text");
        } finally {
            Runner.resourceMgr().removeWorkflow(card.getId());
        }
    }

    /**
     * Session-tool dispatch keeps precedence over agent registration: a tool
     * bound to the session resolves before the agents map, and its marker
     * behaviour is unchanged (already covered by the local-tool test class).
     * This case pins the dispatch order the marker assertions rely on.
     */
    @Test
    void sessionToolPrecedence_agentRegistrationNotConsulted() {
        AbilityManager manager = new AbilityManager();
        AgentCard agentCard = new AgentCard("agent-marker-2", "shared_name", "stub sub agent");
        manager.add(agentCard);
        ToolCard toolCard = ToolCard.builder()
                .id("tool-shared-1")
                .name("shared_name")
                .description("session bound tool")
                .build();
        LocalFunction tool = new LocalFunction(toolCard, inputs -> "session tool result text");
        manager.registerSessionTool("session-agent-marker", tool);
        AgentSessionApi session = AgentSession.createAgentSession("session-agent-marker", null, null);
        try {
            ToolCall toolCall = ToolCall.builder()
                    .id("call_shared_marker_1")
                    .name("shared_name")
                    .arguments("{}")
                    .build();
            List<AbilityManager.ExecutionResult> results =
                    manager.execute(null, List.of(toolCall), session, false, null, null);

            assertThat(results).hasSize(1);
            assertThat(results.get(0).toolMessage().getContent().toString())
                    .contains("session tool result text");
        } finally {
            manager.unregisterSessionTool("session-agent-marker");
        }
    }
}

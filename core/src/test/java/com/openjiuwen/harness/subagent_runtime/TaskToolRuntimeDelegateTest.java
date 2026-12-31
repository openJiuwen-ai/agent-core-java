/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.harness.tools.subagent.TaskTool;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the runtime delegation branch of {@link TaskTool}: when the parent enables the subagent
 * runtime on its config, the tool spawns through {@link SubagentControl} and keeps the historical
 * {@code {output, agent_id}} payload shape, and the default-disabled path stays on the legacy code.
 */
class TaskToolRuntimeDelegateTest {

    private static final String PARENT_SESSION_ID = "parent_session";

    // ---------------------------------------------------------------- fixtures

    private static AgentSessionApi parentSession() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(PARENT_SESSION_ID);
        return session;
    }

    private static Map<String, Object> runtimeInputs(String subagentType) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("subagent_type", subagentType);
        inputs.put("task_description", "run task");
        return inputs;
    }

    private static Map<String, Object> kwargs(AgentSessionApi session) {
        return Map.of("session", session);
    }

    private static TaskTool runtimeTaskTool(DeepAgent parent) {
        return new TaskTool(new ToolCard("task_tool_test", "task_tool", "test"), parent, "cn");
    }

    /**
     * Parent mock whose runtime flag is on and whose declared roster knows {@code explore_agent}.
     */
    private static DeepAgent runtimeParent() {
        DeepAgent parent = mock(DeepAgent.class);
        DeepAgentConfig config = mock(DeepAgentConfig.class);
        when(config.isEnableSubagentRuntime()).thenReturn(true);
        when(parent.deepConfig()).thenReturn(config);
        Map<String, Object> subagents = new LinkedHashMap<>();
        subagents.put("explore_agent", SubAgentConfig.builder()
                .agentCard(new AgentCard("explore_agent", "explore_agent", "explores"))
                .build());
        when(parent.getSubagents()).thenReturn(subagents);
        return parent;
    }

    private static SubagentControl controlReturning(String subagentId, SubagentStatus status, String result) {
        SubagentControl control = mock(SubagentControl.class);
        when(control.spawn(any(String.class), any(String.class), any(), any(), any()))
                .thenReturn(new SpawnResult(subagentId, "task1", SubagentStatus.pendingInit()));
        Map<String, SubagentStatus> statuses = new LinkedHashMap<>();
        statuses.put(subagentId, status);
        Map<String, String> results = result == null ? Map.of() : Map.of(subagentId, result);
        when(control.waitFor(List.of(subagentId), null))
                .thenReturn(new WaitResult(statuses, results, Map.of(), false));
        return control;
    }

    // ---------------------------------------------------------------- runtime delegation

    @Test
    @SuppressWarnings("unchecked")
    void runtimeModeSpawnsWaitsAndReturnsTheHistoricalPayload() throws Exception {
        DeepAgent parent = runtimeParent();
        AgentSessionApi session = parentSession();
        SubagentControl control = controlReturning("sid-1", SubagentStatus.completed("done"), "done");

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);

            Object result = runtimeTaskTool(parent).invoke(runtimeInputs("explore_agent"), kwargs(session));

            assertTrue(result instanceof ToolOutput);
            ToolOutput output = (ToolOutput) result;
            assertTrue(output.isSuccess(), String.valueOf(output.getError()));
            assertEquals(Map.of("output", "done", "agent_id", "sid-1"), output.getData());
            verify(control).spawn("explore_agent", "run task", null, null, null);
            verify(control).waitFor(List.of("sid-1"), null);
            verify(control).emitStatusUpdate("sid-1", session);
        }
    }

    @Test
    void runtimeModeResolvesTheTypeNameBeforeSpawning() throws Exception {
        DeepAgent parent = runtimeParent();
        AgentSessionApi session = parentSession();
        SubagentControl control = controlReturning("sid-1", SubagentStatus.completed("done"), "done");

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);

            runtimeTaskTool(parent).invoke(runtimeInputs("Explore Agent"), kwargs(session));

            verify(control).spawn("explore_agent", "run task", null, null, null);
        }
    }

    @Test
    void runtimeModeTurnsANonCompletedStatusIntoAFailure() throws Exception {
        DeepAgent parent = runtimeParent();
        AgentSessionApi session = parentSession();
        SubagentControl control = controlReturning("sid-1", SubagentStatus.errored("boom"), null);

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);

            Object result = runtimeTaskTool(parent).invoke(runtimeInputs("explore_agent"), kwargs(session));

            ToolOutput output = (ToolOutput) result;
            assertFalse(output.isSuccess());
            assertEquals("boom", output.getError());
        }
    }

    @Test
    void runtimeModeFallsBackToTheDefaultFailureMessageWhenStatusIsSilent() throws Exception {
        DeepAgent parent = runtimeParent();
        AgentSessionApi session = parentSession();
        SubagentControl control = controlReturning("sid-1", SubagentStatus.interrupted(), null);

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);

            Object result = runtimeTaskTool(parent).invoke(runtimeInputs("explore_agent"), kwargs(session));

            ToolOutput output = (ToolOutput) result;
            assertFalse(output.isSuccess());
            assertEquals("Subagent execution failed", output.getError());
        }
    }

    // ---------------------------------------------------------------- default path untouched

    @Test
    @SuppressWarnings("unchecked")
    void runtimeDisabledKeepsTheLegacyDelegationPath() throws Exception {
        StreamingSubagent subagent = new StreamingSubagent("sub_id");
        LegacyParentAgent parent = new LegacyParentAgent(subagent);
        AgentSessionApi session = parentSession();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Object result = runtimeTaskTool(parent).invoke(runtimeInputs("explore_agent"), kwargs(session));

            ToolOutput output = (ToolOutput) result;
            assertTrue(output.isSuccess(), String.valueOf(output.getError()));
            Map<String, Object> data = (Map<String, Object>) output.getData();
            assertEquals("done", data.get("output"));
            assertEquals("sub_id", data.get("agent_id"));
            assertEquals("run task", subagent.lastInputs.get("query"));
            registry.verifyNoInteractions();
        }
    }

    /** Parent with the runtime flag left at its default (disabled). */
    private static final class LegacyParentAgent extends DeepAgent {
        private final DeepAgent subagent;

        private LegacyParentAgent(DeepAgent subagent) {
            super(new AgentCard("parent", "parent", "test"));
            this.subagent = subagent;
        }

        @Override
        public DeepAgent createSubagent(String subagentType, String subsessionId) {
            return subagent;
        }
    }

    /** Subagent that overrides {@code stream}, so TaskTool consumes the stream channel. */
    private static final class StreamingSubagent extends DeepAgent {
        private Map<String, Object> lastInputs = Map.of();

        private StreamingSubagent(String id) {
            super(new AgentCard(id, id, "test"));
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> inputs, AgentSessionApi session) {
            lastInputs = new LinkedHashMap<>(inputs);
            return List.<Object>of(
                    new OutputSchema("llm_output", 0, Map.of("content", "do")),
                    new OutputSchema("answer", 1, Map.of("result_type", "answer", "output", "done"))
            ).iterator();
        }
    }
}

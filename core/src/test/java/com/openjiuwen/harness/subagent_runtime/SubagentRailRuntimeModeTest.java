/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.prompts.sections.SectionName;
import com.openjiuwen.harness.prompts.sections.SubagentToolsSection;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.subagent.SubagentRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the third delegation mode of {@link SubagentRail}: the six {@code subagent_*} runtime
 * tools are registered on the agent, the runtime section is injected before the model call and
 * {@code uninit} unregisters the tools again.
 */
class SubagentRailRuntimeModeTest {

    private static final List<String> RUNTIME_TOOL_NAMES = List.of(
            "subagent_spawn",
            "subagent_wait",
            "subagent_list",
            "subagent_send_input",
            "subagent_close",
            "subagent_resume");

    // ---------------------------------------------------------------- fixtures

    private static SubAgentConfig spec(String name, String description) {
        return SubAgentConfig.builder()
                .agentCard(new AgentCard(name, name, description))
                .systemPrompt("you are " + name)
                .build();
    }

    private static DeepAgent agentWith(SubAgentConfig... specs) {
        DeepAgent agent = mock(DeepAgent.class);
        DeepAgentConfig config = mock(DeepAgentConfig.class);
        when(config.getLanguage()).thenReturn("cn");
        when(agent.deepConfig()).thenReturn(config);
        when(agent.getCard()).thenReturn(new AgentCard("agent-1", "agent-1", "test"));
        Map<String, Object> subagents = new LinkedHashMap<>();
        for (SubAgentConfig spec : specs) {
            subagents.put(spec.getAgentCard().getName(), spec);
        }
        when(agent.getSubagents()).thenReturn(subagents);
        return agent;
    }

    private static CallbackContext context(String language) {
        return new CallbackContext(mock(DeepAgent.class), Map.of("language", language));
    }

    // ---------------------------------------------------------------- mode selection

    @Test
    void legacyConstructorsKeepTheirExistingModes() {
        SubagentRail sync = new SubagentRail();
        SubagentRail async = new SubagentRail(true);

        assertFalse(sync.isEnableSubagentRuntime());
        assertFalse(sync.isEnableAsyncSubagent());
        assertTrue(async.isEnableAsyncSubagent());
        assertFalse(async.isEnableSubagentRuntime());
    }

    @Test
    void runtimeModeRegistersTheSixSubagentToolsInOrder() {
        DeepAgent agent = agentWith(spec("explore_agent", "Explores the code base"));
        SubagentRail rail = new SubagentRail(false, true);

        rail.init(agent);

        assertTrue(rail.isEnableSubagentRuntime());
        assertFalse(rail.isEnableAsyncSubagent());
        assertEquals(RUNTIME_TOOL_NAMES, new ArrayList<>(rail.getRegisteredToolNames()));
        verify(agent, times(RUNTIME_TOOL_NAMES.size())).registerTool(any(Tool.class));
        verify(agent, never()).setSessionToolkit(any());
    }

    @Test
    void runtimeModeWinsOverAsyncModeWhenBothFlagsAreSet() {
        DeepAgent agent = agentWith(spec("explore_agent", "Explores the code base"));
        SubagentRail rail = new SubagentRail(true, true);

        rail.init(agent);

        assertEquals(RUNTIME_TOOL_NAMES, new ArrayList<>(rail.getRegisteredToolNames()));
        assertFalse(rail.getRegisteredToolNames().contains("sessions_list"));
        verify(agent, never()).setSessionToolkit(any());
    }

    @Test
    void runtimeModeWithoutSubagentsRegistersNothing() {
        DeepAgent agent = agentWith();
        SubagentRail rail = new SubagentRail(false, true);

        rail.init(agent);

        assertTrue(rail.getRegisteredToolNames().isEmpty());
        assertEquals("", rail.getAvailableAgentsDescription());
        verify(agent, never()).registerTool(any(Tool.class));
    }

    // ---------------------------------------------------------------- prompt section

    @Test
    void beforeModelCallInjectsTheSubagentToolsSection() {
        DeepAgent agent = agentWith(spec("explore_agent", "Explores the code base"));
        SubagentRail rail = new SubagentRail(false, true);
        rail.init(agent);
        CallbackContext ctx = context("en");

        rail.beforeModelCall(ctx);

        PromptSection section = assertInstanceOf(PromptSection.class, ctx.get("subagent_tools_section"));
        assertEquals(SectionName.SUBAGENT_TOOLS, section.getName());
        assertEquals(SubagentToolsSection.buildSubagentToolsPrompt("en"), section.getContent().get("en"));
        assertTrue(String.valueOf(ctx.get("available_agents"))
                .contains("- explore_agent: Explores the code base"), String.valueOf(ctx.get("available_agents")));
        assertEquals(RUNTIME_TOOL_NAMES, ctx.get("subagent_tool_names"));
        assertNull(ctx.get("task_tool_section"));
        assertNull(ctx.get("session_tools_section"));
    }

    @Test
    void beforeModelCallBeforeInitIsANoOp() {
        SubagentRail rail = new SubagentRail(false, true);
        CallbackContext ctx = context("cn");

        rail.beforeModelCall(ctx);

        assertFalse(ctx.getValues().containsKey("subagent_tools_section"));
        assertFalse(ctx.getValues().containsKey("task_tool_section"));
    }

    // ---------------------------------------------------------------- teardown

    @Test
    @SuppressWarnings("unchecked")
    void uninitUnregistersEveryRegisteredTool() {
        DeepAgent agent = agentWith(spec("explore_agent", "Explores the code base"));
        SubagentRail rail = new SubagentRail(false, true);
        rail.init(agent);
        ArgumentCaptor<Tool> registered = ArgumentCaptor.forClass(Tool.class);
        verify(agent, times(RUNTIME_TOOL_NAMES.size())).registerTool(registered.capture());

        rail.uninit(agent);

        assertTrue(rail.getRegisteredToolNames().isEmpty());
        assertEquals("", rail.getAvailableAgentsDescription());
        List<Tool> tools = registered.getAllValues();
        assertEquals(RUNTIME_TOOL_NAMES.size(), tools.size());
        for (Tool tool : tools) {
            verify(agent).unregisterTool(tool.getCard().getName());
        }
    }

    @Test
    void uninitWithoutInitIsSafe() {
        SubagentRail rail = new SubagentRail(false, true);

        rail.uninit(agentWith(spec("explore_agent", "Explores the code base")));

        assertTrue(rail.getRegisteredToolNames().isEmpty());
    }
}

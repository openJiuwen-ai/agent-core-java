/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.prompts.sections.SectionName;
import com.openjiuwen.harness.prompts.sections.SubagentToolsSection;
import com.openjiuwen.harness.prompts.tools.ToolMetadataRegistry;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.SubagentRuntimeConfig;
import com.openjiuwen.harness.subagent_runtime.model.ResumeResult;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the six runtime subagent tools: their declared order, the payload shape each one returns,
 * the argument rejections and the metadata lookup behind their cards.
 */
class SubagentToolsTest {

    private static final String LANGUAGE = "cn";
    private static final String RUNTIME_ERROR_CODE = "DEEPAGENT_SUBAGENT_RUNTIME_ERROR";
    private static final String SESSION_ID = "parent_sess";

    // ---------------------------------------------------------------- fixtures

    private static DeepAgent parentAgent() {
        DeepAgent parent = mock(DeepAgent.class);
        when(parent.getSubagents()).thenReturn(new LinkedHashMap<>());
        return parent;
    }

    private static DeepAgent parentAgentWith(String... names) {
        DeepAgent parent = mock(DeepAgent.class);
        Map<String, Object> subagents = new LinkedHashMap<>();
        for (String name : names) {
            subagents.put(name, SubAgentConfig.builder()
                    .agentCard(new AgentCard(name, name, name + " description"))
                    .build());
        }
        when(parent.getSubagents()).thenReturn(subagents);
        return parent;
    }

    private static AgentSessionApi session() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(SESSION_ID);
        return session;
    }

    private static Map<String, Object> kwargsWith(AgentSessionApi session) {
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("session", session);
        return kwargs;
    }

    private static Tool toolNamed(List<Tool> tools, String name) {
        return tools.stream()
                .filter(tool -> name.equals(tool.getCard().getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no tool named " + name));
    }

    private static List<String> namesOf(List<Tool> tools) {
        List<String> names = new ArrayList<>(tools.size());
        for (Tool tool : tools) {
            names.add(tool.getCard().getName());
        }
        return names;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(Object result) {
        assertTrue(result instanceof ToolOutput, "every tool returns a ToolOutput");
        ToolOutput output = (ToolOutput) result;
        assertTrue(output.isSuccess(), "the output must be a success: " + output.getError());
        assertNotNull(output.getData(), "a successful output carries data");
        return (Map<String, Object>) output.getData();
    }

    private static BaseError invokeFailing(Tool tool, Map<String, Object> inputs, Map<String, Object> kwargs) {
        return assertThrows(BaseError.class, () -> tool.invoke(inputs, kwargs));
    }

    private static Map<String, Object> validSpawnInputs() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("subagent_type", "explore_agent");
        inputs.put("task_description", "hello");
        inputs.put("display_name", "Explorer");
        inputs.put("role", "researcher");
        return inputs;
    }

    // ---------------------------------------------------------------- metadata

    @Test
    void everySubagentToolIsRegisteredWithADescriptionAndSchema() {
        for (String name : List.of(SubagentTools.TOOL_SPAWN, SubagentTools.TOOL_WAIT, SubagentTools.TOOL_LIST,
                SubagentTools.TOOL_SEND_INPUT, SubagentTools.TOOL_CLOSE, SubagentTools.TOOL_RESUME)) {
            for (String language : List.of("cn", "en")) {
                assertFalse(ToolMetadataRegistry.getToolDescription(name, language).isBlank(),
                        name + " has no " + language + " description");
                Map<String, Object> schema = ToolMetadataRegistry.getToolInputParams(name, language);
                assertEquals("object", schema.get("type"), name + " schema type");
                assertTrue(schema.containsKey("properties"), name + " schema properties");
                assertTrue(schema.containsKey("required"), name + " schema required");
            }
        }
    }

    @Test
    void theTaskToolStaysUnregistered() {
        // Registering task_tool metadata would replace the existing empty declaration and make the
        // plan-mode task tool card disagree with the real one, so only the six new tools are added.
        assertThrows(NoSuchElementException.class,
                () -> ToolMetadataRegistry.getToolDescription("task_tool", LANGUAGE));
        assertThrows(NoSuchElementException.class,
                () -> ToolMetadataRegistry.getToolDescription("sessions_list", LANGUAGE));
        assertThrows(NoSuchElementException.class,
                () -> ToolMetadataRegistry.getToolInputParams("task_tool", LANGUAGE));
    }

    @Test
    void everyToolCardCarriesItsInputSchema() {
        List<Tool> tools = SubagentTools.buildSubagentTools(parentAgent(), LANGUAGE);

        for (Tool tool : tools) {
            Map<String, Object> inputParams = tool.getCard().getInputParams();
            assertNotNull(inputParams, tool.getCard().getName() + " has no input params");
            assertEquals("object", inputParams.get("type"), tool.getCard().getName() + " schema type");
            assertFalse(tool.getCard().getDescription().isBlank(),
                    tool.getCard().getName() + " has no description");
        }
    }

    // ---------------------------------------------------------------- prompt section

    @Test
    void theSubagentToolsSectionCarriesTheBilingualBody() {
        PromptSection chinese = SubagentToolsSection.buildSubagentToolsSection("cn");
        PromptSection english = SubagentToolsSection.buildSubagentToolsSection("en");

        assertEquals(SectionName.SUBAGENT_TOOLS, chinese.getName());
        assertEquals(SubagentToolsSection.PRIORITY, chinese.getPriority());
        assertEquals(SubagentToolsSection.buildSubagentToolsPrompt("cn"),
                chinese.getContent().get("cn"));
        assertEquals(SubagentToolsSection.buildSubagentToolsPrompt("en"),
                english.getContent().get("en"));
        assertTrue(chinese.getContent().get("cn").contains("子 Agent"), "the cn text names the subagents");
        assertTrue(english.getContent().get("en").contains("persistent subagents"));
    }

    @Test
    void theSubagentToolsSectionAppendsHostExtensionContent() {
        PromptSection extended = SubagentToolsSection.buildSubagentToolsSection("en", "  extra host body  ");

        String content = extended.getContent().get("en");
        assertTrue(content.startsWith(SubagentToolsSection.buildSubagentToolsPrompt("en")), content);
        assertTrue(content.endsWith("extra host body\n"), content);
        assertEquals(SubagentToolsSection.buildSubagentToolsPrompt("en"),
                SubagentToolsSection.buildSubagentToolsSection("en", "   ").getContent().get("en"),
                "blank extension content changes nothing");
    }

    // ---------------------------------------------------------------- assembly

    @Test
    void buildSubagentToolsKeepsTheDeclaredOrder() {
        List<Tool> tools = SubagentTools.buildSubagentTools(parentAgent(), LANGUAGE, "", null, null);

        assertEquals(List.of("subagent_spawn", "subagent_wait", "subagent_list", "subagent_send_input",
                "subagent_close", "subagent_resume"), namesOf(tools));
    }

    @Test
    void theSpawnDescriptionReceivesTheAvailableAgentsText() {
        List<Tool> tools = SubagentTools.buildSubagentTools(
                parentAgent(), LANGUAGE, "- explore_agent: explores (Tools: read_file)", "agent-1", null);

        ToolCard spawnCard = toolNamed(tools, "subagent_spawn").getCard();
        assertTrue(spawnCard.getDescription().contains("- explore_agent: explores (Tools: read_file)"),
                "the placeholder must be replaced: " + spawnCard.getDescription());
        assertFalse(spawnCard.getDescription().contains("{available_agents}"));
        assertTrue(spawnCard.getId().endsWith("_agent-1"), "the agent id must scope the card id");
    }

    @Test
    void theWaitCardDeclaresItsCallTimeout() {
        List<Tool> tools = SubagentTools.buildSubagentTools(parentAgent(), LANGUAGE);

        Object resilience = toolNamed(tools, "subagent_wait").getCard().getProperties().get("resilience");
        assertTrue(resilience instanceof Map<?, ?>, "the wait card must declare a resilience block");
        assertEquals(3610.0D, ((Map<?, ?>) resilience).get("timeout_s"));
    }

    // ---------------------------------------------------------------- spawn

    @Test
    void spawnReturnsTheInstanceTaskAndInitialStatus() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.spawn("explore_agent", "hello", null, "Explorer", "researcher"))
                .thenReturn(new SpawnResult("parent_sub_explore", "task1", SubagentStatus.pendingInit()));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_spawn");

            Map<String, Object> data = dataOf(tool.invoke(validSpawnInputs(), kwargsWith(session)));

            assertEquals(Map.of(
                    "subagent_id", "parent_sub_explore",
                    "sub_session_id", "parent_sub_explore",
                    "task_id", "task1",
                    "status", "pending_init"), data);
            verify(control).emitStatusUpdate("parent_sub_explore", session);
        }
    }

    @Test
    void spawnRejectsEveryMissingRequiredField() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_spawn");

            for (String field : List.of("subagent_type", "task_description", "display_name", "role")) {
                Map<String, Object> inputs = validSpawnInputs();
                inputs.remove(field);

                BaseError error = invokeFailing(tool, inputs, kwargsWith(session()));

                assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
                assertTrue(error.getMessage().contains("'subagent_type'") && error.getMessage().contains("'role'"),
                        "the rejection lists the four required fields: " + error.getMessage());
            }
        }
    }

    @Test
    void spawnRejectsATypeOutsideTheAllowlist() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE, "", null, Set.of("explore_agent")),
                    "subagent_spawn");
            Map<String, Object> inputs = validSpawnInputs();
            inputs.put("subagent_type", "browser_agent");

            BaseError error = invokeFailing(tool, inputs, kwargsWith(session()));

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertTrue(error.getMessage().contains("not available through subagent_spawn"), error.getMessage());
            registry.verifyNoInteractions();
        }
    }

    @Test
    void spawnAcceptsTheAllowlistedTypeAfterNormalization() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.spawn("explore_agent", "hello", null, "Explorer", "researcher"))
                .thenReturn(new SpawnResult("sid", "task1", SubagentStatus.pendingInit()));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE, "", null, Set.of("explore_agent")),
                    "subagent_spawn");
            Map<String, Object> inputs = validSpawnInputs();
            inputs.put("subagent_type", "Explore Agent");

            dataOf(tool.invoke(inputs, kwargsWith(session)));

            verify(control).spawn("explore_agent", "hello", null, "Explorer", "researcher");
        }
    }

    @Test
    void spawnValidatesBrowserCapabilitiesForTheBrowserAgent() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.spawn("browser_agent", "browse", null, "Browser", "web research"))
                .thenReturn(new SpawnResult("sid", "task1", SubagentStatus.pendingInit()));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_spawn");

            Map<String, Object> valid = validSpawnInputs();
            valid.put("subagent_type", "browser_agent");
            valid.put("task_description", "browse");
            valid.put("display_name", "Browser");
            valid.put("role", "web research");
            valid.put("browser_capabilities", List.of("navigate"));
            dataOf(tool.invoke(valid, kwargsWith(session)));

            Map<String, Object> invalid = new LinkedHashMap<>(valid);
            invalid.put("browser_capabilities", List.of(1, 2));
            BaseError error = invokeFailing(tool, invalid, kwargsWith(session));

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertTrue(error.getMessage().contains("browser_capabilities"), error.getMessage());
        }
    }

    @Test
    void spawnIgnoresBrowserCapabilitiesForEveryOtherType() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.spawn("explore_agent", "hello", null, "Explorer", "researcher"))
                .thenReturn(new SpawnResult("sid", "task1", SubagentStatus.pendingInit()));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_spawn");
            Map<String, Object> inputs = validSpawnInputs();
            inputs.put("browser_capabilities", List.of("navigate"));

            dataOf(tool.invoke(inputs, kwargsWith(session)));

            verify(control).spawn("explore_agent", "hello", null, "Explorer", "researcher");
        }
    }

    // ---------------------------------------------------------------- wait

    @Test
    void waitReturnsStatusesResultsAndOutputFiles() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        Map<String, SubagentStatus> statuses = new LinkedHashMap<>();
        statuses.put("sub1", SubagentStatus.completed("answer"));
        when(control.waitFor(List.of("sub1"), 30_000L)).thenReturn(new WaitResult(
                statuses, Map.of("sub1", "answer"), Map.of("sub1", "/tmp/sub1/output.md"), false));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_wait");

            Map<String, Object> data = dataOf(tool.invoke(
                    Map.of("subagent_ids", List.of("sub1"), "timeout_ms", 30_000L), kwargsWith(session)));

            assertEquals(Map.of("sub1", "completed"), data.get("statuses"));
            assertEquals(Map.of("sub1", "answer"), data.get("results"));
            assertEquals(Map.of("sub1", "/tmp/sub1/output.md"), data.get("output_files"));
            assertEquals(false, data.get("timed_out"));
            verify(control).emitStatusUpdate("sub1", session);
        }
    }

    @Test
    void waitAcceptsTheSingularSubagentIdAliasAndTheDefaultTimeout() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.waitFor(List.of("sub1"), SubagentRuntimeConfig.WAIT_TIMEOUT_MS_DEFAULT))
                .thenReturn(new WaitResult(Map.of("sub1", SubagentStatus.completed("answer")),
                        Map.of("sub1", "answer"), Map.of(), false));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_wait");

            dataOf(tool.invoke(Map.of("subagent_id", "sub1"), kwargsWith(session)));

            verify(control).waitFor(List.of("sub1"), SubagentRuntimeConfig.WAIT_TIMEOUT_MS_DEFAULT);
        }
    }

    @Test
    void waitRejectsAnEmptySubagentIdList() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_wait");

            BaseError error = invokeFailing(tool, Map.of("subagent_ids", List.of()), kwargsWith(session()));

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertTrue(error.getMessage().contains("non-empty list"), error.getMessage());
        }
    }

    @Test
    void waitRejectsANonIntegerTimeout() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_wait");

            BaseError error = invokeFailing(tool,
                    Map.of("subagent_ids", List.of("sub1"), "timeout_ms", "soon"), kwargsWith(session()));

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertTrue(error.getMessage().contains("'timeout_ms' must be an integer"), error.getMessage());
        }
    }

    @Test
    void waitRendersEachSubagentAsItsOwnSection() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.waitFor(List.of("sub1", "sub2"), 30_000L)).thenReturn(new WaitResult(
                orderedStatuses(), Map.of("sub1", "answer"), Map.of("sub1", "/tmp/sub1/output.md"), true));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            SubagentWaitTool tool = (SubagentWaitTool) toolNamed(
                    SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_wait");

            ToolOutput output = (ToolOutput) tool.invoke(
                    Map.of("subagent_ids", List.of("sub1", "sub2"), "timeout_ms", 30_000L), kwargsWith(session));
            String rendered = tool.renderForLlm(output);

            assertTrue(rendered.contains("subagent_id: sub1 | status: completed | output_file: /tmp/sub1/output.md"),
                    rendered);
            assertTrue(rendered.contains("result:\nanswer"), rendered);
            assertTrue(rendered.contains("subagent_id: sub2 | status: errored"), rendered);
            assertTrue(rendered.contains("result:\n(no result)"), rendered);
            assertTrue(rendered.contains("Timed out before every subagent reached a final status."), rendered);
        }
    }

    private static Map<String, SubagentStatus> orderedStatuses() {
        Map<String, SubagentStatus> statuses = new LinkedHashMap<>();
        statuses.put("sub1", SubagentStatus.completed("answer"));
        statuses.put("sub2", SubagentStatus.errored("boom"));
        return statuses;
    }

    // ---------------------------------------------------------------- list

    @Test
    void listMergesTheControlViewWithTheAvailableTypes() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        Map<String, Object> listData = new LinkedHashMap<>();
        listData.put("capacity", Map.of("used", 1, "max", 10));
        listData.put("subagents", List.of(Map.of("subagent_id", "sub1", "status", "idle")));
        listData.put("live_subagents", List.of(Map.of("subagent_id", "sub1", "status", "idle")));
        listData.put("closed_subagents", List.of());
        listData.put("summary", Map.of("live_count", 1, "closed_count", 0));
        when(control.describeList()).thenReturn(listData);
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_list");

            Map<String, Object> data = dataOf(tool.invoke(Map.of(), kwargsWith(session)));

            assertEquals(Map.of("used", 1, "max", 10), data.get("capacity"));
            assertEquals(Map.of("live_count", 1, "closed_count", 0), data.get("summary"));
            assertEquals(Map.of("subagent_spawn", List.of(), "task_tool", List.of()), data.get("available_types"));
            assertFalse(listData.containsKey("available_types"), "the control view is not mutated");
        }
    }

    @Test
    void listReadsTheAllowlistOfTheBoundSpawnTool() {
        DeepAgent parent = parentAgentWith("configured");
        List<Tool> tools = SubagentTools.buildSubagentTools(parent, LANGUAGE, "", null, Set.of("triage", "review"));
        SubagentListTool listTool = (SubagentListTool) toolNamed(tools, "subagent_list");

        Map<String, List<String>> available = listTool.availableTypes();

        assertEquals(List.of("review", "triage"), available.get("subagent_spawn"));
        assertEquals(List.of(), available.get("task_tool"));
    }

    @Test
    void listLeavesTheTaskToolRouteEmptyWhileNoDispatcherIsBound() {
        DeepAgent parent = parentAgentWith("configured");
        SubagentListTool listTool = (SubagentListTool) toolNamed(
                SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_list");

        assertEquals(List.of(), listTool.availableTypes().get("task_tool"));
    }

    @Test
    void listFallsBackToTheConfiguredTypesWhenTheAllowlistIsUnrestricted() {
        DeepAgent parent = parentAgentWith("configured", "explore_agent");
        List<Tool> tools = SubagentTools.buildSubagentTools(parent, LANGUAGE, "", null, null);
        SubagentListTool listTool = (SubagentListTool) toolNamed(tools, "subagent_list");

        Map<String, List<String>> available = listTool.availableTypes();

        assertEquals(List.of("configured", "explore_agent"), available.get("subagent_spawn"));
        assertEquals(List.of(), available.get("task_tool"));
    }

    @Test
    void listRendersTheDispatchSnapshotAndTheCapacity() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        Map<String, Object> listData = new LinkedHashMap<>();
        listData.put("capacity", Map.of("used", 2, "max", 10));
        listData.put("live_subagents", List.of());
        listData.put("closed_subagents", List.of());
        listData.put("summary", Map.of("live_count", 0, "closed_count", 0));
        when(control.describeList()).thenReturn(listData);
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            SubagentListTool tool = (SubagentListTool) toolNamed(
                    SubagentTools.buildSubagentTools(parent, LANGUAGE, "", null, Set.of("review", "triage")),
                    "subagent_list");

            ToolOutput output = (ToolOutput) tool.invoke(Map.of(), kwargsWith(session));
            String rendered = tool.renderForLlm(output);

            assertTrue(rendered.contains("当前可派发的子代理类型（共 2 个） [available_types]"), rendered);
            assertTrue(rendered.contains("- subagent_spawn: review, triage"), rendered);
            assertTrue(rendered.contains("- task_tool: []"), rendered);
            assertTrue(rendered.contains("Capacity: 2/10 subagents in use."), rendered);
            assertTrue(rendered.contains("Live subagents: none"), rendered);
            assertTrue(rendered.contains("Closed subagents (resumable): none"), rendered);
        }
    }

    @Test
    void listRendersNoTypeWhenTheAllowlistIsEmpty() throws Exception {
        DeepAgent parent = parentAgentWith("configured");
        SubagentControl control = mock(SubagentControl.class);
        Map<String, Object> listData = new LinkedHashMap<>();
        listData.put("capacity", Map.of("used", 0, "max", 10));
        listData.put("live_subagents", List.of());
        listData.put("closed_subagents", List.of());
        listData.put("summary", Map.of("live_count", 0, "closed_count", 0));
        when(control.describeList()).thenReturn(listData);
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            SubagentListTool tool = (SubagentListTool) toolNamed(
                    SubagentTools.buildSubagentTools(parent, LANGUAGE, "", null, Set.of()), "subagent_list");

            ToolOutput output = (ToolOutput) tool.invoke(Map.of(), kwargsWith(session));

            // An empty allowlist means nothing is dispatchable, so the configured type is not listed.
            assertFalse(tool.renderForLlm(output).contains("configured"));
            assertEquals(List.of(), tool.availableTypes().get("subagent_spawn"));
        }
    }

    // ---------------------------------------------------------------- send_input

    @Test
    void sendInputReturnsTheNewTaskAndTheCurrentStatus() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.sendInput("sub1", "continue", true)).thenReturn("task-2");
        when(control.getStatus("sub1")).thenReturn(SubagentStatus.running());
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_send_input");

            Map<String, Object> data = dataOf(tool.invoke(
                    Map.of("subagent_id", "sub1", "query", "continue", "interrupt", true), kwargsWith(session)));

            assertEquals(Map.of("subagent_id", "sub1", "task_id", "task-2", "status", "running"), data);
            verify(control).emitStatusUpdate("sub1", session);
        }
    }

    @Test
    void sendInputDefaultsInterruptToFalse() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.sendInput("sub1", "continue", false)).thenReturn("task-2");
        when(control.getStatus("sub1")).thenReturn(SubagentStatus.pendingInit());
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_send_input");

            dataOf(tool.invoke(Map.of("subagent_id", "sub1", "query", "continue"), kwargsWith(session)));

            verify(control).sendInput("sub1", "continue", false);
        }
    }

    @Test
    void sendInputRejectsEachInvalidArgument() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_send_input");

            BaseError missingId = invokeFailing(tool, Map.of("query", "hello"), kwargsWith(session()));
            assertTrue(missingId.getMessage().contains("'subagent_id' is required"), missingId.getMessage());

            BaseError missingQuery = invokeFailing(tool, Map.of("subagent_id", "sub1"), kwargsWith(session()));
            assertTrue(missingQuery.getMessage().contains("'query' is required"), missingQuery.getMessage());

            BaseError badInterrupt = invokeFailing(tool,
                    Map.of("subagent_id", "sub1", "query", "hello", "interrupt", "yes"), kwargsWith(session()));
            assertEquals(RUNTIME_ERROR_CODE, badInterrupt.getStatus().name());
            assertTrue(badInterrupt.getMessage().contains("'interrupt' must be a boolean"),
                    badInterrupt.getMessage());
        }
    }

    // ---------------------------------------------------------------- close

    @Test
    void closeReturnsThePreviousStatus() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.close("sub1", "manual")).thenReturn(SubagentStatus.completed("done"));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_close");

            Map<String, Object> data = dataOf(tool.invoke(Map.of("subagent_id", "sub1"), kwargsWith(session)));

            assertEquals(Map.of("subagent_id", "sub1", "previous_status", "completed"), data);
            verify(control).emitStatusUpdate("sub1", session);
        }
    }

    @Test
    void closeRejectsAMissingSubagentId() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_close");

            BaseError error = invokeFailing(tool, Map.of(), kwargsWith(session()));

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertTrue(error.getMessage().contains("'subagent_id' is required"), error.getMessage());
        }
    }

    // ---------------------------------------------------------------- resume

    @Test
    void resumeReturnsTheRestoredStatusWithoutGuidanceWhenItIsNotIdle() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.resume("sub1")).thenReturn(new ResumeResult(SubagentStatus.pendingInit(), true));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_resume");

            Map<String, Object> data = dataOf(tool.invoke(Map.of("subagent_id", "sub1"), kwargsWith(session)));

            assertEquals("running", data.get("status"));
            assertEquals(null, data.get("turn_outcome"));
            assertEquals(true, data.get("restored"));
            assertFalse(data.containsKey("message"), "a running instance carries no guidance");
        }
    }

    @Test
    void resumeAppendsTheIdleGuidanceWhenTheInstanceStaysIdle() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.resume("sub1")).thenReturn(new ResumeResult(
                SubagentStatus.completed("answer"), false, "Instance is already live; use subagent_send_input directly."));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            SubagentResumeTool tool = (SubagentResumeTool) toolNamed(
                    SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_resume");

            Map<String, Object> data = dataOf(tool.invoke(Map.of("subagent_id", "sub1"), kwargsWith(session)));

            assertEquals("idle", data.get("status"));
            assertEquals("completed", data.get("turn_outcome"));
            assertEquals(false, data.get("restored"));
            String message = String.valueOf(data.get("message"));
            assertTrue(message.contains("Instance is already live; use subagent_send_input directly."), message);
            assertTrue(message.contains("未投递新任务"), message);
            assertTrue(message.contains("subagent_wait"), message);
        }
    }

    @Test
    void resumeUsesTheEnglishGuidanceForTheEnglishLanguage() throws Exception {
        DeepAgent parent = parentAgent();
        SubagentControl control = mock(SubagentControl.class);
        when(control.resume("sub1")).thenReturn(new ResumeResult(SubagentStatus.interrupted(), true));
        AgentSessionApi session = session();

        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            registry.when(() -> SubagentControlRegistry.getControl(parent, session)).thenReturn(control);
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, "en"), "subagent_resume");

            Map<String, Object> data = dataOf(tool.invoke(Map.of("subagent_id", "sub1"), kwargsWith(session)));

            assertEquals("idle", data.get("status"));
            assertEquals("cancelled", data.get("turn_outcome"));
            String message = String.valueOf(data.get("message"));
            assertTrue(message.contains("did not enqueue new work"), message);
            assertTrue(message.contains("subagent_send_input"), message);
        }
    }

    @Test
    void resumeRejectsAMissingSubagentId() {
        DeepAgent parent = parentAgent();
        try (MockedStatic<SubagentControlRegistry> registry = mockStatic(SubagentControlRegistry.class)) {
            Tool tool = toolNamed(SubagentTools.buildSubagentTools(parent, LANGUAGE), "subagent_resume");

            BaseError error = invokeFailing(tool, Map.of(), kwargsWith(session()));

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertTrue(error.getMessage().contains("'subagent_id' is required"), error.getMessage());
        }
    }

    // ---------------------------------------------------------------- shared session guard

    @Test
    void everyToolRequiresASessionInKwargs() {
        DeepAgent parent = parentAgent();
        List<Tool> tools = SubagentTools.buildSubagentTools(parent, LANGUAGE);
        Map<String, Object> emptyKwargs = Map.of();

        for (Tool tool : tools) {
            Map<String, Object> inputs;
            if ("subagent_spawn".equals(tool.getCard().getName())) {
                inputs = validSpawnInputs();
            } else if ("subagent_wait".equals(tool.getCard().getName())) {
                inputs = Map.of("subagent_ids", List.of("sub1"));
            } else if ("subagent_list".equals(tool.getCard().getName())) {
                inputs = Map.of();
            } else if ("subagent_send_input".equals(tool.getCard().getName())) {
                inputs = Map.of("subagent_id", "sub1", "query", "hello");
            } else {
                inputs = Map.of("subagent_id", "sub1");
            }

            BaseError error = invokeFailing(tool, inputs, emptyKwargs);

            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name(), tool.getCard().getName());
            assertTrue(error.getMessage().contains("valid session in kwargs"),
                    tool.getCard().getName() + " -> " + error.getMessage());
        }
    }
}

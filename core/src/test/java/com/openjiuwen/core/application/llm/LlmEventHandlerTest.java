/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.application.llm;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.controller.schema.Event;
import com.openjiuwen.core.controller.schema.InputEvent;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.legacy.config.LegacyReActAgentConfig;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused tests for LLM workflow resume input construction.
 *
 * <p>Mirrors Python's {@code LLMController._create_query_resume_input} in
 * {@code openjiuwen/core/application/llm_agent/llm_controller.py}.</p>
 */
class LlmEventHandlerTest {

    @Test
    void buildResumeInteractiveInputUsesRawInputWhenNoComponentIds() throws Exception {
        InteractiveInput input = buildResumeInteractiveInput(List.of());

        assertEquals("reply", input.getRawInputs());
        assertTrue(input.getUserInputs().isEmpty());
    }

    @Test
    void buildResumeInteractiveInputUpdatesOnlyFirstNonQuestionerComponent() throws Exception {
        InteractiveInput input = buildResumeInteractiveInput(List.of("approval", "questioner"));

        assertNull(input.getRawInputs());
        assertEquals(1, input.getUserInputs().size());
        assertEquals("reply", input.getUserInputs().get("approval"));
    }

    @Test
    void buildResumeInteractiveInputUpdatesAllQuestionerLedComponents() throws Exception {
        InteractiveInput input = buildResumeInteractiveInput(List.of("questioner", "memory"));

        assertNull(input.getRawInputs());
        assertEquals(2, input.getUserInputs().size());
        assertEquals("reply", input.getUserInputs().get("questioner"));
        assertEquals("reply", input.getUserInputs().get("memory"));
    }

    @Test
    void renderOutputPayloadTextizesBareMediaMapsWithoutBase64() throws Exception {
        String secret = "U0VDUkVUX0lNQUdF";
        Object bareMedia = renderOutputPayloadValue(
                Map.of("url", "data:image/png;base64," + secret));
        assertEquals("", bareMedia);

        Object textMap = renderOutputPayloadValue(Map.of("text", "hello"));
        assertEquals("hello", textMap);

        Object mediaList = renderOutputPayloadValue(List.of(
                Map.of("text", "look"),
                Map.of("url", "data:audio/mpeg;base64," + secret)));
        assertEquals("look", mediaList);
        assertFalse(String.valueOf(mediaList).contains(secret));

        Object typedList = renderOutputPayloadValue(List.of(
                Map.of("type", "text", "text", "describe image"),
                Map.of("type", "image_url",
                        "image_url", Map.of("url", "data:image/png;base64," + secret))));
        assertEquals("describe image", typedList);

        Object structured = renderOutputPayloadValue(Map.of("k", "v"));
        assertEquals("{k=v}", structured);

        Map<String, Object> businessMap = new LinkedHashMap<>();
        businessMap.put("text", "hello");
        businessMap.put("id", 1);
        assertEquals(String.valueOf(businessMap), renderOutputPayloadValue(businessMap));
    }

    @Test
    void copyAssistantMessageRestoresSingularMetadataToolCall() throws Exception {
        AssistantMessage source = new AssistantMessage("plan");
        source.setMetadata(new LinkedHashMap<>(Map.of("tool_call", Map.of(
                "id", "call-1",
                "type", "function",
                "function", Map.of("name", "handoff", "arguments", "{}")))));

        AssistantMessage copy = copyAssistantMessage(source);

        assertEquals(1, copy.getToolCalls().size());
        assertEquals("call-1", copy.getToolCalls().get(0).getId());
        assertEquals("handoff", copy.getToolCalls().get(0).getName());
        assertEquals("plan", copy.getContent());
    }

    @Test
    void getDisplayContentKeepsEmptyStringQueryOutOfDataMapFallback() throws Exception {
        LlmEventHandler handler = new LlmEventHandler(new LegacyReActAgentConfig(), new ContextEngine());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", "");
        data.put("content", "");
        InputEvent event = InputEvent.fromUserInput(data);

        assertEquals("", getDisplayContent(handler, event));
    }

    @Test
    void getDisplayContentPrefersStructuredContentOverDataMapFallback() throws Exception {
        LlmEventHandler handler = new LlmEventHandler(new LegacyReActAgentConfig(), new ContextEngine());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", "");
        data.put("content", List.of(Map.of("type", "text", "text", "structured text")));
        InputEvent event = InputEvent.fromUserInput(data);

        assertEquals("structured text", getDisplayContent(handler, event));
    }

    @Test
    void getDisplayContentKeepsStructuredBusinessMapQuery() throws Exception {
        LlmEventHandler handler = new LlmEventHandler(new LegacyReActAgentConfig(), new ContextEngine());
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("order_id", 12);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", order);
        InputEvent event = InputEvent.fromUserInput(data);

        String content = getDisplayContent(handler, event);

        assertEquals("{order_id=12}", content);
    }

    @Test
    void getDisplayContentKeepsStructuredScalarQuery() throws Exception {
        LlmEventHandler handler = new LlmEventHandler(new LegacyReActAgentConfig(), new ContextEngine());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", 123);
        InputEvent event = InputEvent.fromUserInput(data);

        assertEquals("123", getDisplayContent(handler, event));
    }

    @Test
    void getDisplayContentDoesNotLeakBase64ForImageOnlyQuery() throws Exception {
        LlmEventHandler handler = new LlmEventHandler(new LegacyReActAgentConfig(), new ContextEngine());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", List.of(Map.of("type", "image_url",
                "image_url", Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"))));
        InputEvent event = InputEvent.fromUserInput(data);

        String content = getDisplayContent(handler, event);

        assertEquals("", content);
        assertFalse(content.contains("U0VDUkVUX0lNQUdF"));
    }

    private static AssistantMessage copyAssistantMessage(AssistantMessage source) throws Exception {
        Method method = LlmEventHandler.class.getDeclaredMethod(
                "copyAssistantMessage", AssistantMessage.class);
        method.setAccessible(true);
        return (AssistantMessage) method.invoke(null, source);
    }

    private static String getDisplayContent(LlmEventHandler handler, Event event) throws Exception {
        Method method = LlmEventHandler.class.getDeclaredMethod("getDisplayContent", Event.class);
        method.setAccessible(true);
        return (String) method.invoke(handler, event);
    }

    private static Object renderOutputPayloadValue(Object value) throws Exception {
        Method method = LlmEventHandler.class.getDeclaredMethod("renderOutputPayloadValue", Object.class);
        method.setAccessible(true);
        return method.invoke(null, value);
    }

    private static InteractiveInput buildResumeInteractiveInput(List<String> componentIds) throws Exception {
        LlmEventHandler handler = new LlmEventHandler(new LegacyReActAgentConfig(), new ContextEngine());
        Method method = LlmEventHandler.class.getDeclaredMethod(
                "buildResumeInteractiveInput", String.class, List.class);
        method.setAccessible(true);
        return (InteractiveInput) method.invoke(handler, "reply", componentIds);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.workflow.component.llm;

import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused parity checks for LLM workflow component helpers.
 *
 * <p>Mirrors Python's {@code openjiuwen.core.workflow.components.llm.llm_comp} in
 * {@code openjiuwen/core/workflow/components/llm/llm_comp.py}.</p>
 */
class T01175LLMComponentTest {

    @Test
    void jsonParserStripsMarkdownFence() {
        Map<String, Object> parsed = JsonParser.parseJsonContent("```json\n{\"answer\":\"ok\"}\n```");

        assertEquals("ok", parsed.get("answer"));
    }

    @Test
    void formatterMapsTextAndJsonOutputs() {
        Map<String, Object> textFormat = Map.of("type", "text");
        Map<String, Object> textOutputs = new LinkedHashMap<>();
        textOutputs.put("answer", Map.of("type", "string", "required", true));

        assertEquals(Map.of("answer", "hello"), OutputFormatter.formatResponse("hello", textFormat, textOutputs));

        Map<String, Object> jsonOutputs = new LinkedHashMap<>();
        jsonOutputs.put("answer", Map.of("type", "string", "required", true));
        jsonOutputs.put("score", Map.of("type", "integer", "required", true));

        Map<String, Object> formatted = OutputFormatter.formatResponse(
                "{\"answer\":\"ok\",\"score\":3,\"extra\":true}",
                Map.of("type", "json"),
                jsonOutputs);

        assertEquals("ok", formatted.get("answer"));
        assertEquals(3, formatted.get("score"));
        assertEquals(2, formatted.size());
    }

    @Test
    void promptFormatterInjectsJsonInstructionIntoLastUserMessage() {
        BaseMessage first = new UserMessage("system question");
        BaseMessage last = new UserMessage("return data");
        List<BaseMessage> history = new java.util.ArrayList<>(List.of(first, last));
        Map<String, Object> outputConfig = Map.of("answer", Map.of("type", "string", "required", true));

        List<BaseMessage> formatted = LLMPromptFormatter.formatPrompt(
                history,
                Map.of("type", "json"),
                outputConfig);

        assertNotSame(history, formatted);
        assertSame(last, history.get(1));
        assertEquals("system question", first.getContent());
        assertEquals("return data", last.getContent());
        BaseMessage formattedLast = formatted.get(1);
        assertNotSame(last, formattedLast);
        String prompt = formattedLast.getContentAsString();
        assertTrue(prompt.contains("Here is the JSON schema"));
        assertTrue(prompt.contains("\"answer\""));
        assertTrue(prompt.contains("return data"));
    }

    @Test
    void promptFormatterHandlesImmutableHistoryList() {
        BaseMessage user = new UserMessage("immutable question");
        List<BaseMessage> history = List.of(user);

        List<BaseMessage> formatted = LLMPromptFormatter.formatPrompt(
                history,
                Map.of("type", "json"),
                Map.of("answer", Map.of("type", "string", "required", true)));

        assertNotSame(history, formatted);
        assertEquals(1, formatted.size());
        String prompt = formatted.get(0).getContentAsString();
        assertTrue(prompt.contains("Here is the JSON schema"));
        assertTrue(prompt.contains("immutable question"));
        assertEquals("immutable question", user.getContent());
    }

    @Test
    void promptFormatterKeepsMediaPartsAndSingleQueryTextForMultimodalUserMessage() {
        Map<String, Object> textPart = Map.of("type", "text", "text", "return data");
        Map<String, Object> imagePart = Map.of(
                "type", "image_url",
                "image_url", Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"));
        BaseMessage user = UserMessage.builder()
                .content(new java.util.ArrayList<>(List.of(textPart, imagePart)))
                .build();
        List<BaseMessage> history = new java.util.ArrayList<>(List.of(user));

        List<BaseMessage> formatted = LLMPromptFormatter.formatPrompt(
                history,
                Map.of("type", "json"),
                Map.of("answer", Map.of("type", "string", "required", true)));

        assertNotSame(history, formatted);
        assertSame(user, history.get(0));
        BaseMessage formattedUser = formatted.get(0);
        assertNotSame(user, formattedUser);
        assertTrue(formattedUser.getContent() instanceof List<?>);
        List<?> parts = (List<?>) formattedUser.getContent();
        assertEquals(2, parts.size());
        assertTrue(parts.contains(imagePart));
        String combinedText = ContextUtils.extractTextContent(parts);
        assertEquals(1, countOccurrences(combinedText, "return data"));
        assertFalse(combinedText.contains("U0VDUkVUX0lNQUdF"));
        List<?> originalParts = (List<?>) user.getContent();
        assertEquals(2, originalParts.size());
        assertTrue(originalParts.contains(textPart));
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int index = text.indexOf(token);
        while (index >= 0) {
            count++;
            index = text.indexOf(token, index + token.length());
        }
        return count;
    }

    @Test
    void promptFormatterFallsBackWhenInstructionsAreNotStrings() {
        BaseMessage markdownUser = new UserMessage("markdown question");
        List<BaseMessage> markdownFormatted = LLMPromptFormatter.formatPrompt(
                new java.util.ArrayList<>(List.of(markdownUser)),
                Map.of("type", "markdown", "markdownInstruction", 42),
                Map.of());
        String markdownPrompt = markdownFormatted.get(0).getContentAsString();
        assertTrue(markdownPrompt.contains("Please return the answer in markdown format"));
        assertTrue(markdownPrompt.contains("markdown question"));

        BaseMessage jsonUser = new UserMessage("json question");
        List<BaseMessage> jsonFormatted = LLMPromptFormatter.formatPrompt(
                new java.util.ArrayList<>(List.of(jsonUser)),
                Map.of("type", "json", "jsonInstruction", 42),
                Map.of("answer", Map.of("type", "string", "required", true)));
        String jsonPrompt = jsonFormatted.get(0).getContentAsString();
        assertTrue(jsonPrompt.contains("Here is the JSON schema"));
        assertTrue(jsonPrompt.contains("json question"));
    }

    @Test
    void promptFormatterIgnoresNonStringResponseType() {
        BaseMessage user = new UserMessage("plain question");
        List<BaseMessage> history = new java.util.ArrayList<>(List.of(user));

        List<BaseMessage> formatted = LLMPromptFormatter.formatPrompt(
                history, Map.of("type", 123), Map.of());

        assertSame(history, formatted);
    }

    @Test
    void componentCreatesAndCachesExecutable() {
        LLMCompConfig config = new LLMCompConfig();
        config.setResponseFormat(Map.of("type", "text"));
        config.setOutputConfig(Map.of("answer", Map.of("type", "string", "required", true)));
        LLMComponent component = new LLMComponent(config);

        LLMExecutable executable = component.getExecutable();

        assertSame(executable, component.getExecutable());
        assertSame(config, executable.getConfig());
    }
}

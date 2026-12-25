/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.memory;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LongTermMemoryPromptNormalizationTest {

    @Test
    void multimodalMessageContentIsReplacedWithExtractedText() throws Exception {
        AssistantMessage message = new AssistantMessage();
        message.setContent(List.of(
                Map.of("type", "text", "text", "short summary"),
                Map.of("type", "image_url", "image_url",
                        Map.of("url", "data:image/png;base64," + "A".repeat(200)))));
        message.setMetadata(Map.of("message_origin", "internal_message"));

        BaseMessage normalized = assertInstanceOf(BaseMessage.class, normalizeForPrompt(message, 1000));

        assertNotSame(message, normalized);
        AssistantMessage copy = assertInstanceOf(AssistantMessage.class, normalized);
        assertEquals("short summary", copy.getContent());
        assertEquals("internal_message", copy.getMetadata().get("message_origin"));
    }

    @Test
    void shortStringContentKeepsOriginalMessage() throws Exception {
        AssistantMessage message = new AssistantMessage("short");

        Object normalized = normalizeForPrompt(message, 100);

        assertSame(message, normalized);
    }

    @Test
    void longStringContentIsTruncatedIntoCopy() throws Exception {
        AssistantMessage message = new AssistantMessage("abcdefghij");

        BaseMessage normalized = assertInstanceOf(BaseMessage.class, normalizeForPrompt(message, 4));

        assertNotSame(message, normalized);
        assertEquals("abcd", normalized.getContent());
    }

    @Test
    void multimodalAssistantCopyKeepsToolCallsAndReasoningFields() throws Exception {
        AssistantMessage message = new AssistantMessage();
        message.setContent(List.of(
                Map.of("type", "text", "text", "calling tool"),
                Map.of("type", "image_url", "image_url",
                        Map.of("url", "data:image/png;base64,AAAA"))));
        message.setToolCallsRaw(List.of(Map.of(
                "id", "call_1",
                "type", "function",
                "function", Map.of("name", "search", "arguments", "{}"))));
        message.setReasoningContent("thought");
        message.setFinishReason("tool_calls");

        BaseMessage normalized = assertInstanceOf(BaseMessage.class, normalizeForPrompt(message, 1000));

        assertNotSame(message, normalized);
        AssistantMessage copy = assertInstanceOf(AssistantMessage.class, normalized);
        assertEquals("calling tool", copy.getContent());
        assertEquals("thought", copy.getReasoningContent());
        assertEquals("tool_calls", copy.getFinishReason());
        assertTrue(copy.getToolCalls() != null && copy.getToolCalls().size() == 1
                && "search".equals(copy.getToolCalls().get(0).getName()));
    }

    @Test
    void nullContentIsNormalizedToEmptyString() throws Exception {
        AssistantMessage message = new AssistantMessage();
        message.setContent(null);

        BaseMessage normalized = assertInstanceOf(BaseMessage.class, normalizeForPrompt(message, 10));

        assertEquals("", normalized.getContent());
    }

    private static Object normalizeForPrompt(BaseMessage message, int maxLen) throws Exception {
        Method method = LongTermMemory.class.getDeclaredMethod(
                "normalizeForPrompt", BaseMessage.class, int.class);
        method.setAccessible(true);
        return method.invoke(null, message, maxLen);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies translated offload message schema behavior.
 *
 * <p>Mirrors Python's offload message models in
 * {@code openjiuwen/core/context_engine/schema/messages.py}.</p>
 */
class OffloadMessagesTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void factoryCreatesAssistantOffloadMessageWithTopLevelOffloadFields() throws Exception {
        BaseMessage message = OffloadMessages.createOffloadMessage(
                "assistant",
                "[[HANDLE:abc123]]",
                "abc123",
                "memory",
                Map.of(
                        "name", "assistant-a",
                        "metadata", Map.of("original_tokens", 42),
                        "finish_reason", "stop"
                )
        );

        OffloadAssistantMessage assistant = assertInstanceOf(OffloadAssistantMessage.class, message);
        assertEquals("assistant", assistant.getRole());
        assertEquals("abc123", assistant.getOffloadHandle());
        assertEquals("memory", assistant.getOffloadType());
        assertEquals("assistant-a", assistant.getName());
        assertEquals(Map.of("original_tokens", 42), assistant.getMetadata());

        Map<String, Object> dump = assistant.modelDump();
        assertEquals("abc123", dump.get("offload_handle"));
        assertEquals("memory", dump.get("offload_type"));
        assertEquals("stop", dump.get("finish_reason"));

        Map<String, Object> payload = MAPPER.readValue(MAPPER.writeValueAsBytes(assistant), Map.class);
        assertEquals("abc123", payload.get("offload_handle"));
        assertEquals("memory", payload.get("offload_type"));
        assertTrue(payload.containsKey("metadata"));
    }

    @Test
    void factoryDefaultsUnknownRolesToUserAndIgnoresRoleContentKwargs() {
        BaseMessage message = OffloadMessages.createOffloadMessage(
                "developer",
                "actual-content",
                "handle-1",
                "filesystem",
                Map.of("role", "assistant", "content", "ignored")
        );

        OffloadUserMessage user = assertInstanceOf(OffloadUserMessage.class, message);
        assertEquals("user", user.getRole());
        assertEquals("actual-content", user.getContent());
        assertEquals("handle-1", user.getOffloadHandle());
        assertEquals("filesystem", user.getOffloadType());
    }

    @Test
    void factoryCreatesToolMessageOnlyWhenToolCallIdIsProvided() {
        assertThrows(IllegalArgumentException.class, () -> OffloadMessages.createOffloadMessage(
                "tool", "[[HANDLE:tool]]", "tool-handle", "memory"));

        BaseMessage message = OffloadMessages.createOffloadMessage(
                "tool",
                "[[HANDLE:tool]]",
                "tool-handle",
                "memory",
                Map.of("tool_call_id", "call-1")
        );

        OffloadToolMessage tool = assertInstanceOf(OffloadToolMessage.class, message);
        assertEquals("tool", tool.getRole());
        assertEquals("call-1", tool.getToolCallId());
        assertEquals("tool-handle", tool.modelDump().get("offload_handle"));
    }

    @Test
    void rebuildOffloadMessageRestoresCamelCaseAndSingularToolCallFields() {
        AssistantMessage plain = new AssistantMessage("plain");
        plain.setName("assistant-rb");
        plain.setMetadata(new LinkedHashMap<>(Map.of("message_origin", "workflow_instruction")));
        Map<String, Object> dump = new LinkedHashMap<>();
        dump.put("role", "assistant");
        dump.put("content", "plain");
        dump.put("name", "assistant-rb");
        dump.put("metadata", plain.getMetadata());
        dump.put("offload_handle", "handle-rb");
        dump.put("offload_type", "memory");
        dump.put("tool_call", Map.of("id", "tc-rb", "type", "function",
                "function", Map.of("name", "grep", "arguments", "{\"pattern\":\"x\"}")));
        dump.put("reasoningContent", "think");
        dump.put("finishReason", "tool_calls");
        dump.put("responseModel", "model-rb");
        dump.put("parserContent", Map.of("ok", true));
        dump.put("logprobs", Map.of("tokens", List.of(0.2)));
        dump.put("promptTokenIds", List.of(7, 8));
        dump.put("completionTokenIds", List.of(9));
        dump.put("usageMetadata", Map.of("input_tokens", 1, "output_tokens", 2, "total_tokens", 3));

        BaseMessage rebuilt = OffloadMessages.rebuildOffloadMessage(plain, dump);

        OffloadAssistantMessage assistant = assertInstanceOf(OffloadAssistantMessage.class, rebuilt);
        assertEquals("handle-rb", assistant.getOffloadHandle());
        assertEquals("memory", assistant.getOffloadType());
        assertEquals("assistant-rb", assistant.getName());
        assertEquals("workflow_instruction", assistant.getMetadata().get("message_origin"));
        assertEquals(1, assistant.getToolCalls().size());
        assertEquals("tc-rb", assistant.getToolCalls().get(0).getId());
        assertEquals("grep", assistant.getToolCalls().get(0).getName());
        assertEquals("think", assistant.getReasoningContent());
        assertEquals("tool_calls", assistant.getFinishReason());
        assertEquals("model-rb", assistant.getResponseModel());
        assertEquals(Map.of("ok", true), assistant.getParserContent());
        assertEquals(List.of(7, 8), assistant.getPromptTokenIds());
        assertEquals(List.of(9), assistant.getCompletionTokenIds());
        assertEquals(3, assistant.getUsageMetadata().getTotalTokens());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.memory.graph.graph_memory;

import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphMemoryRoleFormattingTest {

    @Test
    void formatConversationContentAppliesRoleReplacements() throws Exception {
        String result = formatConversationContent(
                List.of(Map.of("role", "user", "content", "hello")),
                Map.of("user", "human"));

        assertEquals("human: hello", result);
    }

    @Test
    void formatConversationContentKeepsRoleWithoutReplacement() throws Exception {
        String result = formatConversationContent(
                List.of(Map.of("role", "assistant", "content", "hi")),
                null);

        assertEquals("assistant: hi", result);
    }

    @Test
    void formatConversationContentMapsSyntheticUserToContext() throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "injected");
        message.put("metadata", Map.of(ContextMessageOrigin.METADATA_KEY, ContextMessageOrigin.INTERNAL_MESSAGE));

        String result = formatConversationContent(List.of(message), Map.of("user", "human"));

        assertTrue(result.startsWith("context: "));
    }

    private static String formatConversationContent(Object content, Map<String, String> replacements)
            throws Exception {
        Method method = GraphMemory.class.getDeclaredMethod(
                "formatConversationContent", Object.class, Map.class);
        method.setAccessible(true);
        return String.valueOf(method.invoke(null, content, replacements));
    }
}

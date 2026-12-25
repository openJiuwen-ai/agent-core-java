/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.context_evolver.service;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrajectoryGeneratorTest {

    @Test
    void formatTrajectoryHandlesAssistantMessageMissingContent() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("tool_calls", List.of(Map.of(
                "id", "call_1",
                "type", "function",
                "function", Map.of("name", "search", "arguments", "{}"))));

        String transcript = TrajectoryGenerator.formatTrajectory(List.of(message));

        assertTrue(transcript.contains("ACTION: search({})"));
        assertFalse(transcript.contains("null"));
    }

    @Test
    void formatTrajectoryMapsSyntheticUserToContext() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "injected");
        message.put("metadata", Map.of("message_origin", "internal_message"));

        String transcript = TrajectoryGenerator.formatTrajectory(List.of(message));

        assertEquals("CONTEXT: injected", transcript);
    }
}

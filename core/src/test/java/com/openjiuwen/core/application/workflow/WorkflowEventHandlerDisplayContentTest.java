/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.application.workflow;

import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.controller.schema.Event;
import com.openjiuwen.core.controller.schema.InputEvent;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Focused tests for workflow event handler display content extraction.
 */
class WorkflowEventHandlerDisplayContentTest {

    @Test
    void getDisplayContentKeepsEmptyStringQueryOutOfDataMapFallback() throws Exception {
        WorkflowEventHandler handler = newHandler();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", "");
        data.put("content", "");

        assertEquals("", getDisplayContent(handler, InputEvent.fromUserInput(data)));
    }

    @Test
    void getDisplayContentPrefersStructuredContentOverDataMapFallback() throws Exception {
        WorkflowEventHandler handler = newHandler();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", "");
        data.put("content", List.of(Map.of("type", "text", "text", "structured text")));

        assertEquals("structured text", getDisplayContent(handler, InputEvent.fromUserInput(data)));
    }

    @Test
    void getDisplayContentKeepsStructuredScalarQuery() throws Exception {
        WorkflowEventHandler handler = newHandler();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", 123);

        assertEquals("123", getDisplayContent(handler, InputEvent.fromUserInput(data)));
    }

    @Test
    void getDisplayContentDoesNotLeakBase64ForImageOnlyQuery() throws Exception {
        WorkflowEventHandler handler = newHandler();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("query", List.of(Map.of("type", "image_url",
                "image_url", Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"))));

        String content = getDisplayContent(handler, InputEvent.fromUserInput(data));

        assertEquals("", content);
        assertFalse(content.contains("U0VDUkVUX0lNQUdF"));
    }

    private static WorkflowEventHandler newHandler() {
        return new WorkflowEventHandler(new WorkflowAgentConfig(), new ContextEngine());
    }

    private static String getDisplayContent(WorkflowEventHandler handler, Event event) throws Exception {
        Method method = WorkflowEventHandler.class.getDeclaredMethod("getDisplayContent", Event.class);
        method.setAccessible(true);
        return (String) method.invoke(handler, event);
    }
}

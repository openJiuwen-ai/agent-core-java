/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.auto_harness.rails;

import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SecurityRailTextExtractionTest {

    @Test
    void extractModelTextSkipsNonTextContentParts() throws Exception {
        UserMessage message = new UserMessage();
        message.setContent(List.of(
                Map.of("type", "text", "text", "hello"),
                "plain",
                42));
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(List.of(message));

        assertEquals("hello\nplain\n", extractModelText(inputs));
    }

    @Test
    void extractModelTextReadsStructuredInputTextPart() throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", Map.of("type", "input_text", "text", "from-map"));
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(List.of(message));

        assertEquals("from-map\n", extractModelText(inputs));
    }

    private static String extractModelText(ModelCallInputs inputs) throws Exception {
        Method method = SecurityRail.class.getDeclaredMethod("extractModelText", ModelCallInputs.class);
        method.setAccessible(true);
        return String.valueOf(method.invoke(null, inputs));
    }
}

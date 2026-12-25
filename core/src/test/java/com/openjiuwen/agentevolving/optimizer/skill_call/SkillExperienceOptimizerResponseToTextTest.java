/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agentevolving.optimizer.skill_call;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SkillExperienceOptimizerResponseToTextTest {

    @Test
    void responseToTextReturnsEmptyForNullContent() throws Exception {
        AssistantMessage message = new AssistantMessage();
        message.setContent(null);

        assertEquals("", responseToText(message));
    }

    @Test
    void responseToTextExtractsTextFromContentParts() throws Exception {
        AssistantMessage message = new AssistantMessage();
        message.setContent(List.of(
                Map.of("type", "text", "text", "hello"),
                Map.of("type", "image_url", "image_url",
                        Map.of("url", "data:image/png;base64,AAAA"))));

        assertEquals("hello", responseToText(message));
    }

    private static String responseToText(AssistantMessage response) throws Exception {
        Method method = SkillExperienceOptimizer.class.getDeclaredMethod(
                "responseToText", AssistantMessage.class);
        method.setAccessible(true);
        return String.valueOf(method.invoke(null, response));
    }
}

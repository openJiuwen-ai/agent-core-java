/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.workflow.component.llm;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the intent-detection chat history window.
 */
class IntentDetectionHistoryWindowTest {

    @Test
    void formatChatHistoryKeepsAllRoundsWithinMaxTurn() {
        IntentDetectionExecutable executable = executableWithMaxTurn(3);
        List<BaseMessage> history = threeRounds();

        String formatted = formatChatHistory(executable, history);

        assertEquals(6, formatted.lines().count());
        assertTrue(formatted.startsWith("用户: u1"));
        assertTrue(formatted.contains("助手: a3"));
    }

    @Test
    void formatChatHistoryKeepsLastMaxTurnRoundsInsteadOfMessageCount() {
        IntentDetectionExecutable executable = executableWithMaxTurn(2);
        List<BaseMessage> history = threeRounds();

        String formatted = formatChatHistory(executable, history);

        assertEquals(4, formatted.lines().count());
        assertTrue(formatted.startsWith("用户: u2"));
        assertFalse(formatted.contains("u1"));
        assertTrue(formatted.contains("助手: a3"));
    }

    @Test
    void formatChatHistoryFiltersSyntheticMessagesWithoutConsumingRounds() {
        IntentDetectionExecutable executable = executableWithMaxTurn(2);
        UserMessage syntheticUser = ContextMessageOrigin.markSynthetic(
                new UserMessage("steering"), ContextMessageOrigin.STEERING);
        AssistantMessage syntheticAssistant = ContextMessageOrigin.markSynthetic(
                new AssistantMessage("internal"), ContextMessageOrigin.INTERNAL_MESSAGE);
        UserMessage workflowInstruction = ContextMessageOrigin.markSynthetic(
                new UserMessage("workflow instruction"), ContextMessageOrigin.WORKFLOW_INSTRUCTION);
        List<BaseMessage> history = List.of(
                new UserMessage("u1"),
                new AssistantMessage("a1"),
                syntheticUser,
                syntheticAssistant,
                new UserMessage("u2"),
                new AssistantMessage("a2"),
                workflowInstruction);

        String formatted = formatChatHistory(executable, history);

        assertEquals(5, formatted.lines().count());
        assertTrue(formatted.startsWith("用户: u1"));
        assertTrue(formatted.contains("workflow instruction"));
        assertFalse(formatted.contains("steering"));
        assertFalse(formatted.contains("internal"));
    }

    @Test
    void formatChatHistoryReturnsEmptyWhenMaxTurnIsZero() {
        IntentDetectionExecutable executable = executableWithMaxTurn(0);

        String formatted = formatChatHistory(executable, threeRounds());

        assertEquals("", formatted);
    }

    private static List<BaseMessage> threeRounds() {
        return List.of(
                new UserMessage("u1"),
                new AssistantMessage("a1"),
                new UserMessage("u2"),
                new AssistantMessage("a2"),
                new UserMessage("u3"),
                new AssistantMessage("a3"));
    }

    private static IntentDetectionExecutable executableWithMaxTurn(int maxTurn) {
        IntentDetectionCompConfig config = new IntentDetectionCompConfig();
        config.setEnableHistory(true);
        config.setChatHistoryMaxTurn(maxTurn);
        return new IntentDetectionExecutable(config);
    }

    private static String formatChatHistory(IntentDetectionExecutable executable, List<BaseMessage> history) {
        try {
            Method method = IntentDetectionExecutable.class.getDeclaredMethod(
                    "formatChatHistory", List.class);
            method.setAccessible(true);
            return (String) method.invoke(executable, history);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }
}

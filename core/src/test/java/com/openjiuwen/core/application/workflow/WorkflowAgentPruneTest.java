/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.application.workflow;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.application.schema.ConstrainConfig;
import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Regression tests for workflow agent visible-message window pruning.
 */
class WorkflowAgentPruneTest {

    @Test
    void pruneVisibleMessagesKeepsSyntheticMessagesWhenUnderWindow() throws Exception {
        WorkflowAgent agent = agentWithMaxRounds(2);
        ModelContext context = new ContextEngine().createContext();
        UserMessage steering = ContextMessageOrigin.markSynthetic(
                new UserMessage("steering"), ContextMessageOrigin.STEERING);
        UserMessage user = new UserMessage("hello");
        AssistantMessage assistant = new AssistantMessage("reply");
        context.addMessages(List.of(steering, user, assistant)).toCompletableFuture().join();

        pruneVisibleMessages(agent, context);

        List<BaseMessage> messages = context.getMessages();
        assertEquals(3, messages.size());
        assertSame(steering, messages.get(0));
        assertSame(user, messages.get(1));
        assertSame(assistant, messages.get(2));
    }

    @Test
    void pruneVisibleMessagesBoundsHiddenMessagesEvenWhenVisibleUnderWindow() throws Exception {
        WorkflowAgent agent = agentWithMaxRounds(2);
        ModelContext context = new ContextEngine().createContext();
        List<BaseMessage> seed = new java.util.ArrayList<>();
        seed.add(new UserMessage("hello"));
        seed.add(new AssistantMessage("reply"));
        List<UserMessage> hidden = new java.util.ArrayList<>();
        for (int index = 0; index < 6; index++) {
            UserMessage steering = ContextMessageOrigin.markSynthetic(
                    new UserMessage("steering-" + index), ContextMessageOrigin.STEERING);
            hidden.add(steering);
            seed.add(steering);
        }
        context.addMessages(seed).toCompletableFuture().join();

        pruneVisibleMessages(agent, context);

        List<BaseMessage> messages = context.getMessages();
        assertEquals(6, messages.size());
        assertEquals("hello", messages.get(0).getContent());
        assertEquals("reply", messages.get(1).getContent());
        assertSame(hidden.get(2), messages.get(2));
        assertSame(hidden.get(5), messages.get(5));
    }

    @Test
    void pruneVisibleMessagesDropsSyntheticMessagesBeforeRetainedWindow() throws Exception {
        WorkflowAgent agent = agentWithMaxRounds(2);
        ModelContext context = new ContextEngine().createContext();
        UserMessage steering = ContextMessageOrigin.markSynthetic(
                new UserMessage("steering"), ContextMessageOrigin.STEERING);
        UserMessage first = new UserMessage("v1");
        UserMessage second = new UserMessage("v2");
        UserMessage third = new UserMessage("v3");
        AssistantMessage fourth = new AssistantMessage("v4");
        UserMessage fifth = new UserMessage("v5");
        context.addMessages(List.of(steering, first, second, third, fourth, fifth))
                .toCompletableFuture().join();

        pruneVisibleMessages(agent, context);

        List<BaseMessage> messages = context.getMessages();
        assertEquals(4, messages.size());
        assertSame(second, messages.get(0));
        assertSame(third, messages.get(1));
        assertSame(fourth, messages.get(2));
        assertSame(fifth, messages.get(3));
        assertEquals("v2", messages.get(0).getContent());
        assertEquals("v5", messages.get(3).getContent());
    }

    @Test
    void pruneVisibleMessagesKeepsOnlyRecentSyntheticMessagesInsideRetainedWindow() throws Exception {
        WorkflowAgent agent = agentWithMaxRounds(2);
        ModelContext context = new ContextEngine().createContext();
        UserMessage oldSteering = ContextMessageOrigin.markSynthetic(
                new UserMessage("old steering"), ContextMessageOrigin.STEERING);
        UserMessage first = new UserMessage("v1");
        UserMessage second = new UserMessage("v2");
        UserMessage third = new UserMessage("v3");
        UserMessage recentSteering = ContextMessageOrigin.markSynthetic(
                new UserMessage("recent steering"), ContextMessageOrigin.STEERING);
        AssistantMessage fourth = new AssistantMessage("v4");
        UserMessage fifth = new UserMessage("v5");
        context.addMessages(List.of(oldSteering, first, second, third,
                        recentSteering, fourth, fifth))
                .toCompletableFuture().join();

        pruneVisibleMessages(agent, context);

        List<BaseMessage> messages = context.getMessages();
        assertEquals(5, messages.size());
        assertSame(second, messages.get(0));
        assertSame(third, messages.get(1));
        assertSame(recentSteering, messages.get(2));
        assertSame(fourth, messages.get(3));
        assertSame(fifth, messages.get(4));
    }

    @Test
    void pruneVisibleMessagesBoundsTrailingHiddenSyntheticMessages() throws Exception {
        WorkflowAgent agent = agentWithMaxRounds(2);
        ModelContext context = new ContextEngine().createContext();
        List<BaseMessage> seed = new java.util.ArrayList<>();
        seed.add(new UserMessage("v1"));
        seed.add(new UserMessage("v2"));
        seed.add(new UserMessage("v3"));
        seed.add(new UserMessage("v4"));
        seed.add(new UserMessage("v5"));
        List<UserMessage> hidden = new java.util.ArrayList<>();
        for (int index = 0; index < 6; index++) {
            UserMessage steering = ContextMessageOrigin.markSynthetic(
                    new UserMessage("steering-" + index), ContextMessageOrigin.STEERING);
            hidden.add(steering);
            seed.add(steering);
        }
        context.addMessages(seed).toCompletableFuture().join();

        pruneVisibleMessages(agent, context);

        List<BaseMessage> messages = context.getMessages();
        assertEquals(8, messages.size());
        assertEquals("v2", messages.get(0).getContent());
        assertEquals("v5", messages.get(3).getContent());
        assertSame(hidden.get(2), messages.get(4));
        assertSame(hidden.get(5), messages.get(7));
    }

    private static WorkflowAgent agentWithMaxRounds(int maxRounds) {
        WorkflowAgentConfig config = WorkflowAgentConfig.builder()
                .id("prune-agent")
                .constrain(ConstrainConfig.builder().reservedMaxChatRounds(maxRounds).build())
                .build();
        return new WorkflowAgent(config);
    }

    private static void pruneVisibleMessages(WorkflowAgent agent, ModelContext context) throws Exception {
        Method method = WorkflowAgent.class.getDeclaredMethod("pruneVisibleMessages", ModelContext.class);
        method.setAccessible(true);
        method.invoke(agent, context);
    }
}

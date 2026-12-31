/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.context.SessionMemorySupport;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class ContextRoundBoundaryTest {

    @Test
    void groupCompletedApiRoundsRecognizesSingularToolCallAssistant() {
        AssistantMessage singular = new AssistantMessage();
        singular.setContent("");
        singular.setMetadata(new LinkedHashMap<>(Map.of("tool_call",
                Map.of("id", "tc-singular", "name", "test-tool", "arguments", "{}"))));
        List<BaseMessage> messages = List.of(
                new UserMessage("u"),
                singular,
                new ToolMessage("result", "tc-singular")
        );
        List<SessionMemorySupport.ApiRound> rounds = SessionMemorySupport.groupCompletedApiRounds(messages);
        assertThat(rounds).hasSize(1);
        assertThat(rounds.get(0).start()).isZero();
        assertThat(rounds.get(0).end()).isEqualTo(3);
    }

    @Test
    void apiRoundIgnoresTrailingSyntheticUser() {
        UserMessage question = new UserMessage("q");
        AssistantMessage answer = new AssistantMessage("a");
        UserMessage steering = ContextMessageOrigin.markSynthetic(
                new UserMessage("[STEERING] change direction"), ContextMessageOrigin.STEERING);
        assertThat(ContextProcessor.apiRound(List.of(question, answer, steering))).isTrue();
        assertThat(ContextProcessor.apiRound(List.of(question, answer))).isTrue();
        assertThat(ContextProcessor.apiRound(List.of(question, steering))).isFalse();
    }

    @Test
    void groupCompletedApiRoundsToleratesToolCallWithBlankId() {
        AssistantMessage missingId = new AssistantMessage();
        missingId.setContent("");
        missingId.setMetadata(new LinkedHashMap<>(Map.of("tool_call",
                Map.of("id", " ", "name", "test-tool", "arguments", "{}"))));
        List<BaseMessage> messages = List.of(
                new UserMessage("u"),
                missingId,
                new ToolMessage("result", "tc-unknown")
        );
        List<SessionMemorySupport.ApiRound> rounds = SessionMemorySupport.groupCompletedApiRounds(messages);
        assertThat(rounds).hasSize(1);
        assertThat(rounds.get(0).start()).isZero();
        assertThat(rounds.get(0).end()).isEqualTo(2);
    }

    @Test
    void apiRoundToleratesTrailingNullMessage() {
        List<BaseMessage> messages = new ArrayList<>();
        messages.add(new UserMessage("q"));
        messages.add(new AssistantMessage("a"));
        messages.add(null);

        assertThat(ContextProcessor.apiRound(messages)).isFalse();
    }
}

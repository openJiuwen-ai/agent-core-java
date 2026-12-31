/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.delivery;

import com.openjiuwen.harness.superagent.api.spi.DeliveryActor;
import com.openjiuwen.harness.superagent.api.spi.UserDeliveryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class DeliveryDispatcherTest {

    private UserDeliveryPort port;
    private DeliveryDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        port = mock(UserDeliveryPort.class);
        dispatcher = new DeliveryDispatcher(port, new ChannelResponsePolicy());
    }

    @Test
    void workerMessageUsesResultSourceActorAndStableRecId() {
        boolean accepted = dispatcher.deliver(new DeliveryDispatcher.DeliverySpec(
                "im.feishu", "session-1", "chat-1", "task finished", "w1", true, null, null));

        UserDeliveryPort.DeliveryMessage message = captureSingle();
        assertThat(accepted).isTrue();
        assertThat(message.channelId()).isEqualTo("im.feishu");
        assertThat(message.sessionId()).isEqualTo("session-1");
        assertThat(message.targetId()).isEqualTo("chat-1");
        assertThat(message.text()).isEqualTo("task finished");
        assertThat(message.source()).isEqualTo(DeliveryDispatcher.SOURCE_RESULT);
        assertThat(message.workerId()).isEqualTo("w1");
        assertThat(message.isFinalReply()).isTrue();
        assertThat(message.actor()).isEqualTo(DeliveryActor.worker("w1", "w1"));
        assertThat(message.proactiveRecId()).isEqualTo("w1#1");
    }

    @Test
    void masterReplyUsesReplySourceAndMasterActor() {
        boolean accepted = dispatcher.deliver(new DeliveryDispatcher.DeliverySpec(
                "web.console", "session-2", "console", "reply text", null, true, null, null));

        UserDeliveryPort.DeliveryMessage message = captureSingle();
        assertThat(accepted).isTrue();
        assertThat(message.source()).isEqualTo(DeliveryDispatcher.SOURCE_REPLY);
        assertThat(message.workerId()).isNull();
        assertThat(message.actor()).isEqualTo(DeliveryActor.master());
        assertThat(message.proactiveRecId()).isNull();
    }

    @Test
    void resultSequenceProducesDistinctRecIds() {
        dispatcher.deliver(spec("web.console", "session", "target", "one", "w1", false));
        dispatcher.deliver(spec("web.console", "session", "target", "two", "w1", false));

        ArgumentCaptor<UserDeliveryPort.DeliveryMessage> captor =
                ArgumentCaptor.forClass(UserDeliveryPort.DeliveryMessage.class);
        verify(port, times(2)).deliver(captor.capture());

        assertThat(captor.getAllValues()).extracting(UserDeliveryPort.DeliveryMessage::proactiveRecId)
                .containsExactly("w1#1", "w1#2");
    }

    @Test
    void explicitProactiveIdAndActorArePreserved() {
        DeliveryActor actor = DeliveryActor.team("team-1", "release-team");

        dispatcher.deliver(new DeliveryDispatcher.DeliverySpec(
                "github.pr", "session", "pr-7", "ready for review", "w1", true, actor, "task-7#3"));

        UserDeliveryPort.DeliveryMessage message = captureSingle();
        assertThat(message.source()).isEqualTo(DeliveryDispatcher.SOURCE_RESULT);
        assertThat(message.proactiveRecId()).isEqualTo("task-7#3");
        assertThat(message.actor()).isEqualTo(actor);
        assertThat(message.workerId()).isEqualTo("w1");
        assertThat(message.isFinalReply()).isTrue();
    }

    @Test
    void explicitActorIsForwardedForReplies() {
        dispatcher.deliver(new DeliveryDispatcher.DeliverySpec(
                "web.console", "session", "target", "done", null, true, DeliveryActor.master(), null));

        UserDeliveryPort.DeliveryMessage message = captureSingle();
        assertThat(message.actor()).isEqualTo(DeliveryActor.master());
        assertThat(message.source()).isEqualTo(DeliveryDispatcher.SOURCE_REPLY);
    }

    @Test
    void channelPolicyShapesTextBeforeHandingItToPort() {
        DeliveryDispatcher limited = new DeliveryDispatcher(port, new ChannelResponsePolicy(5, Map.of()));

        boolean accepted = limited.deliver(spec(
                "im.feishu", "session", "target", "w1 w2 w3 w4 w5 w6 w7", null, false));

        UserDeliveryPort.DeliveryMessage message = captureSingle();
        assertThat(accepted).isTrue();
        assertThat(message.text()).isEqualTo("w1 w2 w3 w4 w5" + ChannelResponsePolicy.TRUNCATION_SUFFIX);
        assertThat(message.isFinalReply()).isFalse();
    }

    @Test
    void hostSanitizerRunsBeforeDeliveryShaping() {
        String raw = "answer\n<memory-context>\ninternal recall\n</memory-context>\nvisible";
        UnaryOperator<String> stripMemoryContext =
                text -> text == null ? null : text.replaceAll("(?s)<memory-context>.*?</memory-context>", "");
        UserDeliveryPort sanitizedPort = mock(UserDeliveryPort.class);
        DeliveryDispatcher sanitized = new DeliveryDispatcher(sanitizedPort, new ChannelResponsePolicy(),
                stripMemoryContext);

        sanitized.deliver(spec("web.console", "session", "target", raw, null, true));
        String shaped = captureSingle(sanitizedPort).text();
        assertThat(shaped).contains("answer").contains("visible");
        assertThat(shaped).doesNotContain("memory-context").doesNotContain("internal recall");

        dispatcher.deliver(spec("web.console", "session", "target", raw, null, true));
        String defaultShaped = captureSingle(port).text();
        assertThat(defaultShaped).contains("memory-context");
    }

    @Test
    void nullTextIsDeliveredAsEmpty() {
        dispatcher.deliver(spec("web.console", "session", "target", null, null, true));

        assertThat(captureSingle().text()).isEmpty();
    }

    @Test
    void nullPolicyFallsBackToDefaultPolicy() {
        DeliveryDispatcher defaults = new DeliveryDispatcher(port, null);
        StringBuilder text = new StringBuilder();
        for (int index = 1; index <= 120; index++) {
            if (index > 1) {
                text.append(' ');
            }
            text.append("word").append(index);
        }

        defaults.deliver(spec("im.feishu", "session", "target", text.toString(), null, true));

        assertThat(captureSingle().text()).endsWith(ChannelResponsePolicy.TRUNCATION_SUFFIX);
    }

    @Test
    void portFailureIsReportedAsFalse() {
        doThrow(new IllegalStateException("transport down")).when(port).deliver(any());

        boolean accepted = dispatcher.deliver(
                spec("web.console", "session", "target", "text", null, true));

        assertThat(accepted).isFalse();
        verify(port).deliver(any());
    }

    private UserDeliveryPort.DeliveryMessage captureSingle(UserDeliveryPort captured) {
        ArgumentCaptor<UserDeliveryPort.DeliveryMessage> captor =
                ArgumentCaptor.forClass(UserDeliveryPort.DeliveryMessage.class);
        verify(captured).deliver(captor.capture());
        List<UserDeliveryPort.DeliveryMessage> messages = captor.getAllValues();
        assertThat(messages).hasSize(1);
        return messages.get(0);
    }

    private UserDeliveryPort.DeliveryMessage captureSingle() {
        return captureSingle(port);
    }

    private static DeliveryDispatcher.DeliverySpec spec(String channelId, String sessionId, String targetId,
            String text, String workerId, boolean isFinalReply) {
        return new DeliveryDispatcher.DeliverySpec(
                channelId, sessionId, targetId, text, workerId, isFinalReply, null, null);
    }
}

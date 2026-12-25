/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agentteams.agent.coordination.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.agentteams.TeamConstants;
import com.openjiuwen.agentteams.agent.coordination.DispatcherHost;
import com.openjiuwen.agentteams.agent.coordination.TeamAgentBlueprint;
import com.openjiuwen.agentteams.agent.coordination.TeamInfra;
import com.openjiuwen.agentteams.tools.TeamMessage;
import com.openjiuwen.agentteams.tools.TeamMessageManager;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

/**
 * Verifies mailbox delivery keeps real-user messages distinct from internal coordination messages.
 */
class MessageHandlerOriginTest {

    @Test
    void processUnreadMessagesKeepsUserSenderRealAndMarksPeersInternal() {
        TeamMessageManager manager = mock(TeamMessageManager.class);
        TeamMessage fromUser = TeamMessage.builder()
                .messageId("msg-user")
                .fromMemberName(TeamConstants.USER_PSEUDO_MEMBER_NAME)
                .toMemberName("worker")
                .content("user task")
                .timestamp(1L)
                .build();
        TeamMessage fromPeer = TeamMessage.builder()
                .messageId("msg-peer")
                .fromMemberName("lead")
                .toMemberName("worker")
                .content("peer task")
                .timestamp(2L)
                .build();
        when(manager.getMessages("worker", true))
                .thenReturn(List.of(fromUser, fromPeer))
                .thenReturn(List.of());
        when(manager.getBroadcastMessages(true)).thenReturn(List.of());
        DispatcherHost host = mock(DispatcherHost.class);
        MessageHandler handler = new MessageHandler(host, new TeamAgentBlueprint(null, null),
                new TeamInfra(null, null, null, manager), null);

        handler.processUnreadMessages("worker", false);

        ArgumentCaptor<String> origins = ArgumentCaptor.forClass(String.class);
        verify(host, times(2)).deliverInput(org.mockito.ArgumentMatchers.anyString(), eq(false), origins.capture());
        assertThat(origins.getAllValues())
                .containsExactly(ContextMessageOrigin.INTERNAL_MESSAGE, null);
    }
}

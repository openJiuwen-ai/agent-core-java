/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agentteams.agent.coordination.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.openjiuwen.agentteams.agent.coordination.DispatcherHost;
import com.openjiuwen.agentteams.agent.coordination.InnerEventMessage;
import com.openjiuwen.agentteams.agent.coordination.InnerEventType;
import com.openjiuwen.agentteams.agent.coordination.TeamAgentBlueprint;
import com.openjiuwen.agentteams.agent.coordination.TeamInfra;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Verifies user input handling tolerates a null content payload.
 */
class AgentLifecycleHandlerOriginTest {

    @Test
    void onUserInputDeliversEmptyStringWhenContentIsNull() {
        DispatcherHost host = mock(DispatcherHost.class);
        AgentLifecycleHandler handler = new AgentLifecycleHandler(host,
                new TeamAgentBlueprint(null, null), new TeamInfra(null, null, null, null), null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", null);
        InnerEventMessage event = InnerEventMessage.builder()
                .eventType(InnerEventType.USER_INPUT)
                .payload(payload)
                .build();

        handler.onUserInput(event);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(host).deliverInput(captor.capture());
        assertThat(captor.getValue()).isEqualTo("");
    }

    @Test
    void onUserInputForwardsMessageOriginFromPayload() {
        DispatcherHost host = mock(DispatcherHost.class);
        AgentLifecycleHandler handler = new AgentLifecycleHandler(host,
                new TeamAgentBlueprint(null, null), new TeamInfra(null, null, null, null), null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "internal task");
        payload.put(ContextMessageOrigin.METADATA_KEY, ContextMessageOrigin.INTERNAL_MESSAGE);
        InnerEventMessage event = InnerEventMessage.builder()
                .eventType(InnerEventType.USER_INPUT)
                .payload(payload)
                .build();

        handler.onUserInput(event);

        verify(host).deliverInput("internal task", true, ContextMessageOrigin.INTERNAL_MESSAGE);
        verifyNoMoreInteractions(host);
    }
}

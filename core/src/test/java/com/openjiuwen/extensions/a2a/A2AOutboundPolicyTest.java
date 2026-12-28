/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.a2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Verifies that a refused outbound call never reaches the transport. */
class A2AOutboundPolicyTest {

    /** Transport that records every call it receives. */
    private static final class RecordingTransport implements A2AClient.A2AClientTransport {
        private final List<String> calls = new ArrayList<>();

        @Override
        public A2AClient.A2AEventStream sendMessage(A2ATransformer.SendMessageRequest request) {
            calls.add("send");
            return new A2AClient.A2AEventStream() {
                @Override
                public boolean hasNext() {
                    return false;
                }

                @Override
                public Object next() {
                    throw new IllegalStateException("no event");
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public CompletionStage<Object> cancelTask(A2AClient.CancelTaskRequest request) {
            calls.add("cancel");
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> close() {
            return CompletableFuture.completedFuture(null);
        }
    }

    private static A2AClient client(A2AClient.A2AClientTransport transport, Map<String, Object> card) {
        return new A2AClient(card, false, (config, ignoredCard) -> transport);
    }

    @Test
    void withoutAPolicyEveryCallReachesTheTransport() {
        RecordingTransport transport = new RecordingTransport();
        A2AClient client = client(transport, Map.of("id", "remote-1"));

        client.invoke(Map.of("message", "hello"));
        client.cancelTask("task-1").toCompletableFuture().join();

        assertEquals(List.of("send", "cancel"), transport.calls);
        assertTrue(client.getOutboundPolicy() == A2AOutboundPolicy.ALLOW_ALL);
    }

    @Test
    void aRefusedCallStopsBeforeTheTransport() {
        RecordingTransport transport = new RecordingTransport();
        Map<String, Object> card = Map.of("id", "remote-1");
        List<String> seen = new ArrayList<>();
        A2AClient client = client(transport, card)
                .setOutboundPolicy((operation, policyCard) -> {
                    seen.add(operation + ":" + ((Map<?, ?>) policyCard).get("id"));
                    return "tasks/cancel".equals(operation);
                });

        assertThrows(A2AAccessDeniedException.class, () -> client.invoke(Map.of("message", "hello")));
        assertThrows(A2AAccessDeniedException.class, () -> client.stream(Map.of("message", "hello")));
        client.cancelTask("task-1").toCompletableFuture().join();

        assertEquals(List.of("message/send:remote-1", "message/send:remote-1", "tasks/cancel:remote-1"), seen,
                "the policy decides again for every call and sees the remote agent's card");
        assertEquals(List.of("cancel"), transport.calls, "a refused call never reaches the transport");
    }

    @Test
    void aNullPolicyPermitsEverythingAgain() {
        A2AClient client = client(new RecordingTransport(), null).setOutboundPolicy((operation, card) -> false);

        client.setOutboundPolicy(null);

        assertTrue(client.getOutboundPolicy() == A2AOutboundPolicy.ALLOW_ALL);
    }
}

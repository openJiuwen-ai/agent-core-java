/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.extensions.a2a.A2AClient.A2AClientTransport;
import com.openjiuwen.extensions.a2a.A2AAgentCardAdapter.AgentCapabilities;
import com.openjiuwen.extensions.a2a.A2AAgentCardAdapter.AgentInterface;
import com.openjiuwen.extensions.a2a.A2AAgentCardAdapter.A2aAgentCard;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Verifies the JSON-RPC binding of the default client transport against a small A2A endpoint: the method
 * names and parameters of the protocol, the reading of server-sent events, task polling, cancellation and
 * the refusal of an error answer.
 */
class JsonRpcA2aClientFactoryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String endpoint;
    private final List<String> methods = new ArrayList<>();
    private final List<Map<String, Object>> requests = new ArrayList<>();
    private volatile String answer;
    private volatile String streamAnswer;
    private volatile String taskAnswer;

    @BeforeEach
    void startEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a/jsonrpc", exchange -> {
            Map<String, Object> request = MAPPER.readValue(exchange.getRequestBody(), Map.class);
            String method = String.valueOf(request.get("method"));
            methods.add(method);
            requests.add(request);
            String body;
            String type = "application/json";
            if ("message/stream".equals(method)) {
                body = streamAnswer;
                type = "text/event-stream";
            } else if ("tasks/get".equals(method)) {
                body = taskAnswer;
            } else {
                body = answer;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", type);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a/jsonrpc";
    }

    @AfterEach
    void stopEndpoint() {
        server.stop(0);
    }

    @Test
    void aMessageGoesToMessageSendAndTheResultIsTheEvent() {
        answer = envelope(Map.of("kind", "message", "messageId", "m-1", "role", "agent"));
        A2AClientTransport transport = factory(false, false);

        A2AClient.A2AEventStream stream = transport.sendMessage(new A2ATransformer.SendMessageRequest());

        assertThat(methods).containsExactly("message/send");
        assertThat(requests.get(0)).containsEntry("jsonrpc", "2.0").containsKey("id");
        assertThat(requests.get(0).get("params")).isInstanceOf(Map.class);
        assertThat(events(stream)).containsExactly(Map.of("kind", "message", "messageId", "m-1", "role", "agent"));
    }

    @Test
    void aStreamingAgentIsAskedWithMessageStreamAndItsEventsAreRead() {
        streamAnswer = "data: {\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"task\",\"id\":\"t-1\","
                + "\"status\":{\"state\":\"working\"}}}\n\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"message\",\"messageId\":\"m-2\"}}\n\n"
                + "data: [DONE]\n\n";
        A2AClientTransport transport = factory(false, true);

        List<Object> events = events(transport.sendMessage(new A2ATransformer.SendMessageRequest()));

        assertThat(methods).containsExactly("message/stream");
        assertThat(events).hasSize(2);
        assertThat(events.get(0)).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("kind", "task").containsEntry("id", "t-1");
        assertThat(events.get(1)).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("kind", "message");
    }

    @Test
    void anUnfinishedTaskIsReadAgainUntilItIsDoneWhenPollingIsOn() {
        answer = envelope(Map.of("kind", "task", "id", "t-9", "status", Map.of("state", "working")));
        taskAnswer = envelope(Map.of("kind", "task", "id", "t-9", "status", Map.of("state", "completed")));
        A2AClientTransport transport = factory(true, false);

        List<Object> events = events(transport.sendMessage(new A2ATransformer.SendMessageRequest()));

        assertThat(methods).containsExactly("message/send", "tasks/get");
        assertThat(requests.get(1).get("params")).isEqualTo(Map.of("id", "t-9"));
        assertThat(events).hasSize(2);
        assertThat(events.get(1)).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("status", Map.of("state", "completed"));
    }

    @Test
    void aFinishedTaskIsNotPolledAndPollingOffNeverPolls() {
        answer = envelope(Map.of("kind", "task", "id", "t-9", "status", Map.of("state", "completed")));
        events(factory(true, false).sendMessage(new A2ATransformer.SendMessageRequest()));
        answer = envelope(Map.of("kind", "task", "id", "t-9", "status", Map.of("state", "working")));
        events(factory(false, false).sendMessage(new A2ATransformer.SendMessageRequest()));

        assertThat(methods).containsExactly("message/send", "message/send");
    }

    @Test
    void aTaskIsCancelledWithItsId() {
        answer = envelope(Map.of("kind", "task", "id", "t-4", "status", Map.of("state", "canceled")));

        Object cancelled = factory(false, false).cancelTask(new A2AClient.CancelTaskRequest("t-4"))
                .toCompletableFuture().join();

        assertThat(methods).containsExactly("tasks/cancel");
        assertThat(requests.get(0).get("params")).isEqualTo(Map.of("id", "t-4"));
        assertThat(cancelled).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("id", "t-4");
    }

    @Test
    void anErrorAnswerAndAMissingEndpointAreRefused() {
        answer = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
        A2AClientTransport transport = factory(false, false);

        assertThatThrownBy(() -> transport.sendMessage(new A2ATransformer.SendMessageRequest()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("-32601")
                .hasMessageContaining("Method not found");
        assertThatThrownBy(() -> new JsonRpcA2aClientFactory().create(new A2AClient.ClientConfig(), null)
                .sendMessage(new A2ATransformer.SendMessageRequest()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("endpoint URL");
    }

    private A2AClientTransport factory(boolean polling, boolean streaming) {
        A2aAgentCard card = new A2aAgentCard("remote", "a remote agent", new AgentCapabilities(streaming, false),
                List.of("text"), List.of("text"));
        card.getSupportedInterfaces().add(new AgentInterface(endpoint, "JSONRPC", "1.0"));
        A2AClient.ClientConfig config = new A2AClient.ClientConfig();
        config.setPolling(polling);
        return new JsonRpcA2aClientFactory().create(config, card);
    }

    private static String envelope(Map<String, Object> result) {
        try {
            return MAPPER.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "1", "result", result));
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static List<Object> events(A2AClient.A2AEventStream stream) {
        List<Object> events = new ArrayList<>();
        stream.forEachRemaining(events::add);
        return events;
    }
}

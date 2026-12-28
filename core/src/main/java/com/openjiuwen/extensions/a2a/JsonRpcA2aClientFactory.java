/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.a2a;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.extensions.a2a.A2AClient.A2AClientFactory;
import com.openjiuwen.extensions.a2a.A2AAgentCardAdapter.A2aAgentCard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Stream;

/**
 * Speaks the JSON-RPC binding of A2A to a remote agent over HTTP.
 *
 * <p>This is the transport {@link A2AClient} uses when no other is configured. It takes the place of the
 * client factory of the Python {@code a2a} SDK: a message goes to {@code message/stream} when the card of
 * the remote agent says it streams, and the server-sent events of the answer become the events of the
 * stream; otherwise the message goes to {@code message/send}. With polling switched on, a task the answer
 * leaves unfinished is read again with {@code tasks/get} until it reaches a terminal state. A task is
 * cancelled with {@code tasks/cancel}.</p>
 *
 * <p>The events of a streaming answer are read in full before the stream is handed out; the stream of the
 * client is an iterator, not a push.</p>
 *
 * @since 0.1.19
 */
public final class JsonRpcA2aClientFactory implements A2AClientFactory {
    /**
     * JSON-RPC method of a non-streaming message.
     */
    static final String METHOD_SEND = "message/send";

    /**
     * JSON-RPC method of a streaming message.
     */
    static final String METHOD_STREAM = "message/stream";

    /**
     * JSON-RPC method that reads a task.
     */
    static final String METHOD_GET_TASK = "tasks/get";

    /**
     * JSON-RPC method that cancels a task.
     */
    static final String METHOD_CANCEL_TASK = "tasks/cancel";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {
    };
    private static final Set<String> TERMINAL_STATES = Set.of("completed", "failed", "canceled", "cancelled",
            "rejected");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final int MAX_POLLS = 120;

    @Override
    public A2AClient.A2AClientTransport create(A2AClient.ClientConfig config, Object card) {
        HttpClient httpClient = config != null && config.getHttpClient() != null
                ? config.getHttpClient() : HttpClient.newHttpClient();
        Map<String, String> authHeaders = config != null && config.getAuthHeaders() != null
                ? config.getAuthHeaders() : Map.of();
        boolean isPolling = config != null && config.isPolling();
        boolean isStreaming = card instanceof A2aAgentCard a2aCard && a2aCard.getCapabilities() != null
                && a2aCard.getCapabilities().isStreaming();
        String endpoint = null;
        if (card instanceof A2aAgentCard a2aCard && a2aCard.getSupportedInterfaces() != null
                && !a2aCard.getSupportedInterfaces().isEmpty()) {
            endpoint = a2aCard.getSupportedInterfaces().get(0).getUrl();
        }
        return new Transport(httpClient, endpoint, authHeaders, isPolling, isStreaming);
    }

    /**
     * The JSON-RPC transport to one endpoint.
     */
    static final class Transport implements A2AClient.A2AClientTransport {
        private final HttpClient httpClient;
        private final String endpoint;
        private final Map<String, String> authHeaders;
        private final boolean isPolling;
        private final boolean isStreaming;

        Transport(HttpClient httpClient, String endpoint, Map<String, String> authHeaders, boolean isPolling,
                boolean isStreaming) {
            this.httpClient = httpClient;
            this.endpoint = endpoint;
            this.authHeaders = authHeaders == null ? Map.of() : Map.copyOf(authHeaders);
            this.isPolling = isPolling;
            this.isStreaming = isStreaming;
        }

        @Override
        public A2AClient.A2AEventStream sendMessage(A2ATransformer.SendMessageRequest request) {
            Map<String, Object> params = A2ATransformer.fromA2aRequest(request);
            if (isStreaming) {
                return new A2AClient.ListEventStream(postStream(METHOD_STREAM, params));
            }
            Map<String, Object> response = post(METHOD_SEND, params);
            Object result = response.get("result");
            List<Object> events = new ArrayList<>();
            events.add(result == null ? Map.of() : result);
            if (isPolling) {
                followTask(result, events);
            }
            return new A2AClient.ListEventStream(events);
        }

        @Override
        public CompletionStage<Object> cancelTask(A2AClient.CancelTaskRequest request) {
            String id = request == null || request.getId() == null ? "" : request.getId();
            return CompletableFuture.completedFuture(post(METHOD_CANCEL_TASK, Map.of("id", id)).get("result"));
        }

        @Override
        public CompletionStage<Void> close() {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Reads a task that is not finished yet again, until it reaches a terminal state.
         *
         * @param result result of the message or task
         * @param events list receiving the events
         */
        private void followTask(Object result, List<Object> events) {
            Object current = result;
            for (int poll = 0; poll < MAX_POLLS && isUnfinishedTask(current); poll++) {
                sleep();
                Map<String, Object> response = post(METHOD_GET_TASK,
                        Map.of("id", field(current, "id").map(String::valueOf).orElse("null")));
                current = response.get("result");
                events.add(current == null ? Map.of() : current);
            }
        }

        private static boolean isUnfinishedTask(Object result) {
            if (!(result instanceof Map<?, ?> task) || !"task".equals(field(task, "kind").orElse(null))
                    || field(task, "id").isEmpty()) {
                return false;
            }
            String state = field(task, "status").flatMap(status -> field(status, "state"))
                    .map(String::valueOf).orElse("null").toLowerCase(Locale.ROOT);
            return !TERMINAL_STATES.contains(state);
        }

        private static Optional<Object> field(Object value, String key) {
            return value instanceof Map<?, ?> map ? Optional.ofNullable(map.get(key)) : Optional.empty();
        }

        private Map<String, Object> post(String method, Object params) {
            HttpRequest.Builder builder = requestBuilder("application/json", method, params);
            HttpResponse<String> response;
            try {
                response = httpClient.send(builder.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException error) {
                // Cooperative cancel propagation is handled by callers via a stop flag.
                throw new IllegalStateException("A2A JSON-RPC call interrupted", error);
            } catch (IOException error) {
                throw new IllegalStateException("A2A JSON-RPC call failed: " + error.getMessage(), error);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("A2A JSON-RPC call failed with status " + response.statusCode()
                        + ": " + response.body());
            }
            Map<String, Object> body = read(response.body());
            Object error = body.get("error");
            if (error instanceof Map<?, ?> failure) {
                throw jsonRpcError(failure);
            }
            return body;
        }

        private HttpRequest.Builder requestBuilder(String accept, String method, Object params) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("jsonrpc", "2.0");
            payload.put("id", nextRequestId());
            payload.put("method", method);
            payload.put("params", params);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(requireEndpoint()))
                    .header("Content-Type", "application/json")
                    .header("Accept", accept)
                    .timeout(TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(write(payload), StandardCharsets.UTF_8));
            authHeaders.forEach(builder::header);
            return builder;
        }

        /**
         * Sends a message and reads the server-sent events of the answer.
         *
         * @param method JSON-RPC method name
         * @param params JSON-RPC parameters
         * @return the events of the answer
         */
        private List<Object> postStream(String method, Object params) {
            HttpRequest.Builder builder = requestBuilder("text/event-stream", method, params);
            HttpResponse<Stream<String>> response;
            try {
                response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofLines());
            } catch (InterruptedException error) {
                throw new IllegalStateException("A2A JSON-RPC call interrupted", error);
            } catch (IOException error) {
                throw new IllegalStateException("A2A JSON-RPC call failed: " + error.getMessage(), error);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("A2A JSON-RPC call failed with status " + response.statusCode());
            }
            String mediaType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            try (Stream<String> lines = response.body()) {
                return readStreamEvents(lines, mediaType.contains("text/event-stream"));
            } catch (IOException error) {
                throw new IllegalStateException("A2A event stream cannot be read: " + error.getMessage(), error);
            }
        }

        private static List<Object> readStreamEvents(Stream<String> lines, boolean isEventStream)
                throws IOException {
            List<Object> events = new ArrayList<>();
            if (!isEventStream) {
                // An agent that does not stream answers with a single JSON-RPC response.
                StringBuilder body = new StringBuilder();
                lines.forEach(line -> body.append(line).append('\n'));
                Map<String, Object> parsed = read(body.toString());
                Object error = parsed.get("error");
                if (error instanceof Map<?, ?> failure) {
                    throw jsonRpcError(failure);
                }
                events.add(parsed.getOrDefault("result", Map.of()));
                return events;
            }
            for (Iterator<String> iterator = lines.iterator(); iterator.hasNext();) {
                String line = iterator.next();
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring("data:".length()).trim();
                if (!data.isEmpty() && !"[DONE]".equals(data)) {
                    events.add(parseStreamEvent(data));
                }
            }
            return events;
        }

        private static Object parseStreamEvent(String data) throws IOException {
            Object event = MAPPER.readValue(data, Object.class);
            if (event instanceof Map<?, ?> envelope && envelope.get("result") != null
                    && envelope.containsKey("jsonrpc")) {
                // A JSON-RPC envelope wraps each event of the stream.
                Object error = envelope.get("error");
                if (error instanceof Map<?, ?> failure) {
                    throw jsonRpcError(failure);
                }
                return envelope.get("result");
            }
            return event;
        }

        private static IllegalStateException jsonRpcError(Map<?, ?> failure) {
            return new IllegalStateException("A2A JSON-RPC error "
                    + field(failure, "code").map(String::valueOf).orElse("null") + ": "
                    + field(failure, "message").map(String::valueOf).orElse("null"));
        }

        private String requireEndpoint() {
            if (endpoint == null || endpoint.isBlank()) {
                throw new IllegalStateException("A2A endpoint URL is not configured on the agent card");
            }
            return endpoint;
        }

        private static void sleep() {
            try {
                Thread.sleep(POLL_INTERVAL.toMillis());
            } catch (InterruptedException error) {
                // The propagated exception ends polling, so no explicit thread interrupt is needed.
                throw new IllegalStateException("A2A task polling interrupted", error);
            }
        }

        private static String nextRequestId() {
            return "ojw-" + UUID.randomUUID();
        }

        private static String write(Object value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (IOException error) {
                throw new IllegalArgumentException("A2A request cannot be serialized", error);
            }
        }

        private static Map<String, Object> read(String value) {
            try {
                return value == null || value.isBlank() ? new LinkedHashMap<>() : MAPPER.readValue(value, OBJECT);
            } catch (IOException error) {
                throw new IllegalStateException("A2A response is not a JSON-RPC object", error);
            }
        }
    }
}

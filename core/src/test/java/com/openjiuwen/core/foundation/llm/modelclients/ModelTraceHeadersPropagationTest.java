/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Request-level trace headers reach the outbound request on clients that support them, and clients
 * without support keep their existing explicit-header validation.
 *
 * @since 0.1.19
 */
class ModelTraceHeadersPropagationTest {
    private static final String TRACE_PARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    private static final Map<String, String> TRACE_HEADERS = Map.of("traceparent", TRACE_PARENT);

    @Test
    void openAiClient_invoke_sendsTraceHeaders() throws Exception {
        try (MockModelServer server = new MockModelServer(jsonResponse())) {
            OpenAIModelClient client = openAiClient(server.baseUrl());

            client.invoke(List.of(new UserMessage("hello")), optionsWith(TRACE_HEADERS))
                    .toCompletableFuture().join();

            assertThat(server.header("traceparent")).isEqualTo(TRACE_PARENT);
        }
    }

    @Test
    void openAiClient_stream_sendsTraceHeaders() throws Exception {
        try (MockModelServer server = new MockModelServer(streamResponse())) {
            OpenAIModelClient client = openAiClient(server.baseUrl());

            client.stream(List.of(new UserMessage("hello")), optionsWith(TRACE_HEADERS))
                    .forEachRemaining(chunk -> { });

            assertThat(server.header("traceparent")).isEqualTo(TRACE_PARENT);
        }
    }

    @Test
    void deepSeekClient_reportsNoHeaderSupportAndKeepsExplicitValidation() {
        DeepSeekModelClient client = new DeepSeekModelClient(requestConfig(), clientConfig("http://127.0.0.1:1"));

        assertThat(client.supportsRequestHeaders()).isFalse();
        assertThatThrownBy(() -> client.invoke(List.of(new UserMessage("hello")), optionsWith(TRACE_HEADERS)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void dashScopeClient_reportsNoHeaderSupportAndKeepsExplicitValidation() {
        DashScopeModelClient client = new DashScopeModelClient(requestConfig(), clientConfig("http://127.0.0.1:1"));

        assertThat(client.supportsRequestHeaders()).isFalse();
        assertThatThrownBy(() -> client.invoke(List.of(new UserMessage("hello")), optionsWith(TRACE_HEADERS)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private static ModelInvokeOptions optionsWith(Map<String, String> requestHeaders) {
        return ModelInvokeOptions.builder().model("test-model").requestHeaders(requestHeaders).build();
    }

    private static OpenAIModelClient openAiClient(String apiBase) {
        return new OpenAIModelClient(requestConfig(),
                ModelClientConfig.builder()
                        .clientProvider(ProviderType.OPEN_AI)
                        .apiKey("sk-test")
                        .apiBase(apiBase)
                        .verifySsl(false)
                        .build());
    }

    private static ModelRequestConfig requestConfig() {
        return ModelRequestConfig.builder().modelName("test-model").build();
    }

    private static ModelClientConfig clientConfig(String apiBase) {
        return ModelClientConfig.builder()
                .apiKey("sk-test")
                .apiBase(apiBase)
                .verifySsl(false)
                .build();
    }

    private static String jsonResponse() {
        return "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private static String streamResponse() {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\ndata: [DONE]";
    }

    private static final class MockModelServer implements AutoCloseable {
        private final HttpServer server;

        private final String responseBody;

        private volatile Map<String, String> lastHeaders = Map.of();

        private MockModelServer(String responseBody) throws IOException {
            this.responseBody = responseBody;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/chat/completions", this::handle);
            this.server.start();
        }

        private String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private String header(String name) {
            return lastHeaders.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
        }

        private void handle(HttpExchange exchange) throws IOException {
            exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (!values.isEmpty()) {
                    headers.put(name, values.get(0));
                }
            });
            lastHeaders = headers;
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}

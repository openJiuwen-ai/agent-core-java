/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.exception.ValidationError;
import com.openjiuwen.core.foundation.llm.model_clients.OpenAiCompatibleModelClient;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class OpenAiCompatibleModelClientTest {
    @Test
    void invokeAppliesConfiguredHeadersAndAllowsAuthorizationOverride() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> traceHeader = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            traceHeader.set(exchange.getRequestHeaders().getFirst("X-Trace"));
            writeJson(exchange, "{\"choices\":[{\"message\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        server.start();

        try {
            ModelClientConfig clientConfig = ModelClientConfig.builder().clientProvider("OpenAI").apiKey("sk-test")
                    .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .headers(Map.of("Authorization", "Basic custom", "X-Trace", "trace-123")).build();
            ModelRequestConfig requestConfig = ModelRequestConfig.builder().modelName("test-model").build();

            Model model = new Model(clientConfig, requestConfig);
            AssistantMessage response =
                model.invoke(List.of(new UserMessage("hello")), null, null, null, null, null, null, null, null, null);

            assertEquals("ok", response.getContentAsString());
            assertEquals("Basic custom", authorization.get());
            assertEquals("trace-123", traceHeader.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void clientTimeoutRemainsTheTransportTimeoutWhenCallOverrideIsNull() throws Exception {
        ModelClientConfig clientConfig = ModelClientConfig.builder().clientProvider("OpenAI").apiKey("sk-test")
                .apiBase("http://127.0.0.1:1/v1").timeout(1200).build();
        OpenAiCompatibleModelClient client = new OpenAiCompatibleModelClient(
                ModelRequestConfig.builder().modelName("test-model").build(), clientConfig);

        Field httpClientField = OpenAiCompatibleModelClient.class.getDeclaredField("httpClient");
        httpClientField.setAccessible(true);
        OkHttpClient httpClient = assertInstanceOf(OkHttpClient.class, httpClientField.get(client));

        assertEquals(1_200_000, httpClient.readTimeoutMillis());
        assertEquals(1_200_000, httpClient.writeTimeoutMillis());
        assertEquals(0, httpClient.callTimeoutMillis());

        Call call = new OkHttpClient().newCall(new Request.Builder().url("http://127.0.0.1:1").build());
        Method applyCallTimeout = OpenAiCompatibleModelClient.class
                .getDeclaredMethod("applyCallTimeout", Call.class, Float.class);
        applyCallTimeout.setAccessible(true);
        applyCallTimeout.invoke(null, call, null);
        assertEquals(0, call.timeout().timeoutNanos());

        applyCallTimeout.invoke(null, call, 2.5f);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(2500), call.timeout().timeoutNanos());
    }

    @Test
    void explicitStreamIdleControlsReadTimeoutWithoutChangingWriteTimeout() throws Exception {
        String previous = System.getProperty("openjiuwen.llm.http.stream-idle-seconds");
        try {
            System.setProperty("openjiuwen.llm.http.stream-idle-seconds", "120");
            ModelClientConfig config = clientConfigBuilder().timeout(60).streamIdleSeconds(300.0D).build();

            OkHttpClient httpClient = httpClient(config);

            assertEquals(300_000, httpClient.readTimeoutMillis());
            assertEquals(60_000, httpClient.writeTimeoutMillis());
            assertEquals(0, httpClient.callTimeoutMillis());
        } finally {
            restoreStreamIdleProperty(previous);
        }
    }

    @Test
    void jvmStreamIdleControlsReadTimeoutOnlyWhenFieldIsOmitted() throws Exception {
        String previous = System.getProperty("openjiuwen.llm.http.stream-idle-seconds");
        try {
            System.setProperty("openjiuwen.llm.http.stream-idle-seconds", "120");

            OkHttpClient httpClient = httpClient(clientConfigBuilder().timeout(60).build());

            assertEquals(120_000, httpClient.readTimeoutMillis());
            assertEquals(60_000, httpClient.writeTimeoutMillis());
        } finally {
            restoreStreamIdleProperty(previous);
        }
    }

    @Test
    void invalidJvmStreamIdleFallsBackToLegacyTimeout() throws Exception {
        String previous = System.getProperty("openjiuwen.llm.http.stream-idle-seconds");
        try {
            System.setProperty("openjiuwen.llm.http.stream-idle-seconds", "NaN");

            OkHttpClient httpClient = httpClient(clientConfigBuilder().timeout(60).build());

            assertEquals(60_000, httpClient.readTimeoutMillis());
            assertEquals(60_000, httpClient.writeTimeoutMillis());
        } finally {
            restoreStreamIdleProperty(previous);
        }
    }

    @Test
    void invalidExplicitStreamIdleFallsBackToLegacyTimeout() throws Exception {
        ModelClientConfig config = clientConfigBuilder().timeout(60).streamIdleSeconds(Double.NaN).build();

        OkHttpClient httpClient = httpClient(config);

        assertEquals(60_000, httpClient.readTimeoutMillis());
        assertEquals(60_000, httpClient.writeTimeoutMillis());
    }

    @Test
    void nonPositiveJvmStreamIdleFallsBackToLegacyTimeout() throws Exception {
        String previous = System.getProperty("openjiuwen.llm.http.stream-idle-seconds");
        try {
            System.setProperty("openjiuwen.llm.http.stream-idle-seconds", "0");

            OkHttpClient httpClient = httpClient(clientConfigBuilder().timeout(60).build());

            assertEquals(60_000, httpClient.readTimeoutMillis());
        } finally {
            restoreStreamIdleProperty(previous);
        }
    }

    @Test
    void streamWaitsForDelayedChunkUsingConfiguredIdleTimeout() throws Exception {
        ExecutorService sender = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1), runnable -> {
                    Thread thread = java.util.concurrent.Executors.defaultThreadFactory().newThread(runnable);
                    thread.setName("stream-idle-test-sender");
                    thread.setDaemon(true);
                    return thread;
                });
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(contentChunk("first").getBytes(StandardCharsets.UTF_8));
                output.flush();
                Future<?> delayed = sender.submit(() -> {
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException exception) {
                        throw new IllegalStateException("Delayed chunk sender interrupted", exception);
                    }
                });
                try {
                    delayed.get();
                } catch (InterruptedException exception) {
                    throw new IllegalStateException("Interrupted while waiting to send delayed chunk", exception);
                } catch (ExecutionException exception) {
                    throw new IOException("Delayed chunk sender failed", exception);
                }
                output.write(("data: [DONE]" + System.lineSeparator() + System.lineSeparator())
                        .getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            ModelClientConfig config = ModelClientConfig.builder().clientProvider("OpenAI").apiKey("sk-test")
                    .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .timeout(1).streamIdleSeconds(3.0D).build();
            Model model = new Model(config, ModelRequestConfig.builder().modelName("test-model").build());

            Iterator<AssistantMessageChunk> stream = model.stream(List.of(new UserMessage("hello")), null,
                    null, null, null, null, null, null, null, null);

            assertTrue(stream.hasNext());
            assertEquals("first", stream.next().getContentAsString());
            assertTrue(!stream.hasNext());
        } finally {
            server.stop(0);
            sender.shutdown();
            assertTrue(sender.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static ModelClientConfig.Builder clientConfigBuilder() {
        return ModelClientConfig.builder().clientProvider("OpenAI").apiKey("sk-test")
                .apiBase("http://127.0.0.1:1/v1");
    }

    private static OkHttpClient httpClient(ModelClientConfig config) throws Exception {
        OpenAiCompatibleModelClient client = new OpenAiCompatibleModelClient(
                ModelRequestConfig.builder().modelName("test-model").build(), config);
        Field httpClientField = OpenAiCompatibleModelClient.class.getDeclaredField("httpClient");
        httpClientField.setAccessible(true);
        return assertInstanceOf(OkHttpClient.class, httpClientField.get(client));
    }

    private static void restoreStreamIdleProperty(String previous) {
        if (previous == null) {
            System.clearProperty("openjiuwen.llm.http.stream-idle-seconds");
        } else {
            System.setProperty("openjiuwen.llm.http.stream-idle-seconds", previous);
        }
    }

    private static String contentChunk(String content) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + content
                + "\"},\"finish_reason\":null}]}" + System.lineSeparator() + System.lineSeparator();
    }

    @Test
    void streamParsesDashScopeStyleReasoningAndContentChunks() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> writeSse(exchange, String.join("",
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking\"},"
                        + "\"finish_reason\":null}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"answer\"},\"finish_reason\":null}]}\n\n",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
                "data: [DONE]\n\n")));
        server.start();

        try {
            ModelClientConfig clientConfig = ModelClientConfig.builder().clientProvider("OpenAI").apiKey("sk-test")
                    .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").timeout(5).build();
            Model model = new Model(clientConfig,
                    ModelRequestConfig.builder().modelName("qwen-thinking").build());

            Iterator<AssistantMessageChunk> stream = model.stream(List.of(new UserMessage("hello")), null,
                    null, null, null, null, null, null, null, null);
            AssistantMessageChunk merged = null;
            while (stream.hasNext()) {
                AssistantMessageChunk chunk = stream.next();
                merged = merged == null ? chunk : merged.merge(chunk);
            }

            assertEquals("thinking", merged.getReasoningContent());
            assertEquals("answer", merged.getContentAsString());
            assertEquals("stop", merged.getFinishReason());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invoke_whenContentIsArray_throwsTypeError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> writeJson(exchange,
                "{\"choices\":[{\"index\":0,\"message\":{\"content\":[\"a\",1,null]},\"finish_reason\":\"stop\"}]}"));
        server.start();

        try {
            Model model = newModel(server);
            ValidationError error = assertThrows(ValidationError.class,
                    () -> model.invoke(List.of(new UserMessage("hello")), null, null, null, null, null, null, null,
                            null, null));
            assertEquals(StatusCode.MODEL_RESPONSE_TYPE_ERROR, error.getStatus());
            assertTrue(error.getMessage().contains("must be a string"));
            assertTrue(error.getMessage().contains("ArrayList") || error.getMessage().contains("List"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invoke_whenContentIsNestedObject_throwsTypeError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> writeJson(exchange,
                "{\"choices\":[{\"message\":{\"content\":{\"text\":\"hi\"}},\"finish_reason\":\"stop\"}]}"));
        server.start();

        try {
            Model model = newModel(server);
            ValidationError error = assertThrows(ValidationError.class,
                    () -> model.invoke(List.of(new UserMessage("hello")), null, null, null, null, null, null, null,
                            null, null));
            assertEquals(StatusCode.MODEL_RESPONSE_TYPE_ERROR, error.getStatus());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invoke_whenContentIsNumber_throwsTypeError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> writeJson(exchange,
                "{\"choices\":[{\"message\":{\"content\":12345678901234567890},\"finish_reason\":\"stop\"}]}"));
        server.start();

        try {
            Model model = newModel(server);
            ValidationError error = assertThrows(ValidationError.class,
                    () -> model.invoke(List.of(new UserMessage("hello")), null, null, null, null, null, null, null,
                            null, null));
            assertEquals(StatusCode.MODEL_RESPONSE_TYPE_ERROR, error.getStatus());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invoke_whenMessageMissing_throwsResponseInvalid() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions",
                exchange -> writeJson(exchange, "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}]}"));
        server.start();

        try {
            Model model = newModel(server);
            ValidationError error = assertThrows(ValidationError.class,
                    () -> model.invoke(List.of(new UserMessage("hello")), null, null, null, null, null, null, null,
                            null, null));
            assertEquals(StatusCode.MODEL_RESPONSE_INVALID, error.getStatus());
            assertTrue(error.getMessage().contains("No message"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invoke_whenChoicesEmpty_throwsResponseInvalid() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> writeJson(exchange, "{}"));
        server.start();

        try {
            Model model = newModel(server);
            ValidationError error = assertThrows(ValidationError.class,
                    () -> model.invoke(List.of(new UserMessage("hello")), null, null, null, null, null, null, null,
                            null, null));
            assertEquals(StatusCode.MODEL_RESPONSE_INVALID, error.getStatus());
            assertTrue(error.getMessage().contains("No choices"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stream_whenDeltaContentIsArray_throwsTypeError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> writeSse(exchange,
                "data: {\"choices\":[{\"delta\":{\"content\":[\"a\",1]},\"finish_reason\":null}]}\n\n"
                        + "data: [DONE]\n\n"));
        server.start();

        try {
            Model model = newModel(server);
            Iterator<AssistantMessageChunk> stream = model.stream(List.of(new UserMessage("hello")), null, null, null,
                    null, null, null, null, null, null);
            ValidationError error = assertThrows(ValidationError.class, stream::hasNext);
            assertEquals(StatusCode.MODEL_RESPONSE_TYPE_ERROR, error.getStatus());
        } finally {
            server.stop(0);
        }
    }

    private static Model newModel(HttpServer server) {
        ModelClientConfig clientConfig = ModelClientConfig.builder().clientProvider("OpenAI").apiKey("sk-test")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").timeout(5).build();
        return new Model(clientConfig, ModelRequestConfig.builder().modelName("test-model").build());
    }

    private static void writeJson(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void writeSse(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}

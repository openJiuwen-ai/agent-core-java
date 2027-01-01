/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelHttpVersion;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Focused parity tests for {@link SiliconFlowModelClient}.
 *
 * <p>Mirrors Python's {@code SiliconFlowModelClient} in
 * {@code openjiuwen/core/foundation/llm/model_clients/siliconflow_model_client.py}.</p>
 */
class SiliconFlowModelClientTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredHeadersReachBlockingAndStreamingRequests(boolean streaming) throws Exception {
        AtomicReference<Headers> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                received.set(exchange.getRequestHeaders());
                byte[] body = new byte[] {'{', '}'};
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            ModelClientConfig config = clientConfig("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            config.setCustomHeaders(Map.of("X-Tenant", "tenant-a", "authorization", "Bearer configured-key"));
            SiliconFlowModelClient client = new SiliconFlowModelClient(requestConfig(), config);
            if (streaming) {
                try (InputStream body = client.postStream(Map.of("stream", true), 5).body()) {
                    assertThat(body.readAllBytes()).containsExactly((byte) '{', (byte) '}');
                }
            } else {
                assertThat(client.postJson(Map.of("stream", false), 5F).statusCode()).isEqualTo(200);
            }

            assertThat(received.get().getFirst("X-Tenant")).isEqualTo("tenant-a");
            assertThat(received.get().get("Authorization")).containsExactly("Bearer sk-test");
            assertThat(received.get().getFirst("Content-Type")).isEqualTo("application/json");
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            length, false, length
            length, true, length
            max_tokens, false, max_tokens
            max_tokens, true, max_tokens
            max_output_tokens, false, max_output_tokens
            max_output_tokens, true, max_output_tokens
            content_filter, false, content_filter
            content_filter, true, content_filter
            stop, false, stop
            stop, true, stop
            tool_calls, false, tool_calls
            tool_calls, true, tool_calls
            vendor_specific, false, vendor_specific
            vendor_specific, true, vendor_specific
            <missing>, false, stop
            <missing>, true, tool_calls
            <null>, false, stop
            <null>, true, tool_calls
            '', false, stop
            '', true, tool_calls
            """)
    void invokePreservesFinishReasonOrFallsBackWhenAbsent(
            String responseFinishReason, boolean hasToolCalls, String expectedFinishReason) throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", "answer");
        if (hasToolCalls) {
            message.put("tool_calls", List.of(Map.of(
                    "id", "call-1", "type", "function",
                    "function", Map.of("name", "lookup", "arguments", "{}"))));
        }
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        if (!"<missing>".equals(responseFinishReason)) {
            choice.put("finish_reason", "<null>".equals(responseFinishReason) ? null : responseFinishReason);
        }
        Map<String, Object> response = Map.of(
                "choices", List.of(choice),
                "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2));
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        client.nextJson = new ObjectMapper().writeValueAsString(response);
        AssistantMessage result = client.invoke(
                "hello", null, null, null, null, null, null, null, null, new LinkedHashMap<>());

        assertThat(result.getFinishReason()).isEqualTo(expectedFinishReason);
    }

    @Test
    void buildAndSanitizeParamsCleansAssistantToolCalls() {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        Map<String, Object> rawFunction = new LinkedHashMap<>();
        rawFunction.put("name", "lookup");
        rawFunction.put("arguments", "{\"q\":\"java\"}");
        Map<String, Object> rawToolCall = new LinkedHashMap<>();
        rawToolCall.put("id", "call-1");
        rawToolCall.put("type", "legacy");
        rawToolCall.put("index", 3);
        rawToolCall.put("function", rawFunction);
        Map<String, Object> assistantMessage = new LinkedHashMap<>();
        assistantMessage.put("role", "assistant");
        assistantMessage.put("content", "tool result");
        assistantMessage.put("tool_calls", List.of(rawToolCall));

        Map<String, Object> params = client.buildAndSanitizeParams(
                List.of(assistantMessage),
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                Map.of("custom", "value")
        );

        assertThat(params)
                .containsEntry("model", "test-model")
                .containsEntry("stream", false)
                .containsEntry("custom", "value");
        List<?> messages = (List<?>) params.get("messages");
        Map<?, ?> message = (Map<?, ?>) messages.get(0);
        List<?> toolCalls = (List<?>) message.get("tool_calls");
        Map<?, ?> toolCall = (Map<?, ?>) toolCalls.get(0);
        Map<?, ?> function = (Map<?, ?>) toolCall.get("function");
        assertThat(toolCall.get("id")).isEqualTo("call-1");
        assertThat(toolCall.get("type")).isEqualTo("function");
        assertThat(toolCall.get("index")).isEqualTo(3);
        assertThat(function.get("name")).isEqualTo("lookup");
        assertThat(function.get("arguments")).isEqualTo("{\"q\":\"java\"}");
    }

    @Test
    void resolveApiUrlAppendsChatCompletionsOnlyWhenNeeded() {
        RecordingSiliconFlowClient baseClient = new RecordingSiliconFlowClient(
                "https://api.siliconflow.cn/v1/");
        RecordingSiliconFlowClient completionClient = new RecordingSiliconFlowClient(
                "https://api.siliconflow.cn/v1/chat/completions/");

        assertThat(baseClient.resolveApiUrl())
                .isEqualTo("https://api.siliconflow.cn/v1/chat/completions");
        assertThat(completionClient.resolveApiUrl())
                .isEqualTo("https://api.siliconflow.cn/v1/chat/completions");
    }

    @Test
    void invokePostsCompletionAndParsesUsageToolsParserAndTracer() throws Exception {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        client.nextJson = """
                {
                  "model": "routed-actual-model",
                  "choices": [
                    {
                      "message": {
                        "content": "answer",
                        "reasoning_content": "because",
                        "tool_calls": [
                          {
                            "id": "call-1",
                            "index": 2,
                            "function": {
                              "name": "lookup",
                              "arguments": "{\\"q\\":\\"java\\"}"
                            }
                          }
                        ]
                      }
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 11,
                    "completion_tokens": 7,
                    "total_tokens": 18,
                    "prompt_tokens_details": {
                      "cached_tokens": 5
                    },
                    "cost": {
                      "input_cost": 0.1,
                      "completion_cost": 0.2
                    }
                  }
                }
                """;
        RecordingTracer tracer = new RecordingTracer();
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("tracer_record_data", tracer);
        kwargs.put("request_id", "r1");

        AssistantMessage result = client.invoke(
                "hello",
                null,
                null,
                null,
                null,
                null,
                null,
                new PrefixParser("parsed:"),
                12.0F,
                kwargs
        );

        assertThat(client.lastTimeout).isEqualTo(12.0F);
        assertThat(client.lastPayload)
                .containsEntry("stream", false)
                .containsEntry("request_id", "r1");
        assertThat(client.lastPayload).doesNotContainKey("tracer_record_data");
        assertThat(result.getContent()).isEqualTo("answer");
        assertThat(result.getReasoningContent()).isEqualTo("because");
        assertThat(result.getParserContent()).isEqualTo("parsed:answer");
        assertThat(result.getUsageMetadata().getInputTokens()).isEqualTo(11);
        assertThat(result.getUsageMetadata().getCacheTokens()).isEqualTo(5);
        assertThat(result.getUsageMetadata().getModelName()).isEqualTo("routed-actual-model");
        assertThat(result.modelDump()).containsEntry("response_model", "routed-actual-model");
        assertThat(result.getUsageMetadata().getInputCost()).isEqualTo(0.1D);
        assertThat(result.getUsageMetadata().getOutputCost()).isEqualTo(0.2D);
        assertThat(result.getUsageMetadata().getTotalCost()).isEqualTo(0.30000000000000004D);
        assertThat(result.getToolCalls()).singleElement().satisfies(toolCall -> {
            assertThat(toolCall.getId()).isEqualTo("call-1");
            assertThat(toolCall.getType()).isEqualTo("function");
            assertThat(toolCall.getName()).isEqualTo("lookup");
            assertThat(toolCall.getIndex()).isEqualTo(2);
        });
        assertThat(result.getFinishReason()).isEqualTo("tool_calls");
        assertThat(tracer.records).hasSize(2);
        assertThat(tracer.records.get(0)).containsKey("llm_params");
        assertThat(tracer.records.get(1)).containsEntry("llm_response", result);
    }

    @Test
    void streamParsesSseChunksAppliesParserAndRecordsFinalMessage() throws Exception {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        client.nextStreamLines = List.of(
                "data: {\"model\":\"routed-actual-model\",\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}",
                "data: {\"choices\":[{\"delta\":{\"content\":\" world\"},\"finish_reason\":\"stop\"}]}",
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2,"
                        + "\"total_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":1}}}",
                "data: [DONE]"
        );
        RecordingTracer tracer = new RecordingTracer();

        Iterator<AssistantMessageChunk> iterator = client.stream(
                "hello",
                null,
                null,
                null,
                "override-model",
                32,
                null,
                new PrefixParser("parsed:"),
                null,
                Map.of("tracer_record_data", tracer)
        );
        List<AssistantMessageChunk> chunks = iteratorToList(iterator);

        assertThat(client.lastPayload)
                .containsEntry("model", "override-model")
                .containsEntry("max_tokens", 32)
                .containsEntry("stream", true);
        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(0).getContent()).isEqualTo("Hello");
        assertThat(chunks.get(0).getParserContent()).isEqualTo("parsed:Hello");
        assertThat(chunks.get(1).getContent()).isEqualTo(" world");
        assertThat(chunks.get(1).getFinishReason()).isEqualTo("stop");
        assertThat(chunks.get(2).getUsageMetadata().getTotalTokens()).isEqualTo(3);
        assertThat(chunks.get(2).getUsageMetadata().getCacheTokens()).isEqualTo(1);
        assertThat(tracer.records).hasSize(2);
        AssistantMessageChunk finalMessage = (AssistantMessageChunk) tracer.records.get(1).get("llm_response");
        assertThat(finalMessage.getContent()).isEqualTo("Hello world");
        assertThat(finalMessage.modelDump()).containsEntry("response_model", "routed-actual-model");
    }

    @Test
    void streamStripsBomOnlyAtStartOfStream() throws Exception {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        client.nextStreamLines = List.of(
                "\uFEFFdata:{\"choices\":[{\"delta\":{\"content\":\"first\"}}]}",
                "\uFEFFdata:[DONE]",
                "data:{\"choices\":[{\"delta\":{\"content\":\"last\"},\"finish_reason\":\"stop\"}]}",
                "data:[DONE]");

        List<AssistantMessageChunk> chunks = iteratorToList(client.stream(
                "hello", null, null, null, null, null, null, null, null, new LinkedHashMap<>()));

        assertThat(chunks).extracting(AssistantMessageChunk::getContent).containsExactly("first", "last");
    }

    @Test
    void streamParsesSseFramesWithoutSpaceAfterDataPrefix() throws Exception {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        client.nextStreamLines = List.of(
                "data:{\"model\":\"routed-actual-model\",\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}",
                "data:{\"choices\":[{\"delta\":{\"content\":\" world\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3}}",
                "data:[DONE]"
        );
        RecordingTracer tracer = new RecordingTracer();

        Iterator<AssistantMessageChunk> iterator = client.stream(
                "hello",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("tracer_record_data", tracer)
        );
        List<AssistantMessageChunk> chunks = iteratorToList(iterator);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).getContent()).isEqualTo("Hello");
        assertThat(chunks.get(1).getContent()).isEqualTo(" world");
        assertThat(chunks.get(1).getFinishReason()).isEqualTo("stop");
        assertThat(chunks.get(1).getUsageMetadata().getTotalTokens()).isEqualTo(3);
        assertThat(tracer.records).hasSize(2);
        AssistantMessageChunk finalMessage = (AssistantMessageChunk) tracer.records.get(1).get("llm_response");
        assertThat(finalMessage.getContent()).isEqualTo("Hello world");
    }

    @Test
    void streamClassifiesErrorFrameWithoutSpaceAfterDataPrefix() {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        client.nextStreamLines = List.of(
                "data:{\"error\":{\"message\":\"boom\",\"type\":\"invalid_request_error\",\"code\":\"bad\"}}"
        );

        Iterator<AssistantMessageChunk> iterator = client.stream(
                "hello",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new LinkedHashMap<>()
        );

        assertThatThrownBy(iterator::hasNext)
                .isInstanceOf(BaseError.class)
                .hasMessageContaining("boom");
    }

    @Test
    void parseStreamChunkAcceptsAllSseFrameSpellings() {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();
        String payload = "{\"choices\":[{\"delta\":{\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}";

        AssistantMessageChunk compact = client.parseStreamChunk("data:" + payload);
        AssistantMessageChunk spaced = client.parseStreamChunk("data: " + payload);
        AssistantMessageChunk padded = client.parseStreamChunk("  data:  " + payload + "  ");
        AssistantMessageChunk bare = client.parseStreamChunk(payload);

        assertThat(compact).isNotNull();
        for (AssistantMessageChunk candidate : List.of(spaced, padded, bare)) {
            assertThat(candidate).isNotNull();
            assertThat(candidate.getContent()).isEqualTo(compact.getContent()).isEqualTo("Hello");
            assertThat(candidate.getFinishReason()).isEqualTo(compact.getFinishReason()).isEqualTo("stop");
        }
        assertThat(client.parseStreamChunk("data:[DONE]")).isNull();
        assertThat(client.parseStreamChunk("[DONE]")).isNull();
    }

    @Test
    void generationMethodsMirrorPythonPassByReturningNull() {
        RecordingSiliconFlowClient client = new RecordingSiliconFlowClient();

        ImageGenerationResponse image = client.generateImage(List.of(new UserMessage("image")), null, "1664*928",
                null, 1, true, false, 0, Map.of());
        AudioGenerationResponse audio = client.generateSpeech(List.of(new UserMessage("speech")), null, "Cherry",
                "Auto", Map.of());
        VideoGenerationResponse video = client.generateVideo(List.of(new UserMessage("video")), null, null, null,
                null, null, 5, true, false, null, null, Map.of());

        assertThat(image).isNull();
        assertThat(audio).isNull();
        assertThat(video).isNull();
    }

    @Test
    void modelClientsFacadeInstantiatesSiliconFlowClient() {
        Object client = ModelClients.createModelClient(clientConfig("https://api.siliconflow.cn/v1"), requestConfig());

        assertThat(client).isInstanceOf(SiliconFlowModelClient.class);
    }

    @Test
    void appliesConfiguredHttpVersionToHttpClient() {
        SiliconFlowModelClient client = new SiliconFlowModelClient(
                requestConfig(),
                ModelClientConfig.builder()
                        .clientProvider(ProviderType.SILICON_FLOW)
                        .apiKey("sk-test")
                        .apiBase("https://api.siliconflow.cn/v1")
                        .verifySsl(false)
                        .httpVersion(ModelHttpVersion.HTTP_2)
                        .build());

        assertThat(client.createHttpClient("https://api.siliconflow.cn/v1/chat/completions").version())
                .isEqualTo(HttpClient.Version.HTTP_2);
    }

    private static List<AssistantMessageChunk> iteratorToList(Iterator<AssistantMessageChunk> iterator) {
        List<AssistantMessageChunk> result = new ArrayList<>();
        while (iterator.hasNext()) {
            result.add(iterator.next());
        }
        return result;
    }

    private static ModelRequestConfig requestConfig() {
        return ModelRequestConfig.builder()
                .modelName("test-model")
                .build();
    }

    private static ModelClientConfig clientConfig(String apiBase) {
        return ModelClientConfig.builder()
                .clientProvider(ProviderType.SILICON_FLOW)
                .apiKey("sk-test")
                .apiBase(apiBase)
                .verifySsl(false)
                .build();
    }

    /**
     * Test double exposing the HTTP request boundary.
     *
     * <p>Mirrors Python's patched {@code aiohttp.ClientSession.post} collaborator in
     * {@code openjiuwen/core/foundation/llm/model_clients/siliconflow_model_client.py}.</p>
     */
    private static final class RecordingSiliconFlowClient extends SiliconFlowModelClient {
        private Map<String, Object> lastPayload;
        private Float lastTimeout;
        private int nextStatus = 200;
        private String nextJson = "{}";
        private List<String> nextStreamLines = List.of();

        private RecordingSiliconFlowClient() {
            this("https://api.siliconflow.cn/v1");
        }

        private RecordingSiliconFlowClient(String apiBase) {
            super(requestConfig(), clientConfig(apiBase));
        }

        @Override
        protected HttpResult postJson(Map<String, Object> payload, Float timeout) {
            this.lastPayload = new LinkedHashMap<>(payload);
            this.lastTimeout = timeout;
            return new HttpResult(nextStatus, nextJson);
        }

        @Override
        protected HttpResponse<InputStream> postStream(Map<String, Object> payload, double idleSeconds) {
            this.lastPayload = new LinkedHashMap<>(payload);
            return TieredTimeoutStubServer.fakeStreamingResponse(nextStatus, nextStreamLines);
        }
    }

    /**
     * Deterministic output parser for invoke and stream tests.
     *
     * <p>Mirrors Python's {@code BaseOutputParser.parse(...)} collaborator in
     * {@code openjiuwen/core/foundation/llm/model_clients/siliconflow_model_client.py}.</p>
     */
    private static final class PrefixParser extends BaseOutputParser {
        private final String prefix;

        private PrefixParser(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public CompletableFuture<Object> parse(Object inputs) {
            return CompletableFuture.completedFuture(prefix + inputs);
        }

        @Override
        public Iterator<Object> streamParse(Iterator<?> streamingInputs) {
            return List.of().iterator();
        }
    }

    /**
     * Recording tracer for the Python {@code tracer_record_data} callback.
     *
     * <p>Mirrors Python's callback payloads in
     * {@code openjiuwen/core/foundation/llm/model_clients/siliconflow_model_client.py}.</p>
     */
    private static final class RecordingTracer implements Consumer<Map<String, Object>> {
        private final List<Map<String, Object>> records = new ArrayList<>();

        @Override
        public void accept(Map<String, Object> payload) {
            records.add(payload);
        }
    }
}

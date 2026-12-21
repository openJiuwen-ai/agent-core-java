/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Minimal reproduction for history reasoning content being echoed back to the model.
 *
 * <p>When a reasoning-capable model runs a multi-turn tool-calling loop, every assistant
 * turn stores its {@code reasoningContent}. The agent context keeps that field on history
 * messages, and {@link BaseModelClient} used to write it unconditionally into the outgoing
 * {@code reasoning_content} field for every assistant message that carries
 * {@code tool_calls}, with no configuration to turn the behavior off.</p>
 */
class HistoryReasoningContentEchoTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String REASONING = "let me think about this";

    private static AssistantMessage assistantWithToolCall(String reasoning) {
        return AssistantMessage.builder()
                .content("")
                .reasoningContent(reasoning)
                .toolCalls(List.of(ToolCall.builder()
                        .id("call-1")
                        .type("function")
                        .name("search")
                        .arguments("{\"query\":\"java\"}")
                        .build()))
                .build();
    }

    @Test
    void historyReasoningEchoedByDefault() {
        List<Map<String, Object>> converted = BaseModelClient.convertMessagesToDict(List.of(
                assistantWithToolCall(REASONING),
                new ToolMessage("tool-result", "call-1")));

        assertEquals("assistant", converted.get(0).get("role"));
        assertEquals(REASONING, converted.get(0).get("reasoning_content"));
    }

    @Test
    void requestParamsContainHistoryReasoningByDefault() {
        EchoTestModelClient client = new EchoTestModelClient(requestConfig(), clientConfig(false));

        Map<String, Object> params = client.requestParams(
                List.of(assistantWithToolCall(REASONING)),
                null, null, null, null, null, null, false, Map.of());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) params.get("messages");
        assertEquals(REASONING, messages.get(0).get("reasoning_content"));
    }

    @Test
    void excludeSwitchRemovesHistoryReasoningFromRequestParams() {
        EchoTestModelClient client = new EchoTestModelClient(requestConfig(), clientConfig(true));

        Map<String, Object> params = client.requestParams(
                List.of(assistantWithToolCall(REASONING)),
                null, null, null, null, null, null, false, Map.of());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) params.get("messages");
        assertFalse(messages.get(0).containsKey("reasoning_content"));
        assertTrue(messages.get(0).containsKey("tool_calls"));
        assertFalse(params.containsKey(ModelClientConfig.EXTRA_EXCLUDE_HISTORY_REASONING_CONTENT));
    }

    @Test
    void excludeSwitchWorksViaExplicitConfigSetter() {
        ModelClientConfig config = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey("sk-test")
                .apiBase("http://localhost")
                .build();
        config.setExcludeHistoryReasoningContent(true);

        assertTrue(config.isExcludeHistoryReasoningContent());
        assertTrue(config.shouldExcludeHistoryReasoningContent());

        List<Map<String, Object>> converted = BaseModelClient.convertMessagesToDict(
                List.of(assistantWithToolCall(REASONING)), config);
        assertFalse(converted.get(0).containsKey("reasoning_content"));
    }

    @Test
    void excludeSwitchSurvivesConfigSerialization() throws Exception {
        ModelClientConfig config = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey("sk-test")
                .apiBase("http://localhost")
                .build();
        config.setExcludeHistoryReasoningContent(true);

        String json = OBJECT_MAPPER.writeValueAsString(config);
        assertTrue(json.contains("exclude_history_reasoning_content"));

        ModelClientConfig parsed = OBJECT_MAPPER.readValue(json, ModelClientConfig.class);
        assertTrue(parsed.isExcludeHistoryReasoningContent());
    }

    @Test
    void includeAliasFalseAlsoExcludesHistoryReasoning() {
        ModelClientConfig config = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey("sk-test")
                .apiBase("http://localhost")
                .build();
        config.setIncludeHistoryReasoningContent(false);

        assertFalse(config.isExcludeHistoryReasoningContent());
        assertTrue(config.shouldExcludeHistoryReasoningContent());

        List<Map<String, Object>> converted = BaseModelClient.convertMessagesToDict(
                List.of(assistantWithToolCall(REASONING)), config);
        assertFalse(converted.get(0).containsKey("reasoning_content"));
    }

    @Test
    void excludeSwitchDoesNotAffectUserOrToolMessages() {
        List<Map<String, Object>> converted = BaseModelClient.convertMessagesToDict(
                List.of(new UserMessage("question"),
                        assistantWithToolCall(REASONING),
                        new ToolMessage("tool-result", "call-1")),
                clientConfig(true));

        assertFalse(converted.get(0).containsKey("reasoning_content"));
        assertFalse(converted.get(1).containsKey("reasoning_content"));
        assertEquals("tool", converted.get(2).get("role"));
        assertEquals("tool-result", converted.get(2).get("content"));
    }

    @Test
    void excludeSwitchAcceptedViaExtraFieldKey() {
        ModelClientConfig config = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey("sk-test")
                .apiBase("http://localhost")
                .build();
        config.setExtraField(ModelClientConfig.EXTRA_EXCLUDE_HISTORY_REASONING_CONTENT, true);

        assertTrue(config.isExcludeHistoryReasoningContent());
        assertTrue(config.shouldExcludeHistoryReasoningContent());

        List<Map<String, Object>> converted = BaseModelClient.convertMessagesToDict(
                List.of(assistantWithToolCall(REASONING)), config);
        assertFalse(converted.get(0).containsKey("reasoning_content"));
    }

    @Test
    void excludeSwitchBoundThroughJacksonSnakeCaseAndAlias() throws Exception {
        ModelClientConfig excluded = OBJECT_MAPPER.readValue(
                "{\"client_provider\":\"openai\",\"api_key\":\"sk-test\","
                        + "\"api_base\":\"http://localhost\","
                        + "\"exclude_history_reasoning_content\":true}",
                ModelClientConfig.class);
        assertTrue(excluded.shouldExcludeHistoryReasoningContent());

        ModelClientConfig includeAlias = OBJECT_MAPPER.readValue(
                "{\"client_provider\":\"openai\",\"api_key\":\"sk-test\","
                        + "\"api_base\":\"http://localhost\","
                        + "\"include_history_reasoning_content\":false}",
                ModelClientConfig.class);
        assertTrue(includeAlias.shouldExcludeHistoryReasoningContent());

        ModelClientConfig included = OBJECT_MAPPER.readValue(
                "{\"client_provider\":\"openai\",\"api_key\":\"sk-test\","
                        + "\"api_base\":\"http://localhost\","
                        + "\"include_history_reasoning_content\":true}",
                ModelClientConfig.class);
        assertFalse(included.shouldExcludeHistoryReasoningContent());
    }

    @Test
    void assistantWithoutToolCallsNeverCarriesReasoningContent() {
        AssistantMessage plain = AssistantMessage.builder()
                .content("final answer")
                .reasoningContent(REASONING)
                .build();

        List<Map<String, Object>> converted = BaseModelClient.convertMessagesToDict(List.of(plain));

        assertFalse(converted.get(0).containsKey("reasoning_content"));
    }

    @Test
    void excludeSwitchRemovesHistoryReasoningFromMapMessages() {
        Map<String, Object> assistantMap = new java.util.LinkedHashMap<>();
        assistantMap.put("role", "assistant");
        assistantMap.put("content", "");
        assistantMap.put("reasoning_content", REASONING);
        assistantMap.put("tool_calls", List.of(Map.of(
                "id", "call-1",
                "type", "function",
                "function", Map.of("name", "search", "arguments", "{}"))));
        Map<String, Object> userMap = new java.util.LinkedHashMap<>();
        userMap.put("role", "user");
        userMap.put("content", "question");
        List<Map<String, Object>> messages = List.of(assistantMap, userMap);

        List<Map<String, Object>> excluded = BaseModelClient.convertMessagesToDict(
                messages, clientConfig(true));
        assertFalse(excluded.get(0).containsKey("reasoning_content"));
        assertEquals("assistant", excluded.get(0).get("role"));
        assertEquals("user", excluded.get(1).get("role"));
        assertTrue(assistantMap.containsKey("reasoning_content"));

        List<Map<String, Object>> included = BaseModelClient.convertMessagesToDict(
                messages, clientConfig(false));
        assertEquals(REASONING, included.get(0).get("reasoning_content"));
    }

    private static ModelRequestConfig requestConfig() {
        return ModelRequestConfig.builder().modelName("test-model").build();
    }

    private static ModelClientConfig clientConfig(boolean excludeHistoryReasoning) {
        ModelClientConfig config = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey("sk-test")
                .apiBase("http://localhost")
                .build();
        config.setExcludeHistoryReasoningContent(excludeHistoryReasoning);
        return config;
    }

    /**
     * Minimal concrete client used to verify the switch takes effect through the real
     * {@code buildRequestParams} pipeline.
     */
    private static final class EchoTestModelClient extends BaseModelClient {

        private EchoTestModelClient(ModelRequestConfig modelConfig, ModelClientConfig modelClientConfig) {
            super(modelConfig, modelClientConfig);
        }

        private Map<String, Object> requestParams(
                Object messages,
                Object tools,
                Number temperature,
                Number topP,
                String model,
                String stop,
                Integer maxTokens,
                boolean stream,
                Map<String, Object> kwargs) {
            return buildRequestParams(messages, tools, temperature, topP, model, stop, maxTokens, stream, kwargs);
        }

        @Override
        public AssistantMessage invoke(Object messages,
                                       Object tools,
                                       Float temperature,
                                       Float topP,
                                       String model,
                                       Integer maxTokens,
                                       String stop,
                                       BaseOutputParser outputParser,
                                       Float timeout,
                                       Map<String, Object> kwargs) {
            return AssistantMessage.builder().content("").build();
        }

        @Override
        public java.util.Iterator<AssistantMessageChunk> stream(Object messages,
                                                                Object tools,
                                                                Float temperature,
                                                                Float topP,
                                                                String model,
                                                                Integer maxTokens,
                                                                String stop,
                                                                BaseOutputParser outputParser,
                                                                Float timeout,
                                                                Map<String, Object> kwargs) {
            return List.<AssistantMessageChunk>of().iterator();
        }

        @Override
        public com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse generateImage(
                List<UserMessage> messages,
                String model,
                String size,
                String negativePrompt,
                int n,
                boolean promptExtend,
                boolean watermark,
                int seed,
                Map<String, Object> kwargs) {
            return com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse.builder().build();
        }

        @Override
        public com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse generateSpeech(
                List<UserMessage> messages,
                String model,
                String voice,
                String languageType,
                Map<String, Object> kwargs) {
            return com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse.builder().build();
        }

        @Override
        public com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse generateVideo(
                List<UserMessage> messages,
                String imgUrl,
                String audioUrl,
                String model,
                String size,
                String resolution,
                int duration,
                boolean promptExtend,
                boolean watermark,
                String negativePrompt,
                Integer seed,
                Map<String, Object> kwargs) {
            return com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse.builder().build();
        }
    }
}

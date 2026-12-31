/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.openjiuwen.retrieval.embedding;


import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.retrieval.embedding.APIEmbedding;
import com.openjiuwen.core.retrieval.common.EmbeddingConfig;
import com.openjiuwen.core.retrieval.common.MultimodalDocument;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashscopeEmbeddingTest {

    @Test
    void initKeepsDashscopeFieldsAndDimension() {
        EmbeddingConfig config = new EmbeddingConfig(
                "test-model",
                "https://dashscope.aliyuncs.com/api/v1/",
                "test-api-key");

        InspectableDashscopeEmbedding model =
                new InspectableDashscopeEmbedding(config, 120, 5, null, 16, 25, 256, mock(HttpClient.class));

        assertEquals("test-model", model.readModelName());
        assertEquals("test-api-key", model.readApiKey());
        assertEquals("https://dashscope.aliyuncs.com/api/v1/", model.readApiUrl());
        assertEquals(120, model.readTimeout());
        assertEquals(5, model.readMaxRetries());
        assertEquals(16, model.readMaxBatchSize());
        assertTrue(model.isMatryoshkaDimension());
        assertEquals(256, model.getDimension());
        assertEquals(256, model.getRequestParams().get("dimension"));
    }

    @Test
    void initWithoutDimensionDoesNotSetMatryoshkaFlag() {
        DashscopeEmbedding model = new DashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/"),
                60,
                3,
                null,
                8,
                50,
                null,
                mock(HttpClient.class));

        assertFalse(model.isMatryoshkaDimension());
        assertFalse(model.getRequestParams().containsKey("dimension"));
    }

    @Test
    void parseResponseSortsEmbeddingsByIndex() throws Exception {
        DashscopeEmbedding model = new DashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));

        List<List<Double>> embeddings = model.parseDashscopeEmbeddings(com.fasterxml.jackson.databind.json.JsonMapper.builder()
                .build()
                .readTree("""
                        {"output":{"embeddings":[
                          {"index":1,"embedding":[0.2,0.3]},
                          {"index":0,"embedding":[0.1,0.4]}
                        ]}}
                        """));

        assertEquals(List.of(0.1, 0.4), embeddings.get(0));
        assertEquals(List.of(0.2, 0.3), embeddings.get(1));
    }

    @Test
    void parseResponseRejectsEmptyOrMissingEmbeddings() throws Exception {
        DashscopeEmbedding model = new DashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        assertThrows(BaseError.class, () -> model.parseDashscopeEmbeddings(mapper.readTree("{\"output\":{\"embeddings\":[]}}")));
        assertThrows(BaseError.class, () -> model.parseDashscopeEmbeddings(mapper.readTree("{\"output\":{\"other\":\"value\"}}")));
    }

    @Test
    void embedMultimodalConvertsDocumentToDashscopeInput() {
        MultimodalDocument doc = new MultimodalDocument().addField("text", "Hello world");
        StubDashscopeEmbedding model = new StubDashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));

        List<Double> embedding = model.embedMultimodalSync(doc, Map.of());

        assertEquals(List.of(0.1, 0.2), embedding);
        assertEquals(List.of(doc.getDashscopeInput()), model.lastInput);
    }

    @Test
    void embedQueryStringUsesDashscopeSdkPath() {
        StubDashscopeEmbedding model = new StubDashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));

        List<Double> embedding = model.embedQuerySync("plain text", Map.of());

        assertEquals(List.of(0.1, 0.2), embedding);
        assertEquals(List.of("plain text"), model.lastInput);
    }

    @Test
    void getEmbeddingsRetriesHttpErrorBeforeSucceeding() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> serverError = mock(HttpResponse.class);
        HttpResponse<String> ok = mock(HttpResponse.class);
        when(serverError.statusCode()).thenReturn(500);
        when(ok.statusCode()).thenReturn(200);
        when(ok.body()).thenReturn("{\"output\":{\"embeddings\":[{\"index\":0,\"embedding\":[0.1,0.2]}]}}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(serverError)
                .thenReturn(ok);
        DashscopeEmbedding model = new DashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"),
                60,
                2,
                null,
                8,
                50,
                256,
                httpClient);

        List<List<Double>> embeddings = model.getEmbeddingsSync(List.of("hello"), Map.of());

        assertEquals(List.of(0.1, 0.2), embeddings.get(0));
        verify(httpClient, times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void embedMultimodalRejectsInvalidInput() {
        DashscopeEmbedding model = new DashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));

        assertThrows(BaseError.class, () -> model.embedMultimodalSync("not a document", Map.of()));
    }

    @Test
    void embedDocumentsConvertsMixedInputsAndRespectsBatchSize() {
        MultimodalDocument doc = new MultimodalDocument().addField("text", "Hello");
        StubDashscopeEmbedding model = new StubDashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));

        @SuppressWarnings("unchecked")
        List<List<Double>> embeddings = model.embedDocumentsSync((List) List.of("plain text", doc, "another string"), 2, Map.of());

        assertEquals(3, embeddings.size());
        assertEquals(2, model.calls.size());
        assertEquals("plain text", model.calls.get(0).get(0));
        assertEquals(doc.getDashscopeInput(), model.calls.get(0).get(1));
        assertEquals("another string", model.calls.get(1).get(0));
    }

    @Test
    void embedDocumentsUsesSingleItemBatchesForNonPositiveSizes() {
        try (StubDashscopeEmbedding model = new StubDashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"))) {
            assertEquals(2, model.embedDocumentsSync(List.of("a", "b"), 0, Map.of()).size());
            assertEquals(2, model.embedDocuments(List.of("c", "d"), -1, Map.of()).join().size());
            assertEquals(List.of(List.of("a"), List.of("b"), List.of("c"), List.of("d")), model.calls);
        }
    }

    @Test
    void embedDocumentsRejectsEmptyList() {
        DashscopeEmbedding model = new DashscopeEmbedding(
                new EmbeddingConfig("test-model", "https://dashscope.aliyuncs.com/api/v1/", "test-key"));

        assertThrows(BaseError.class, () -> model.embedDocumentsSync(List.of(), null, Map.of()));
    }

    @Test
    void apiEmbeddingRetriesHttpNon2xxBeforeFailing() throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> serverError = mock(HttpResponse.class);
        HttpResponse<String> ok = mock(HttpResponse.class);
        when(serverError.statusCode()).thenReturn(500);
        when(ok.statusCode()).thenReturn(200);
        when(ok.body()).thenReturn("{\"embeddings\":[[0.1,0.2]]}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(serverError)
                .thenReturn(ok);
        APIEmbedding model = new APIEmbedding(
                new EmbeddingConfig("test-model", "https://api.example.com/v1/embeddings", "test-key"),
                60,
                2,
                null,
                8,
                50,
                httpClient);

        List<Double> embedding = model.embedQuerySync("test");

        assertEquals(List.of(0.1d, 0.2d), embedding);
        verify(httpClient, times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void dashscopeDocumentInputMatchesPythonShape() {
        MultimodalDocument doc = new MultimodalDocument()
                .addField("text", "Hello")
                .addField("image", "https://openjiuwen.com/img/jiuwen_logo.png")
                .addField("image", "data:image/png;base64,AA==");

        Map<String, Object> input = doc.getDashscopeInput();

        assertEquals("Hello", input.get("text"));
        assertFalse(input.containsKey("image"));
        assertEquals(
                List.of("https://openjiuwen.com/img/jiuwen_logo.png", "data:image/png;base64,AA=="),
                input.get("multi_images"));
    }

    @Test
    void dashscopeDocumentInputContainsTextAndMultiImages() {
        MultimodalDocument doc = new MultimodalDocument()
                .addField("text", "Hello")
                .addField("image", "https://openjiuwen.com/img/jiuwen_logo.png")
                .addField("image", "data:image/png;base64,AA==");

        Map<String, Object> input = doc.getDashscopeInput();

        assertEquals("Hello", input.get("text"));
        assertEquals(
                List.of("https://openjiuwen.com/img/jiuwen_logo.png", "data:image/png;base64,AA=="),
                input.get("multi_images"));
    }

    @Test
    void dashscopeDocumentInputRejectsUnsupportedAudioAndBase64Video() {
        assertThrows(BaseError.class, () -> new MultimodalDocument()
                .addField("audio", "data:audio/wav;base64,AA==")
                .getDashscopeInput());
        assertThrows(BaseError.class, () -> new MultimodalDocument()
                .addField("video", "data:video/mp4;base64,AA==")
                .getDashscopeInput());
    }

    @Test
    void dashscopeDocumentInputRejectsDuplicateNonImageFields() {
        assertThrows(BaseError.class, () -> new MultimodalDocument()
                .addField("text", "one")
                .addField("text", "two")
                .getDashscopeInput());
    }

    private static final class InspectableDashscopeEmbedding extends DashscopeEmbedding {

        private InspectableDashscopeEmbedding(
                EmbeddingConfig config,
                int timeout,
                int maxRetries,
                Map<String, String> extraHeaders,
                int maxBatchSize,
                int maxConcurrent,
                Integer dimension,
                HttpClient httpClient) {
            super(config, timeout, maxRetries, extraHeaders, maxBatchSize, maxConcurrent, dimension, httpClient);
        }

        private String readModelName() {
            return modelName;
        }

        private String readApiKey() {
            return apiKey;
        }

        private String readApiUrl() {
            return apiUrl;
        }

        private int readTimeout() {
            return timeout;
        }

        private int readMaxRetries() {
            return maxRetries;
        }

        private int readMaxBatchSize() {
            return maxBatchSize;
        }
    }

    private static final class StubDashscopeEmbedding extends DashscopeEmbedding {

        private Object lastInput;
        private final List<List<Object>> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

        private StubDashscopeEmbedding(EmbeddingConfig config) {
            super(config);
        }

        @Override
        protected List<List<Double>> getEmbeddingsSync(List<?> input, Map<String, Object> options) {
            assertFalse(input.isEmpty(), "Embedding batches must not be empty");
            this.lastInput = input;
            List<Object> batch = new ArrayList<>(input);
            calls.add(new LinkedHashMap<Integer, Object>() {
                {
                    for (int i = 0; i < batch.size(); i++) {
                        put(i, batch.get(i));
                    }
                }
            }.values().stream().toList());
            return batch.stream().map(item -> List.of(0.1, 0.2)).toList();
        }
    }

}

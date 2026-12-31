/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.DashScopeModelClient;
import com.openjiuwen.core.foundation.llm.modelclients.DeepSeekModelClient;
import com.openjiuwen.core.foundation.llm.modelclients.OpenAIModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Advisory request headers never break a model call and never override caller-provided headers.
 *
 * @since 0.1.19
 */
class ReActAgentOptionalRequestHeadersTest {
    private static final Map<String, String> TRACE_HEADERS = Map.of(
            "traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "tracestate", "vendor=value");

    private static final Map<String, String> EXPLICIT_HEADERS = Map.of("X-Tenant", "tenant-1");

    @Test
    void resolveRequestHeaders_deepSeekClient_dropsOptionalHeaders() {
        Model model = new Model(new DeepSeekModelClient(requestConfig(), clientConfig(Map.of())));

        Map<String, String> resolved = ReActAgent.resolveRequestHeaders(model, EXPLICIT_HEADERS, TRACE_HEADERS);

        assertThat(resolved).isEqualTo(EXPLICIT_HEADERS);
    }

    @Test
    void resolveRequestHeaders_dashScopeClient_dropsOptionalHeaders() {
        Model model = new Model(new DashScopeModelClient(requestConfig(), clientConfig(Map.of())));

        Map<String, String> resolved = ReActAgent.resolveRequestHeaders(model, EXPLICIT_HEADERS, TRACE_HEADERS);

        assertThat(resolved).isEqualTo(EXPLICIT_HEADERS);
    }

    @Test
    void resolveRequestHeaders_supportedClientWithoutCollision_mergesOptionalHeaders() {
        Model model = new Model(new OpenAIModelClient(requestConfig(), clientConfig(Map.of())));

        Map<String, String> resolved = ReActAgent.resolveRequestHeaders(model, EXPLICIT_HEADERS, TRACE_HEADERS);

        assertThat(resolved).containsAllEntriesOf(EXPLICIT_HEADERS).containsAllEntriesOf(TRACE_HEADERS);
    }

    @Test
    void resolveRequestHeaders_explicitCollision_dropsWholeOptionalBatch() {
        Model model = new Model(new OpenAIModelClient(requestConfig(), clientConfig(Map.of())));
        Map<String, String> explicit = Map.of("TraceParent", "caller-supplied");

        Map<String, String> resolved = ReActAgent.resolveRequestHeaders(model, explicit, TRACE_HEADERS);

        assertThat(resolved).isEqualTo(explicit);
    }

    @Test
    void resolveRequestHeaders_configCollision_dropsWholeOptionalBatch() {
        Model model = new Model(new OpenAIModelClient(requestConfig(),
                clientConfig(Map.of("tracestate", "caller-state"))));

        Map<String, String> resolved = ReActAgent.resolveRequestHeaders(model, EXPLICIT_HEADERS, TRACE_HEADERS);

        assertThat(resolved).isEqualTo(EXPLICIT_HEADERS);
    }

    @Test
    void resolveRequestHeaders_withoutOptionalHeaders_keepsExplicitHeaders() {
        Model model = new Model(new OpenAIModelClient(requestConfig(), clientConfig(Map.of())));

        Map<String, String> resolved = ReActAgent.resolveRequestHeaders(model, EXPLICIT_HEADERS, Map.of());

        assertThat(resolved).isEqualTo(EXPLICIT_HEADERS);
    }

    private static ModelRequestConfig requestConfig() {
        return ModelRequestConfig.builder().modelName("test-model").build();
    }

    private static ModelClientConfig clientConfig(Map<String, Object> customHeaders) {
        return ModelClientConfig.builder()
                .apiKey("sk-test")
                .apiBase("http://127.0.0.1:1")
                .verifySsl(false)
                .customHeaders(customHeaders)
                .build();
    }
}

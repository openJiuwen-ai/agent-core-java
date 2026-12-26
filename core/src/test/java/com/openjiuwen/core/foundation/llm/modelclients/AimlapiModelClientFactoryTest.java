/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Covers the built-in AI/ML API provider alias.
 */
class AimlapiModelClientFactoryTest {

    @Test
    void providerTypeResolvesAimlapiAliases() {
        assertThat(ProviderType.AIMLAPI.getValue()).isEqualTo("AIMLAPI");
        assertThat(ProviderType.fromLowercaseValue("aimlapi")).isEqualTo(ProviderType.AIMLAPI);
        assertThat(ProviderType.fromPythonMemberName("AIMLAPI")).isEqualTo(ProviderType.AIMLAPI);
        assertThat(ModelClientConfig.of(ProviderType.AIMLAPI, "k", AimlapiModelClientFactory.DEFAULT_API_BASE)
                .getClientProvider()).isEqualTo("AIMLAPI");
    }

    @Test
    void factoryCreatesOpenAiCompatibleClient() {
        AimlapiModelClientFactory factory = new AimlapiModelClientFactory();
        ModelClientConfig clientConfig = ModelClientConfig.of(ProviderType.AIMLAPI, "test-key",
                AimlapiModelClientFactory.DEFAULT_API_BASE);
        ModelRequestConfig modelConfig = ModelRequestConfig.builder().modelName("openai/gpt-4o-mini").build();

        assertThat(factory.providerName()).isEqualTo("AIMLAPI");
        assertThat(AimlapiModelClientFactory.DEFAULT_API_BASE).isEqualTo("https://api.aimlapi.com/v1");
        assertThat(factory.create(modelConfig, clientConfig)).isInstanceOf(OpenAiCompatibleModelClient.class);
        assertThat(ModelClients.builtinProviderNames()).contains("AIMLAPI");
    }

    @Test
    void modelWithAimlapiProviderSendsBearerKeyToConfiguredBase() throws Exception {
        Map<String, String> seen = new ConcurrentHashMap<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            seen.put("path", exchange.getRequestURI().getPath());
            seen.put("authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            seen.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = ("{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"openai/gpt-4o-mini\","
                    + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"pong\"}}],"
                    + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            Model model = new Model(
                    ModelClientConfig.builder()
                            .clientProvider("aimlapi")
                            .apiKey("test-aimlapi-key")
                            .apiBase(base)
                            .maxRetries(0)
                            .build(),
                    ModelRequestConfig.builder().modelName("openai/gpt-4o-mini").build());

            AssistantMessage reply = model.invoke(List.of(new UserMessage("ping"))).toCompletableFuture().join();

            assertThat(reply.getContent()).isEqualTo("pong");
            assertThat(seen.get("path")).isEqualTo("/v1/chat/completions");
            assertThat(seen.get("authorization")).isEqualTo("Bearer test-aimlapi-key");
            assertThat(seen.get("body")).contains("\"model\":\"openai/gpt-4o-mini\"");
        } finally {
            server.stop(0);
        }
    }
}

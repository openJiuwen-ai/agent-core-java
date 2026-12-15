/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxPolicyService;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UT-C-01 ~ UT-C-08: policy read/write and local precheck.
 */
class JiuwenBoxPolicyTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private MockState mock;
    private SandboxPolicyService service;

    @BeforeEach
    void setUp() throws Exception {
        mock = new MockState();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", mock::handle);
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        service = new SandboxPolicyService(SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(10)
                .build());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void getDefaultPolicy_returnsServerPolicy() {
        Map<String, Object> policy = service.getDefaultPolicy().join();
        assertThat(policy).containsEntry("mode", "default");
        assertThat(mock.requests).contains("GET /api/v1/policies");
    }

    @Test
    void updateDefaultPolicy_appendPassesThrough() {
        Map<String, Object> policy = Map.of("network", Map.of("egress", Map.of(
                "default", "deny",
                "allowed_ips", List.of("pypi.org"))));
        service.updateDefaultPolicy(policy, "append", true, false).join();
        JsonNode body = mock.lastBody;
        assertThat(body.path("policy_mode").asText()).isEqualTo("append");
        assertThat(body.path("update_default_policy").asBoolean()).isTrue();
        assertThat(body.path("update_existing_sandboxes").asBoolean()).isFalse();
        assertThat(body.path("policy").path("network").path("egress").path("allowed_ips")).hasSize(1);
    }

    @Test
    void getSandboxPolicy_returnsSandboxPolicy() {
        Map<String, Object> policy = service.getSandboxPolicy("sb-1").join();
        assertThat(policy).containsEntry("sandbox_id", "sb-1");
        assertThat(mock.requests).contains("GET /api/v1/policies/sb-1");
    }

    @Test
    void updateSandboxPolicy_overridePassesThrough() {
        service.updateSandboxPolicy("sb-1", Map.of("network", Map.of()), "override").join();
        assertThat(mock.lastBody.path("policy_mode").asText()).isEqualTo("override");
        assertThat(mock.lastBody.has("update_default_policy")).isFalse();
        assertThat(mock.requests).contains("PUT /api/v1/policies/sb-1");
    }

    @Test
    void updateSandboxPolicy_preservesIngressAndEgressForConch() {
        Map<String, Object> policy = Map.of("conch", Map.of("network", Map.of(
                "ingress", Map.of("default", "deny", "allowed_ips", List.of("client.example.com")),
                "egress", Map.of("default", "deny", "allowed_ips", List.of("pypi.org")))));
        service.updateSandboxPolicy("sb-1", policy, "override", "conch").join();
        JsonNode network = mock.lastBody.path("policy").path("conch").path("network");
        assertThat(network.path("ingress").path("allowed_ips").toString())
                .isEqualTo("[\"client.example.com\"]");
        assertThat(network.path("egress").path("allowed_ips").toString())
                .isEqualTo("[\"pypi.org\"]");
    }

    @Test
    void processRuntime_rejectsConchNetwork_locally() {
        Map<String, Object> policy = Map.of("conch", Map.of("network", Map.of(
                "egress", Map.of("default", "deny"))));
        assertThatThrownBy(() -> service
                .updateSandboxPolicy("sb-1", policy, "override", "process")
                .join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("conch.network");
        assertThat(mock.requests).noneMatch(request -> request.startsWith("PUT"));
    }

    @Test
    void conchRuntime_rejectsProcessNetwork_locally() {
        Map<String, Object> policy = Map.of("network", Map.of("egress", Map.of(
                "default", "deny",
                "allowed_ips", List.of("pypi.org"))));
        assertThatThrownBy(() -> service
                .updateSandboxPolicy("sb-1", policy, "override", "conch")
                .join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("network");
        assertThat(mock.requests).noneMatch(request -> request.startsWith("PUT"));
    }

    @Test
    void batchUpdate_includesBothFlags() {
        service.updateDefaultPolicy(Map.of("network", Map.of()), "append", true, true).join();
        assertThat(mock.lastBody.path("update_default_policy").asBoolean()).isTrue();
        assertThat(mock.lastBody.path("update_existing_sandboxes").asBoolean()).isTrue();
    }

    @Test
    void policyIsNotRegisteredAsProvider() {
        assertThat(SandboxRegistry.getProviderCls("jiuwenbox", "policy")).isNull();
    }

    private static final class MockState {

        private final List<String> requests = new CopyOnWriteArrayList<>();
        private volatile JsonNode lastBody;

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                requests.add(method + " " + path);
                if (exchange.getRequestBody() != null) {
                    byte[] payload = exchange.getRequestBody().readAllBytes();
                    if (payload.length > 0) {
                        lastBody = JSON.readTree(payload);
                    }
                }
                if ("GET".equals(method) && "/api/v1/policies".equals(path)) {
                    write(exchange, Map.of("mode", "default"));
                    return;
                }
                if ("GET".equals(method) && "/api/v1/policies/sb-1".equals(path)) {
                    write(exchange, Map.of("sandbox_id", "sb-1", "mode", "override"));
                    return;
                }
                if ("PUT".equals(method)) {
                    write(exchange, Map.of("ok", true));
                    return;
                }
                write(exchange, Map.of("detail", "not found"));
            } finally {
                exchange.close();
            }
        }

        private void write(HttpExchange exchange, Map<String, Object> body) throws IOException {
            byte[] payload = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        }
    }
}

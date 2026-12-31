/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.GatewayInvokeRequest;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistryBootstrap;
import com.openjiuwen.core.sysop.sandbox.gateway.GatewayResponse;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.JiuwenBoxSandboxProfile;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Pinned sandbox IDs that do not exist yet must be created under the requested ID.
 */
class JiuwenBoxPinnedSandboxRecreateTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void registerSandboxProviders() {
        SandboxRegistryBootstrap.ensureInitialized();
    }

    @Test
    void gatewayPinnedFirstCallCreatesRequestedIdAndExecutes() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "gateway-pinned-id";
            SandboxGateway gateway = new SandboxGateway();
            SandboxGatewayConfig config = pinnedGatewayConfig(server.baseUrl(), pinnedId);
            String isolationKey = "session:pinned:first";

            GatewayResponse first = gateway.handleRequest(config, shellRequest(isolationKey)).join();
            GatewayResponse second = gateway.handleRequest(config, shellRequest(isolationKey)).join();

            ExecuteCmdResult firstResult = (ExecuteCmdResult) first.data();
            ExecuteCmdResult secondResult = (ExecuteCmdResult) second.data();
            assertEquals(StatusCode.SUCCESS.getCode(), firstResult.getCode(), firstResult.getMessage());
            assertEquals(StatusCode.SUCCESS.getCode(), secondResult.getCode(), secondResult.getMessage());
            assertEquals(List.of(
                    "GET /api/v1/sandboxes/" + pinnedId,
                    "POST /api/v1/sandboxes",
                    "GET /api/v1/sandboxes/" + pinnedId,
                    "POST /api/v1/sandboxes/" + pinnedId + "/exec",
                    "GET /api/v1/sandboxes/" + pinnedId,
                    "POST /api/v1/sandboxes/" + pinnedId + "/exec"), server.requests);
            assertEquals(1, server.createCount.get());
            assertFalse(server.deletedIds.contains(pinnedId));
            gateway.releaseSandbox(isolationKey, "delete").join();
        }
    }

    @Test
    void gatewayPinOnlyFirstCallCreatesRequestedId() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "pin-only-id";
            SandboxGateway gateway = new SandboxGateway();
            SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(
                    server.baseUrl(), Map.of("sandbox_id", pinnedId));

            GatewayResponse response = gateway.handleRequest(config, shellRequest("session:pin-only")).join();

            ExecuteCmdResult result = (ExecuteCmdResult) response.data();
            assertEquals(StatusCode.SUCCESS.getCode(), result.getCode(), result.getMessage());
            assertEquals(1, server.createCount.get());
            assertEquals(List.of(pinnedId), server.createdIds);
            assertFalse(server.deletedIds.contains(pinnedId));
            gateway.releaseSandbox("session:pin-only", "delete").join();
        }
    }

    @Test
    void providerPinnedFirstCallCreatesRequestedIdAndExecutes() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "provider-pinned-id";
            JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(server.baseUrl(), pinnedId),
                    pinnedProviderConfig(server.baseUrl(), pinnedId));

            ExecuteCmdResult first = provider.executeCmd("echo pinned", null, 30, null, null).join();
            ExecuteCmdResult second = provider.executeCmd("echo pinned", null, 30, null, null).join();

            assertEquals(StatusCode.SUCCESS.getCode(), first.getCode(), first.getMessage());
            assertEquals(StatusCode.SUCCESS.getCode(), second.getCode(), second.getMessage());
            assertEquals(1, server.createCount.get());
            assertEquals(pinnedId, server.createdIds.get(0));
            assertFalse(server.deletedIds.contains(pinnedId));
        }
    }

    @Test
    void codeFirstCallCreatesRequestedId() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "code-pin";
            JiuwenBoxCodeProvider code = new JiuwenBoxCodeProvider(
                    new SandboxEndpoint(server.baseUrl(), pinnedId),
                    pinnedProviderConfig(server.baseUrl(), pinnedId));

            ExecuteCodeResult codeResult = code.executeCode("print(1)", "python", 30, null, null, null).join();

            assertEquals(StatusCode.SUCCESS.getCode(), codeResult.getCode(), codeResult.getMessage());
            assertEquals(1, server.createCount.get());
            assertEquals(List.of(pinnedId), server.createdIds);
            assertEquals(List.of(pinnedId), server.execIds);
            assertFalse(server.deletedIds.contains(pinnedId));
        }
    }

    @Test
    void backgroundFirstCallOnMissingPinCreatesRequestedId() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "bg-pin";
            JiuwenBoxShellProvider shell = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(server.baseUrl(), pinnedId),
                    pinnedProviderConfig(server.baseUrl(), pinnedId));

            ExecuteCmdBackgroundResult first = shell.executeCmdBackground(
                    "sleep 1", null, null, 0, null).join();
            ExecuteCmdBackgroundResult second = shell.executeCmdBackground(
                    "sleep 1", null, null, 0, null).join();

            assertEquals(StatusCode.SUCCESS.getCode(), first.getCode(), first.getMessage());
            assertEquals(StatusCode.SUCCESS.getCode(), second.getCode(), second.getMessage());
            assertEquals(List.of(
                    "GET /api/v1/sandboxes/" + pinnedId,
                    "POST /api/v1/sandboxes",
                    "GET /api/v1/sandboxes/" + pinnedId,
                    "POST /api/v1/sandboxes/" + pinnedId + "/exec_background",
                    "GET /api/v1/sandboxes/" + pinnedId,
                    "POST /api/v1/sandboxes/" + pinnedId + "/exec_background"), server.requests);
            assertEquals(1, server.createCount.get());
            assertEquals(List.of(pinnedId), server.createdIds);
            assertEquals(List.of(pinnedId, pinnedId), server.backgroundIds);
            assertFalse(server.deletedIds.contains(pinnedId));
        }
    }

    @Test
    void concurrentPinnedFirstCallsCreateOnceAndAllSucceed() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "concurrent-pinned-id";
            SandboxGateway gateway = new SandboxGateway();
            SandboxGatewayConfig config = pinnedGatewayConfig(server.baseUrl(), pinnedId);
            String isolationKey = "session:pinned:concurrent";
            int workers = 8;
            ExecutorService executor = Executors.newFixedThreadPool(workers);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ExecuteCmdResult>> futures = new ArrayList<>();
            try {
                for (int index = 0; index < workers; index++) {
                    futures.add(executor.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        GatewayResponse response = gateway.handleRequest(
                                config, shellRequest(isolationKey)).join();
                        return (ExecuteCmdResult) response.data();
                    }));
                }
                start.countDown();
                for (Future<ExecuteCmdResult> future : futures) {
                    ExecuteCmdResult result = future.get(10, TimeUnit.SECONDS);
                    assertEquals(StatusCode.SUCCESS.getCode(), result.getCode(), result.getMessage());
                }
            } finally {
                executor.shutdownNow();
            }
            assertEquals(1, server.createCount.get());
            assertEquals(List.of(pinnedId), server.createdIds);
            assertFalse(server.deletedIds.contains(pinnedId));
            gateway.releaseSandbox(isolationKey, "delete").join();
        }
    }

    @Test
    void concurrentPinnedRecreateAfterLossCreatesOnce() throws Exception {
        try (ContractServer server = new ContractServer()) {
            String pinnedId = "concurrent-recreate-pin";
            SandboxGateway gateway = new SandboxGateway();
            SandboxGatewayConfig config = pinnedGatewayConfig(server.baseUrl(), pinnedId);
            String isolationKey = "session:pinned:recreate";

            GatewayResponse first = gateway.handleRequest(config, shellRequest(isolationKey)).join();
            ExecuteCmdResult firstResult = (ExecuteCmdResult) first.data();
            assertEquals(StatusCode.SUCCESS.getCode(), firstResult.getCode(), firstResult.getMessage());
            assertEquals(1, server.createCount.get());
            server.existingIds.remove(pinnedId);

            int workers = 8;
            ExecutorService executor = Executors.newFixedThreadPool(workers);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ExecuteCmdResult>> futures = new ArrayList<>();
            try {
                for (int index = 0; index < workers; index++) {
                    futures.add(executor.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        GatewayResponse response = gateway.handleRequest(
                                config, shellRequest(isolationKey)).join();
                        return (ExecuteCmdResult) response.data();
                    }));
                }
                start.countDown();
                for (Future<ExecuteCmdResult> future : futures) {
                    ExecuteCmdResult result = future.get(10, TimeUnit.SECONDS);
                    assertEquals(StatusCode.SUCCESS.getCode(), result.getCode(), result.getMessage());
                }
            } finally {
                executor.shutdownNow();
            }
            assertEquals(2, server.createCount.get());
            assertEquals(List.of(pinnedId, pinnedId), server.createdIds);
            assertFalse(server.deletedIds.contains(pinnedId));
            gateway.releaseSandbox(isolationKey, "delete").join();
        }
    }

    @Test
    void dynamicRecreateStillRejectsReturnedStaleId() throws Exception {
        try (ContractServer server = new ContractServer()) {
            server.forcedCreateId = "stale-dynamic";
            JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(server.baseUrl(), "stale-dynamic"),
                    dynamicProviderConfig(server.baseUrl()));

            ExecuteCmdResult result = provider.executeCmd("echo dynamic", null, 30, null, null).join();

            assertEquals(StatusCode.SYS_OPERATION_SHELL_EXECUTION_ERROR.getCode(), result.getCode());
            assertTrue(result.getMessage().contains("stale id: stale-dynamic"), result.getMessage());
            assertEquals(0, server.execCount.get());
        }
    }

    @Test
    void dynamicRecreateCreatesNewIdAndDeletesStaleSandbox() throws Exception {
        try (ContractServer server = new ContractServer()) {
            server.existingIds.add("stale-dynamic");
            JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(server.baseUrl(), "stale-dynamic"),
                    dynamicProviderConfig(server.baseUrl()));
            server.existingIds.remove("stale-dynamic");

            ExecuteCmdResult result = provider.executeCmd("echo dynamic", null, 30, null, null).join();

            assertEquals(StatusCode.SUCCESS.getCode(), result.getCode(), result.getMessage());
            assertEquals(1, server.createCount.get());
            assertEquals(List.of("generated-1"), server.createdIds);
            assertTrue(server.deletedIds.contains("stale-dynamic"));
            assertEquals(List.of("generated-1"), server.execIds);
        }
    }

    private static SandboxGatewayConfig pinnedGatewayConfig(String baseUrl, String sandboxId) {
        return JiuwenBoxSandboxProfile.config(baseUrl, Map.of(
                "create_with_sandbox_id", true,
                "sandbox_id", sandboxId));
    }

    private static SandboxGatewayConfig pinnedProviderConfig(String baseUrl, String sandboxId) {
        return providerConfig(baseUrl, Map.of(
                "create_with_sandbox_id", true,
                "sandbox_id", sandboxId));
    }

    private static SandboxGatewayConfig dynamicProviderConfig(String baseUrl) {
        return providerConfig(baseUrl, Map.of());
    }

    private static SandboxGatewayConfig providerConfig(String baseUrl, Map<String, Object> extraParams) {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        launcherConfig.setExtraParams(new LinkedHashMap<>(extraParams));
        SandboxGatewayConfig config = SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(30)
                .build();
        Function<String, String> noEnvironmentPin = name -> null;
        config.getParams().put(JiuwenBoxProviderSupport.ENV_READER_PARAM, noEnvironmentPin);
        config.getParams().put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, "pinned-recreate:" + baseUrl);
        return config;
    }

    private static GatewayInvokeRequest shellRequest(String isolationKey) {
        return GatewayInvokeRequest.builder()
                .opType("shell")
                .method("executeCmd")
                .params(Map.of("command", "echo sandbox-id"))
                .isolationKey(isolationKey)
                .build();
    }

    private static final class ContractServer implements AutoCloseable {
        private final HttpServer server;
        private final Set<String> existingIds = ConcurrentHashMap.newKeySet();
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private final List<String> createdIds = new CopyOnWriteArrayList<>();
        private final List<String> deletedIds = new CopyOnWriteArrayList<>();
        private final List<String> execIds = new CopyOnWriteArrayList<>();
        private final List<String> backgroundIds = new CopyOnWriteArrayList<>();
        private final AtomicInteger createCount = new AtomicInteger();
        private final AtomicInteger execCount = new AtomicInteger();
        private final AtomicInteger generated = new AtomicInteger();
        private volatile String forcedCreateId;

        private ContractServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        private String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(method + " " + path);
                if ("POST".equals(method) && "/api/v1/sandboxes".equals(path)) {
                    handleCreate(exchange, body);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/")) {
                    String[] segments = path.substring("/api/v1/sandboxes/".length()).split("/");
                    String sandboxId = segments[0];
                    if ("GET".equals(method) && segments.length == 1) {
                        if (!existingIds.contains(sandboxId)) {
                            write(exchange, 404, "{\"error\":\"Sandbox '" + sandboxId + "' not found\"}");
                            return;
                        }
                        write(exchange, 200,
                                "{\"id\":\"" + sandboxId + "\",\"phase\":\"ready\",\"runtime\":\"process\"}");
                        return;
                    }
                    if ("POST".equals(method) && segments.length == 2 && "exec".equals(segments[1])) {
                        if (!existingIds.contains(sandboxId)) {
                            write(exchange, 404, "{\"error\":\"Sandbox '" + sandboxId + "' not found\"}");
                            return;
                        }
                        execCount.incrementAndGet();
                        execIds.add(sandboxId);
                        write(exchange, 200, "{\"stdout\":\"ok\\n\",\"stderr\":\"\",\"exit_code\":0}");
                        return;
                    }
                    if ("POST".equals(method) && segments.length == 2 && "exec_background".equals(segments[1])) {
                        if (!existingIds.contains(sandboxId)) {
                            write(exchange, 404, "{\"error\":\"Sandbox '" + sandboxId + "' not found\"}");
                            return;
                        }
                        backgroundIds.add(sandboxId);
                        write(exchange, 200, "{\"job_id\":\"job-1\",\"sandbox_id\":\"" + sandboxId
                                + "\",\"pid\":1,\"started\":true,\"stdout_redirected\":false,"
                                + "\"stderr_redirected\":false}");
                        return;
                    }
                    if ("DELETE".equals(method) && segments.length == 1) {
                        existingIds.remove(sandboxId);
                        deletedIds.add(sandboxId);
                        exchange.sendResponseHeaders(204, -1);
                        return;
                    }
                }
                if ("PUT".equals(method) && "/api/v1/timeout".equals(path)) {
                    write(exchange, 200, "{}");
                    return;
                }
                write(exchange, 404, "{\"error\":\"unexpected\"}");
            } finally {
                exchange.close();
            }
        }

        private void handleCreate(HttpExchange exchange, String body) throws IOException {
            JsonNode json = body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
            String requested = json.path("sandbox_id").asText(null);
            String createdId = forcedCreateId != null
                    ? forcedCreateId
                    : requested == null || requested.isBlank()
                    ? "generated-" + generated.incrementAndGet()
                    : requested;
            if (!existingIds.add(createdId)) {
                write(exchange, 409, "{\"error\":\"sandbox id already exists\"}");
                return;
            }
            createdIds.add(createdId);
            createCount.incrementAndGet();
            write(exchange, 201, "{\"id\":\"" + createdId + "\",\"phase\":\"ready\",\"runtime\":\"process\"}");
        }

        private static void write(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}

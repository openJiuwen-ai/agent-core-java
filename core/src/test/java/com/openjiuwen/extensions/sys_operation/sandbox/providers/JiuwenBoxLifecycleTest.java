/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.config.GatewayInvokeRequest;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxRecord;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxStatus;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.ProviderState;
import com.openjiuwen.core.sysop.sandbox.model.SandboxInfo;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPhase;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UT-A-01 ~ UT-A-12: sandbox lifecycle interface behavior.
 */
class JiuwenBoxLifecycleTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private MockState mock;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        mock = new MockState();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", mock::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        SandboxRegistry.unregisterProvider("ut-fake", "shell");
        SandboxRegistry.unregisterLauncher("ut-fake");
        FakeLauncher.PAUSED.clear();
        FakeLifecycleProvider.STOP_CALLS.set(0);
    }

    @Test
    void createProvisioning_pollsToReady() throws Exception {
        mock.createPhase = "provisioning";
        mock.describePhase = "ready";
        ProviderState state = sandboxState(null, Map.of());
        assertThat(state.getSandboxId()).isEqualTo("sandbox-1");
        assertThat(mock.createCalls.get()).isEqualTo(1);
        assertThat(mock.describeCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(mock.deletedIds).isEmpty();
    }

    @Test
    void createReady_noStatusPolling() throws Exception {
        mock.createPhase = "ready";
        ProviderState state = sandboxState(null, Map.of());
        assertThat(state.getSandboxId()).isEqualTo("sandbox-1");
        assertThat(mock.createCalls.get()).isEqualTo(1);
        assertThat(mock.describeCalls.get()).isZero();
    }

    @Test
    void createError_throwsAndDeletes() {
        mock.createPhase = "error";
        mock.createErrorMessage = "boom";
        ProviderState state = sandboxState(null, Map.of());
        assertThatThrownBy(state::getSandboxId)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("boom");
        assertThat(mock.deletedIds).contains("sandbox-1");
    }

    @Test
    void createTimeout_throwsAndDeletes() {
        mock.createPhase = "provisioning";
        mock.describePhase = "provisioning";
        ProviderState state = sandboxState(null, Map.of(
                "provisioning_timeout_seconds", 1,
                "provisioning_poll_interval_ms", 50));
        assertThatThrownBy(state::getSandboxId)
                .isInstanceOf(TimeoutException.class);
        assertThat(mock.deletedIds).contains("sandbox-1");
    }

    @Test
    void stoppedSandbox_startsBeforeExec() throws Exception {
        mock.phaseById.put("sb-1", "stopped");
        ProviderState state = sandboxState("sb-1", Map.of());
        state.executeWithSandboxRetry(id -> exec(state, id));
        assertThat(mock.startedIds).containsExactly("sb-1");
        assertThat(mock.execCalls.get()).isEqualTo(1);
        assertThat(mock.deletedIds).isEmpty();
    }

    @Test
    void errorSandbox_restartsBeforeExec() throws Exception {
        mock.phaseById.put("sb-1", "error");
        ProviderState state = sandboxState("sb-1", Map.of());
        state.executeWithSandboxRetry(id -> exec(state, id));
        assertThat(mock.restartedIds).containsExactly("sb-1");
        assertThat(mock.execCalls.get()).isEqualTo(1);
    }

    @Test
    void missingSandbox_recreatesAndRetries() throws Exception {
        mock.missingIds.add("stale");
        ProviderState state = sandboxState("stale", Map.of());
        state.executeWithSandboxRetry(id -> exec(state, id));
        assertThat(mock.createCalls.get()).isEqualTo(1);
        assertThat(mock.execCalls.get()).isEqualTo(1);
        assertThat(state.getSandboxId()).isEqualTo("sandbox-1");
    }

    @Test
    void continuousNotFound_stopsAfterMaxRetries() {
        mock.execNotFound = true;
        ProviderState state = sandboxState(null, Map.of());
        assertThatThrownBy(() -> state.executeWithSandboxRetry(id -> exec(state, id)))
                .hasMessageContaining("404");
        assertThat(mock.execCalls.get()).isEqualTo(4);
        assertThat(mock.createCalls.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void execConflict_recoversBeforeRetry() throws Exception {
        mock.execConflictsBeforeSuccess.set(1);
        ProviderState state = sandboxState("sb-1", Map.of());
        state.executeWithSandboxRetry(id -> exec(state, id));
        assertThat(mock.execCalls.get()).isEqualTo(2);
    }

    @Test
    void releasePause_callsStopSandbox() {
        SandboxRegistry.registerLauncher("ut-fake", FakeLauncher.class);
        SandboxRegistry.registerProvider("ut-fake", "shell", FakeLifecycleProvider.class);
        SandboxGateway gateway = new SandboxGateway();
        gateway.handleRequest(fakeConfig(), GatewayInvokeRequest.builder()
                .opType("shell")
                .method("noop")
                .isolationKey("ut-a10")
                .build()).join();

        SandboxRecord record = new SandboxRecord(
                "sb-1", "http://fake", SandboxStatus.RUNNING, "ut-fake", "ut-fake", "");
        gateway.pauseSandbox(record).join();
        assertThat(FakeLifecycleProvider.STOP_CALLS.get()).isEqualTo(1);
    }

    @Test
    void releasePause_fallsBackToLauncher() {
        SandboxRegistry.registerLauncher("ut-fake", FakeLauncher.class);
        SandboxGateway gateway = new SandboxGateway();
        SandboxRecord record = new SandboxRecord(
                "sb-2", "http://fake", SandboxStatus.RUNNING, "ut-fake", "ut-fake", "");
        gateway.pauseSandbox(record).join();
        assertThat(FakeLauncher.PAUSED).contains("sb-2");
    }

    @Test
    void conchStopConflict_keepsCurrentState() {
        mock.runtime = "conch";
        mock.phaseById.put("sb-1", "ready");
        mock.stopConflict = true;
        JiuwenBoxShellProvider provider = provider("sb-1", Map.of());
        SandboxInfo info = provider.stopSandbox("sb-1").join();
        assertThat(info.phase()).isEqualTo(SandboxPhase.READY);
        assertThat(mock.stoppedIds).containsExactly("sb-1");
    }

    private Map<String, Object> exec(ProviderState state, String sandboxId) throws Exception {
        return state.getClient().exec(
                sandboxId, List.of("sh", "-c", "echo ok"), null, 10, null, null);
    }

    private ProviderState sandboxState(String sandboxId, Map<String, Object> extra) {
        return new ProviderState(
                new SandboxEndpoint(baseUrl, sandboxId), config(extra));
    }

    private JiuwenBoxShellProvider provider(String sandboxId, Map<String, Object> extra) {
        return new JiuwenBoxShellProvider(
                new SandboxEndpoint(baseUrl, sandboxId), config(extra));
    }

    private SandboxGatewayConfig config(Map<String, Object> extra) {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        launcherConfig.setExtraParams(new LinkedHashMap<>(extra));
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(10)
                .build();
    }

    private SandboxGatewayConfig fakeConfig() {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig("http://fake");
        launcherConfig.setLauncherType("ut-fake");
        launcherConfig.setSandboxType("ut-fake");
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(5)
                .build();
    }

    private static final class MockState {

        private final AtomicInteger createCalls = new AtomicInteger();
        private final AtomicInteger describeCalls = new AtomicInteger();
        private final AtomicInteger execCalls = new AtomicInteger();
        private final AtomicInteger createSeq = new AtomicInteger();
        private final AtomicInteger execConflictsBeforeSuccess = new AtomicInteger();
        private final List<String> deletedIds = new CopyOnWriteArrayList<>();
        private final List<String> startedIds = new CopyOnWriteArrayList<>();
        private final List<String> stoppedIds = new CopyOnWriteArrayList<>();
        private final List<String> restartedIds = new CopyOnWriteArrayList<>();
        private final Map<String, String> phaseById = new ConcurrentHashMap<>();
        private final Set<String> missingIds = ConcurrentHashMap.newKeySet();
        private volatile String createPhase = "ready";
        private volatile String createErrorMessage = "";
        private volatile String describePhase = "ready";
        private volatile String runtime = "process";
        private volatile boolean execNotFound;
        private volatile boolean stopConflict;

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                if ("POST".equals(method) && "/api/v1/sandboxes".equals(path)) {
                    handleCreate(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/")) {
                    String rest = path.substring("/api/v1/sandboxes/".length());
                    if (rest.contains("/")) {
                        String id = rest.substring(0, rest.indexOf('/'));
                        handleAction(exchange, method, id, rest.substring(rest.indexOf('/') + 1));
                        return;
                    }
                    if ("GET".equals(method)) {
                        handleDescribe(exchange, rest);
                        return;
                    }
                    if ("DELETE".equals(method)) {
                        deletedIds.add(rest);
                        write(exchange, 204, Map.of());
                        return;
                    }
                }
                write(exchange, 404, Map.of("detail", "not found"));
            } finally {
                exchange.close();
            }
        }

        private void handleCreate(HttpExchange exchange) throws IOException {
            createCalls.incrementAndGet();
            String id = "sandbox-" + createSeq.incrementAndGet();
            if ("error".equals(createPhase)) {
                write(exchange, 201, Map.of(
                        "id", id,
                        "phase", "error",
                        "runtime", runtime,
                        "error_message", createErrorMessage));
                return;
            }
            write(exchange, 201, Map.of(
                    "id", id,
                    "phase", createPhase,
                    "runtime", runtime,
                    "pid", 100,
                    "ip_address", "10.0.0.1"));
        }

        private void handleDescribe(HttpExchange exchange, String id) throws IOException {
            describeCalls.incrementAndGet();
            if (missingIds.contains(id)) {
                write(exchange, 404, Map.of("detail", "Sandbox '" + id + "' not found"));
                return;
            }
            write(exchange, 200, info(id));
        }

        private void handleAction(
                HttpExchange exchange, String method, String id, String action) throws IOException {
            if (!"POST".equals(method)) {
                write(exchange, 404, Map.of("detail", "not found"));
                return;
            }
            switch (action) {
                case "start" -> {
                    startedIds.add(id);
                    phaseById.put(id, "ready");
                    write(exchange, 200, info(id));
                }
                case "stop" -> {
                    stoppedIds.add(id);
                    if (stopConflict) {
                        write(exchange, 409, Map.of("detail", "stop unsupported"));
                        return;
                    }
                    phaseById.put(id, "stopped");
                    write(exchange, 200, info(id));
                }
                case "restart" -> {
                    restartedIds.add(id);
                    phaseById.put(id, "ready");
                    write(exchange, 200, info(id));
                }
                case "exec" -> {
                    execCalls.incrementAndGet();
                    if (execNotFound) {
                        write(exchange, 404, Map.of("detail", "Sandbox '" + id + "' not found"));
                        return;
                    }
                    if (execConflictsBeforeSuccess.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                        write(exchange, 409, Map.of("detail", "sandbox not ready"));
                        return;
                    }
                    write(exchange, 200, Map.of("stdout", "ok\n", "stderr", "", "exit_code", 0));
                }
                default -> write(exchange, 404, Map.of("detail", "not found"));
            }
        }

        private Map<String, Object> info(String id) {
            return Map.of(
                    "id", id,
                    "phase", phaseById.getOrDefault(id, describePhase),
                    "runtime", runtime,
                    "pid", 100,
                    "ip_address", "10.0.0.1");
        }

        private void write(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
            byte[] payload = status == 204 ? new byte[0] : JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
            if (payload.length > 0) {
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(payload);
                }
            }
        }
    }

    public static final class FakeLauncher extends SandboxLauncher {

        static final List<String> PAUSED = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                com.openjiuwen.core.sysop.config.SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://fake"));
        }

        @Override
        public CompletableFuture<Void> pause(String sandboxId) {
            PAUSED.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    public static final class FakeLifecycleProvider implements SandboxLifecycleProvider {

        static final AtomicInteger STOP_CALLS = new AtomicInteger();

        @Override
        public String getSandboxId() {
            return "sb-1";
        }

        @Override
        public String getSandboxBaseUrl() {
            return "http://fake";
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxInfo> describeSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(info(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> startSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(info(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> stopSandbox(String sandboxId) {
            STOP_CALLS.incrementAndGet();
            return CompletableFuture.completedFuture(info(sandboxId, SandboxPhase.STOPPED));
        }

        @Override
        public CompletableFuture<SandboxInfo> restartSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(info(sandboxId, SandboxPhase.READY));
        }

        private SandboxInfo info(String sandboxId, SandboxPhase phase) {
            return new SandboxInfo(
                    sandboxId, phase, "process", null, null, null, null, null,
                    Map.of(), "", "", "");
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxShellOperation;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJob;
import com.openjiuwen.core.sysop.sandbox.model.SandboxKillJobResult;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.ProviderState;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UT-B-01 ~ UT-B-11: background job submission, query and termination.
 */
class JiuwenBoxBackgroundJobTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private MockState mock;
    private ProviderState state;

    @BeforeEach
    void setUp() throws Exception {
        mock = new MockState();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", mock::handle);
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        SandboxGatewayConfig config = SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(10)
                .build();
        state = new ProviderState(new SandboxEndpoint(baseUrl, "sb-1"), config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void execBackground_returnsJobId() throws Exception {
        SandboxBackgroundJob job = state.execBackground("sleep 10", null, null, null);
        assertThat(job.jobId()).isEqualTo("job-1");
        assertThat(mock.execBodies).hasSize(1);
        JsonNode body = mock.execBodies.get(0);
        assertThat(body.path("command").isArray()).isTrue();
        assertThat(body.has("timeout_seconds")).isFalse();
        assertThat(body.has("job_id")).isFalse();
        assertThat(body.has("workdir")).isFalse();
    }

    @Test
    void execBackground_customJobId() throws Exception {
        state.execBackground("sleep 10", "/tmp", null, "my-job");
        JsonNode body = mock.execBodies.get(0);
        assertThat(body.path("job_id").asText()).isEqualTo("my-job");
        assertThat(body.path("workdir").asText()).isEqualTo("/tmp");
    }

    @Test
    void execBackground_conflictDoesNotRetry() throws Exception {
        mock.execConflict = true;
        assertThatThrownBy(() -> state.execBackground("sleep 10", null, null, "my-job"))
                .isInstanceOf(JiuwenBoxProviderSupport.JiuwenBoxHttpException.class)
                .hasMessageContaining("409");
        assertThat(mock.execCalls.get()).isEqualTo(1);
        assertThat(state.getSandboxId()).isEqualTo("sb-1");
    }

    @Test
    void execBackground_notReadyConflictRetriesOnce() throws Exception {
        mock.conflictOnceAndStop = true;
        SandboxBackgroundJob job = state.execBackground("sleep 10", null, null, null);
        assertThat(job.jobId()).isEqualTo("job-1");
        assertThat(mock.execCalls.get()).isEqualTo(2);
        assertThat(mock.describeCalls.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void getBackgroundJob_returnsStatus() throws Exception {
        SandboxBackgroundJob job = state.getBackgroundJob("job-1");
        assertThat(job.jobId()).isEqualTo("job-1");
        assertThat(job.isRunning()).isTrue();
        assertThat(job.pid()).isEqualTo(4321L);
    }

    @Test
    void listBackgroundJobs_runningOnlyTrue() throws Exception {
        List<SandboxBackgroundJob> jobs = state.listBackgroundJobs(true);
        assertThat(jobs).hasSize(1);
        assertThat(mock.lastRunningOnly).isEqualTo("true");
    }

    @Test
    void listBackgroundJobs_defaultFalse() throws Exception {
        List<SandboxBackgroundJob> jobs = state.listBackgroundJobs(false);
        assertThat(jobs).hasSize(1);
        assertThat(mock.lastRunningOnly).isEqualTo("false");
    }

    @Test
    void killBackgroundJob_signal9() throws Exception {
        SandboxKillJobResult result = state.killBackgroundJob("job-1", 9);
        assertThat(result.isKilled()).isTrue();
        assertThat(mock.killBodies).hasSize(1);
        assertThat(mock.killBodies.get(0).path("signal").asInt()).isEqualTo(9);
    }

    @Test
    void killBackgroundJob_noSignal() throws Exception {
        state.killBackgroundJob("job-1", null);
        assertThat(mock.killBodies).hasSize(1);
        assertThat(mock.killBodies.get(0).has("signal")).isFalse();
    }

    @Test
    void reflectionMethodsExist() {
        List<String> names = List.of(
                "executeCmdBackground", "getBackgroundJob", "listBackgroundJobs", "killBackgroundJob");
        for (String name : names) {
            assertThat(List.of(JiuwenBoxShellProvider.class.getMethods()))
                    .anyMatch(method -> method.getName().equals(name));
        }
    }

    @Test
    void toolCardsExcludeBackgroundQueryTools() {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig("http://127.0.0.1:1");
        launcherConfig.setSandboxType("jiuwenbox");
        SandboxGatewayConfig config = SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .build();
        List<String> names = new SandboxShellOperation(config).listTools().stream()
                .map(ToolCard::getName)
                .toList();
        assertThat(names).contains("execute_cmd_background");
        assertThat(names).doesNotContain(
                "get_background_job", "list_background_jobs", "kill_background_job");
    }

    private static final class MockState {

        private final AtomicInteger execCalls = new AtomicInteger();
        private final AtomicInteger describeCalls = new AtomicInteger();
        private final List<JsonNode> execBodies = new CopyOnWriteArrayList<>();
        private final List<JsonNode> killBodies = new CopyOnWriteArrayList<>();
        private volatile String lastRunningOnly;
        private volatile boolean execConflict;
        private volatile boolean conflictOnceAndStop;
        private volatile String phase = "ready";

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                if ("GET".equals(method) && "/api/v1/sandboxes/sb-1".equals(path)) {
                    describeCalls.incrementAndGet();
                    write(exchange, 200, Map.of(
                            "id", "sb-1", "phase", phase, "runtime", "process"));
                    return;
                }
                if ("POST".equals(method) && "/api/v1/sandboxes/sb-1/exec_background".equals(path)) {
                    execCalls.incrementAndGet();
                    execBodies.add(JSON.readTree(exchange.getRequestBody()));
                    if (execConflict) {
                        write(exchange, 409, Map.of("detail", "job id already exists"));
                        return;
                    }
                    if (conflictOnceAndStop && execCalls.get() == 1) {
                        phase = "stopped";
                        write(exchange, 409, Map.of("detail", "sandbox not ready"));
                        return;
                    }
                    write(exchange, 200, job("job-1"));
                    return;
                }
                if ("GET".equals(method) && "/api/v1/sandboxes/sb-1/background/job-1".equals(path)) {
                    write(exchange, 200, job("job-1"));
                    return;
                }
                if ("GET".equals(method) && "/api/v1/sandboxes/sb-1/background".equals(path)) {
                    lastRunningOnly = query(exchange, "running_only");
                    write(exchange, 200, Map.of("items", List.of(job("job-1"))));
                    return;
                }
                if ("POST".equals(method)
                        && "/api/v1/sandboxes/sb-1/background/job-1/kill".equals(path)) {
                    killBodies.add(JSON.readTree(exchange.getRequestBody()));
                    write(exchange, 200, Map.of("job_id", "job-1", "killed", true));
                    return;
                }
                if ("POST".equals(method) && path.endsWith("/start")) {
                    phase = "ready";
                    write(exchange, 200, Map.of(
                            "id", "sb-1", "phase", "ready", "runtime", "process"));
                    return;
                }
                write(exchange, 404, Map.of("detail", "not found"));
            } finally {
                exchange.close();
            }
        }

        private Map<String, Object> job(String jobId) {
            return Map.of(
                    "job_id", jobId,
                    "sandbox_id", "sb-1",
                    "pid", 4321,
                    "running", true,
                    "started", true,
                    "command", List.of("sh", "-c", "sleep 10"));
        }

        private String query(HttpExchange exchange, String key) {
            String raw = exchange.getRequestURI().getRawQuery();
            if (raw == null) {
                return null;
            }
            for (String part : raw.split("&")) {
                int index = part.indexOf('=');
                if (index > 0 && key.equals(part.substring(0, index))) {
                    return part.substring(index + 1);
                }
            }
            return null;
        }

        private void write(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
            byte[] payload = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        }
    }
}

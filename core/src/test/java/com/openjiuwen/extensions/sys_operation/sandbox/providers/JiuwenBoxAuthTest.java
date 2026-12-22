/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJob;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJobRequest;
import com.openjiuwen.core.sysop.sandbox.model.SandboxInfo;
import com.openjiuwen.core.sysop.sandbox.model.SandboxKillJobResult;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.JiuwenBoxClient;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.JiuwenBoxHttpException;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.JiuwenBoxTransport;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.ProviderState;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.TransportRequest;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.TransportResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Bearer token resolution
 * ({@code params._ojw_auth_headers} Authorization &gt; client ctor arg &gt;
 * {@code JIUWENBOX_API_TOKEN}), header merging, 401 handling, and transport selection (TCP /
 * Unix domain socket).
 */
class JiuwenBoxAuthTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private MockAuthState mock;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        mock = new MockAuthState();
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
    }

    @Test
    void clientApiToken_sent() throws Exception {
        try (JiuwenBoxClient client = new JiuwenBoxClient(baseUrl, 10, null,
                "client-token", Map.of())) {
            client.exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
        }

        assertThat(mock.authorizationHeaders).containsExactly("Bearer client-token");
    }

    @Test
    void paramsAuthorizationHeader_injected() throws Exception {
        exec(config(Map.of(), Map.of(JiuwenBoxProviderSupport.PARAM_AUTH_HEADERS,
                Map.of("Authorization", "Bearer params-token"))));

        assertThat(mock.authorizationHeaders).containsExactly("Bearer params-token");
    }

    @Test
    void paramsAuthorization_winsOverCtorTokenAndEnv() throws Exception {
        try (JiuwenBoxClient client = new JiuwenBoxClient(baseUrl, 10, null, "ctor-token",
                Map.of("Authorization", "Bearer runtime-token"))) {
            client.exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
        }

        assertThat(mock.authorizationHeaders).containsExactly("Bearer runtime-token");
    }

    @Test
    void paramsAuthorization_isCaseInsensitive() throws Exception {
        try (JiuwenBoxClient client = new JiuwenBoxClient(baseUrl, 10, null, "ctor-token",
                Map.of("authorization", "Bearer lower-token"))) {
            client.exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
        }

        assertThat(mock.authorizationHeaders).containsExactly("Bearer lower-token");
    }

    @Test
    void blankParamsAuthorization_fallsBackToToken() throws Exception {
        try (JiuwenBoxClient client = new JiuwenBoxClient(baseUrl, 10, null, "ctor-token",
                Map.of("Authorization", "   "))) {
            client.exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
        }

        assertThat(mock.authorizationHeaders).containsExactly("Bearer ctor-token");
    }

    @Test
    void nonAuthorizationHeadersKeepTokenFallback() throws Exception {
        try (JiuwenBoxClient client = new JiuwenBoxClient(baseUrl, 10, null, "ctor-token",
                Map.of("X-Api-Key", "key-1"))) {
            client.exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
        }

        assertThat(mock.authorizationHeaders).containsExactly("Bearer ctor-token");
        assertThat(mock.apiKeys).containsExactly("key-1");
    }

    @Test
    void launcherApiToken_ignored() throws Exception {
        Assumptions.assumeTrue(envToken() == null,
                "JIUWENBOX_API_TOKEN would mask the absence of launcher-token");
        // launcher.extra_params 中的 api_token 不参与鉴权；未配置环境变量时不应发送 Authorization。
        exec(config(Map.of("api_token", "launcher-token"), Map.of()));

        assertThat(mock.authorizationHeaders).isEmpty();
    }

    @Test
    void envVarToken_injected() throws Exception {
        String envToken = envToken();
        Assumptions.assumeTrue(envToken != null,
                "JIUWENBOX_API_TOKEN is not configured in this environment");

        exec(config(Map.of(), Map.of()));

        assertThat(mock.authorizationHeaders).containsExactly("Bearer " + envToken);
    }

    @Test
    void explicitBlankToken_disablesEnvFallback() throws Exception {
        // 对齐 Python：显式空白 token 表示"关闭"，不再回退 JIUWENBOX_API_TOKEN。
        try (JiuwenBoxClient client = new JiuwenBoxClient(baseUrl, 10, null, "   ", Map.of())) {
            client.exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
        }

        assertThat(mock.authorizationHeaders).isEmpty();
    }

    @Test
    void toString_masksAuthorizationHeaders() {
        Map<String, String> authHeaders = new LinkedHashMap<>();
        authHeaders.put("Authorization", "Bearer top-secret");
        Map<String, String> authQueryParams = new LinkedHashMap<>();
        authQueryParams.put("api_key", "query-secret");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(JiuwenBoxProviderSupport.PARAM_AUTH_HEADERS,
                Map.of("Authorization", "Bearer nested-secret"));
        params.put("root_path", "/workspace");
        SandboxGatewayConfig config = SandboxGatewayConfig.builder()
                .authHeaders(authHeaders)
                .authQueryParams(authQueryParams)
                .params(params)
                .build();

        String text = config.toString();

        assertThat(text).doesNotContain("top-secret", "query-secret", "nested-secret");
        assertThat(text).contains("authHeaders={Authorization=***}");
        assertThat(text).contains("authQueryParams={api_key=***}");
        assertThat(text).contains("_ojw_auth_headers={Authorization=***}");
        assertThat(text).contains("root_path=/workspace");
    }

    @Test
    void unauthorized401_noRetry() {
        mock.execStatus = 401;
        SandboxGatewayConfig config = config(Map.of(),
                Map.of(JiuwenBoxProviderSupport.PARAM_AUTH_HEADERS,
                        Map.of("Authorization", "Bearer bad-token")));
        ProviderState state = new ProviderState(new SandboxEndpoint(baseUrl, "sb-1"), config);

        assertThatThrownBy(() -> state.getClient().exec(
                "sb-1", List.of("echo", "ok"), null, 10, null, null))
                .isInstanceOfSatisfying(JiuwenBoxHttpException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(401));
        assertThat(mock.execCalls.get()).isEqualTo(1);
    }

    @Test
    void udsEndpoint_parsing() {
        Path expected = Paths.get("/abs/jiuwenbox.sock");
        assertThat(JiuwenBoxProviderSupport.resolveUdsPath("unix:///abs/jiuwenbox.sock")).isEqualTo(expected);
        assertThat(JiuwenBoxProviderSupport.resolveUdsPath("unix:/abs/jiuwenbox.sock")).isEqualTo(expected);
        assertThat(JiuwenBoxProviderSupport.resolveUdsPath("/abs/jiuwenbox.sock")).isEqualTo(expected);
        assertThat(JiuwenBoxProviderSupport.resolveUdsPath("http://127.0.0.1:8321")).isNull();
    }

    @Test
    void windowsUds_unsupported() {
        if (isWindows()) {
            assertThatThrownBy(() ->
                    JiuwenBoxProviderSupport.createTransport("unix:///abs/jiuwenbox.sock", null))
                    .isInstanceOf(UnsupportedOperationException.class);
        } else {
            assertThat(JiuwenBoxProviderSupport.createTransport("unix:///abs/jiuwenbox.sock", null))
                    .isInstanceOf(JiuwenBoxProviderSupport.UnixTransport.class);
        }
    }

    /**
     * UT-E-10: every interface that is routed through {@code JiuwenBoxTransport} must work over a
     * Unix domain socket, not only the health/create/exec smoke path. Upload/download are excluded
     * because they bypass the transport (documented gap), everything else is asserted here.
     */
    @Test
    void udsRoundTrip() throws Exception {
        Assumptions.assumeFalse(isWindows(), "Unix domain sockets are not available on Windows");
        Path socket = tempDir.resolve("jiuwenbox.sock");
        try (UdsHttpServer uds = new UdsHttpServer(socket)) {
            String udsBaseUrl = "unix://" + socket.toAbsolutePath();

            try (JiuwenBoxTransport transport = JiuwenBoxProviderSupport.createTransport(udsBaseUrl, null)) {
                TransportResponse health = transport.send(
                        new TransportRequest("GET", "/health", Map.of(), null, Duration.ofSeconds(5)));
                assertThat(health.statusCode()).isEqualTo(200);
                assertThat(health.bodyText()).contains("ok");
            }

            try (JiuwenBoxClient client = new JiuwenBoxClient(udsBaseUrl, 5, null, Map.of())) {
                SandboxInfo created = client.createSandboxRef(Map.of());
                assertThat(created.id()).isEqualTo("sb-uds");
                assertThat(created.ready()).isTrue();

                assertThat(client.getSandbox("sb-uds").runtime()).isEqualTo("process");

                assertThat(client.startSandbox("sb-uds").ready()).isTrue();
                assertThat(client.stopSandbox("sb-uds").ready()).isTrue();
                assertThat(client.restartSandbox("sb-uds").ready()).isTrue();

                assertThat(client.exec("sb-uds", List.of("echo", "uds"), null, 5, null, null)
                        .get("stdout")).isEqualTo("uds-ok\n");

                SandboxBackgroundJob submitted = client.execBackground(
                        "sb-uds", new SandboxBackgroundJobRequest(
                                List.of("sleep", "10"), null, null, null, null));
                assertThat(submitted.jobId()).isEqualTo("job-1");
                assertThat(submitted.isStarted()).isTrue();
                assertThat(client.getBackgroundJob("sb-uds", "job-1").isRunning()).isFalse();
                assertThat(client.listBackgroundJobs("sb-uds", true).get(0).jobId()).isEqualTo("job-1");
                assertThat(client.killBackgroundJob("sb-uds", "job-1", 15).isKilled()).isTrue();

                assertThat(client.getDefaultPolicy()).containsEntry("policy_mode", "override");
                assertThat(client.updateDefaultPolicy(SandboxPolicyUpdateRequest.batch(
                        Map.of("network", Map.of()), "override", false, true)))
                        .containsEntry("updated_sandboxes", 1);
                assertThat(client.getSandboxPolicy("sb-uds")).containsEntry("policy_mode", "override");
                assertThat(client.updateSandboxPolicy("sb-uds", SandboxPolicyUpdateRequest.sandbox(
                        Map.of("network", Map.of()), "append")))
                        .containsEntry("policy_mode", "override");

                client.setIdleTimeout(120, null);

                List<Map<String, Object>> files = client.listFiles(
                        "sb-uds", "/tmp", false, null, true, false);
                assertThat(files).hasSize(1);
                assertThat(String.valueOf(files.get(0).get("name"))).isEqualTo("f.txt");

                List<Map<String, Object>> matches = client.searchFiles(
                        "sb-uds", "/tmp", "*.txt", null);
                assertThat(matches).hasSize(1);
                assertThat(String.valueOf(matches.get(0).get("path"))).isEqualTo("/tmp/f.txt");

                client.deleteSandbox("sb-uds");
            }

            assertThat(uds.requestLines)
                    .as("every call must go through the Unix socket transport")
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes "))
                    .anyMatch(line -> line.startsWith("GET /api/v1/sandboxes/sb-uds "))
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes/sb-uds/start "))
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes/sb-uds/stop "))
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes/sb-uds/restart "))
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes/sb-uds/exec "))
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes/sb-uds/exec_background "))
                    .anyMatch(line -> line.startsWith("GET /api/v1/sandboxes/sb-uds/background?"))
                    .anyMatch(line -> line.startsWith("POST /api/v1/sandboxes/sb-uds/background/job-1/kill "))
                    .anyMatch(line -> line.equals("GET /api/v1/policies HTTP/1.1"))
                    .anyMatch(line -> line.equals("PUT /api/v1/policies HTTP/1.1"))
                    .anyMatch(line -> line.startsWith("GET /api/v1/policies/sb-uds "))
                    .anyMatch(line -> line.startsWith("PUT /api/v1/policies/sb-uds "))
                    .anyMatch(line -> line.startsWith("PUT /api/v1/timeout "))
                    .anyMatch(line -> line.startsWith("GET /api/v1/sandboxes/sb-uds/files?"))
                    .anyMatch(line -> line.startsWith("GET /api/v1/sandboxes/sb-uds/search?"))
                    .anyMatch(line -> line.startsWith("DELETE /api/v1/sandboxes/sb-uds "));
        }
    }

    /**
     * UT-E-11: authentication headers must survive the hand-written UDS framing, so that
     * runtime-injected Authorization headers work for unix endpoints as well.
     */
    @Test
    void udsAuthHeader_sent() throws Exception {
        Assumptions.assumeFalse(isWindows(), "Unix domain sockets are not available on Windows");
        Path socket = tempDir.resolve("jiuwenbox-auth.sock");
        try (UdsHttpServer uds = new UdsHttpServer(socket)) {
            String udsBaseUrl = "unix://" + socket.toAbsolutePath();
            try (JiuwenBoxClient client = new JiuwenBoxClient(
                    udsBaseUrl, 5, null, Map.of("Authorization", "Bearer uds-token"))) {
                client.getSandbox("sb-uds");
            }

            assertThat(uds.authorizationHeaders).containsExactly("Bearer uds-token");
        }
    }

    /**
     * UT-E-12: the UDS transport keeps a single keep-alive connection instead of opening one socket
     * per request.
     */
    @Test
    void udsKeepAlive_reusesConnection() throws Exception {
        Assumptions.assumeFalse(isWindows(), "Unix domain sockets are not available on Windows");
        Path socket = tempDir.resolve("jiuwenbox-keepalive.sock");
        try (UdsHttpServer uds = new UdsHttpServer(socket)) {
            uds.keepAlive = true;
            String udsBaseUrl = "unix://" + socket.toAbsolutePath();

            try (JiuwenBoxClient client = new JiuwenBoxClient(udsBaseUrl, 5, null, Map.of())) {
                client.getSandbox("sb-uds");
                client.getSandbox("sb-uds");
                client.getSandbox("sb-uds");
            }

            assertThat(uds.requestLines).hasSize(3);
            assertThat(uds.connections.get()).as("keep-alive must reuse the socket").isEqualTo(1);
        }
    }

    /**
     * UT-E-13: chunked responses (no Content-Length) must be decoded by the UDS transport.
     */
    @Test
    void udsChunkedResponse_decoded() throws Exception {
        Assumptions.assumeFalse(isWindows(), "Unix domain sockets are not available on Windows");
        Path socket = tempDir.resolve("jiuwenbox-chunked.sock");
        try (UdsHttpServer uds = new UdsHttpServer(socket)) {
            uds.chunked = true;
            String udsBaseUrl = "unix://" + socket.toAbsolutePath();

            try (JiuwenBoxClient client = new JiuwenBoxClient(udsBaseUrl, 5, null, Map.of())) {
                assertThat(client.getSandbox("sb-uds").id()).isEqualTo("sb-uds");
                assertThat(client.listBackgroundJobs("sb-uds", false).get(0).jobId()).isEqualTo("job-1");
            }
        }
    }

    /**
     * UT-E-14: non-2xx responses over UDS must surface the status code and the server body instead
     * of being turned into a transport-level failure.
     */
    @Test
    void udsError_surfacesStatusAndBody() throws Exception {
        Assumptions.assumeFalse(isWindows(), "Unix domain sockets are not available on Windows");
        Path socket = tempDir.resolve("jiuwenbox-error.sock");
        try (UdsHttpServer uds = new UdsHttpServer(socket)) {
            uds.errorStatus = 400;
            String udsBaseUrl = "unix://" + socket.toAbsolutePath();

            try (JiuwenBoxClient client = new JiuwenBoxClient(udsBaseUrl, 5, null, Map.of())) {
                assertThatThrownBy(() -> client.getSandbox("sb-uds"))
                        .isInstanceOfSatisfying(JiuwenBoxHttpException.class, exception -> {
                            assertThat(exception.getStatusCode()).isEqualTo(400);
                            assertThat(exception.getMessage()).contains("injected failure");
                        });
            }
        }
    }

    private void exec(SandboxGatewayConfig config) throws Exception {
        ProviderState state = new ProviderState(new SandboxEndpoint(baseUrl, "sb-1"), config);
        state.getClient().exec("sb-1", List.of("echo", "ok"), null, 10, null, null);
    }

    private SandboxGatewayConfig config(
            Map<String, Object> extraParams, Map<String, Object> params) {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        launcherConfig.setExtraParams(new LinkedHashMap<>(extraParams));
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .params(new LinkedHashMap<>(params))
                .timeoutSeconds(10)
                .build();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String envToken() {
        String value = System.getenv("JIUWENBOX_API_TOKEN");
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static final class MockAuthState {

        private final AtomicInteger execCalls = new AtomicInteger();
        private final List<String> authorizationHeaders = new CopyOnWriteArrayList<>();
        private final List<String> apiKeys = new CopyOnWriteArrayList<>();
        private volatile int execStatus = 200;

        private void handle(HttpExchange exchange) throws IOException {
            try {
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (authorization != null) {
                    authorizationHeaders.add(authorization);
                }
                String apiKey = exchange.getRequestHeaders().getFirst("X-Api-Key");
                if (apiKey != null) {
                    apiKeys.add(apiKey);
                }
                String path = exchange.getRequestURI().getPath();
                if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/exec")) {
                    execCalls.incrementAndGet();
                    if (execStatus != 200) {
                        write(exchange, execStatus, Map.of("detail", "unauthorized"));
                        return;
                    }
                    write(exchange, 200, Map.of("stdout", "ok\n", "stderr", "", "exit_code", 0));
                    return;
                }
                write(exchange, 404, Map.of("detail", "not found"));
            } finally {
                exchange.close();
            }
        }

        private void write(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    /**
     * HTTP/1.1 responder over a Unix domain socket that routes the whole sandbox API surface used
     * by {@code JiuwenBoxClient}, so the hand-written UDS framing can be exercised without a real
     * jiuwenbox server. Keep-alive, chunked responses and error injection are switchable.
     */
    private static final class UdsHttpServer implements AutoCloseable {

        private static final String SANDBOX_JSON =
                "{\"id\":\"sb-uds\",\"phase\":\"ready\",\"runtime\":\"process\"}";

        private final Path socketPath;
        private final ServerSocketChannel serverChannel;
        private final Thread worker;
        private final AtomicInteger connections = new AtomicInteger();
        private final List<String> requestLines = new CopyOnWriteArrayList<>();
        private final List<String> authorizationHeaders = new CopyOnWriteArrayList<>();
        private volatile boolean running = true;
        private volatile boolean keepAlive;
        private volatile boolean chunked;
        private volatile int errorStatus;

        private UdsHttpServer(Path socketPath) throws IOException {
            this.socketPath = socketPath;
            Files.deleteIfExists(socketPath);
            serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            serverChannel.bind(UnixDomainSocketAddress.of(socketPath));
            worker = new Thread(this::loop, "jiuwenbox-uds-mock");
            worker.setDaemon(true);
            worker.start();
        }

        private void loop() {
            while (running) {
                try (SocketChannel channel = serverChannel.accept()) {
                    connections.incrementAndGet();
                    serve(channel);
                } catch (IOException exception) {
                    if (!running) {
                        return;
                    }
                }
            }
        }

        private void serve(SocketChannel channel) throws IOException {
            InputStream input = new BufferedInputStream(Channels.newInputStream(channel));
            OutputStream output = new BufferedOutputStream(Channels.newOutputStream(channel));
            while (true) {
                String requestLine = readLine(input);
                if (requestLine == null || requestLine.isBlank()) {
                    return;
                }
                int contentLength = 0;
                String line;
                while ((line = readLine(input)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon <= 0) {
                        continue;
                    }
                    String name = line.substring(0, colon).trim();
                    String value = line.substring(colon + 1).trim();
                    if ("content-length".equalsIgnoreCase(name)) {
                        contentLength = Integer.parseInt(value);
                    } else if ("authorization".equalsIgnoreCase(name)) {
                        authorizationHeaders.add(value);
                    }
                }
                if (contentLength > 0) {
                    input.readNBytes(contentLength);
                }
                requestLines.add(requestLine);
                String[] parts = requestLine.split(" ");
                String target = parts[1];
                int query = target.indexOf('?');
                if (query >= 0) {
                    target = target.substring(0, query);
                }
                write(output, route(parts[0], target));
                if (!keepAlive) {
                    return;
                }
            }
        }

        private Route route(String method, String path) {
            if (errorStatus != 0) {
                return new Route(errorStatus, "{\"detail\":\"injected failure\"}");
            }
            if ("/health".equals(path)) {
                return new Route(200, "{\"status\":\"ok\"}");
            }
            if ("/api/v1/policies".equals(path)) {
                return new Route(200, "GET".equals(method)
                        ? "{\"policy_mode\":\"override\"}"
                        : "{\"updated_sandboxes\":1}");
            }
            if (path.startsWith("/api/v1/policies/")) {
                return new Route(200, "{\"policy_mode\":\"override\"}");
            }
            if ("/api/v1/timeout".equals(path)) {
                return new Route(200, "{}");
            }
            if ("/api/v1/sandboxes".equals(path)) {
                return new Route(200, SANDBOX_JSON);
            }
            if (!path.startsWith("/api/v1/sandboxes/")) {
                return new Route(404, "{\"detail\":\"not found\"}");
            }
            if (path.endsWith("/exec_background")) {
                return new Route(200, "{\"job_id\":\"job-1\",\"pid\":4321,\"running\":true,"
                        + "\"started\":true,\"stdout_redirected\":true,\"stderr_redirected\":true}");
            }
            if (path.endsWith("/exec")) {
                return new Route(200, "{\"stdout\":\"uds-ok\\n\",\"stderr\":\"\",\"exit_code\":0}");
            }
            if (path.endsWith("/kill")) {
                return new Route(200, "{\"job_id\":\"job-1\",\"killed\":true,\"exit_code\":143}");
            }
            if (path.contains("/background/")) {
                return new Route(200, "{\"job_id\":\"job-1\",\"running\":false,\"exit_code\":0}");
            }
            if (path.endsWith("/background")) {
                return new Route(200, "{\"items\":[{\"job_id\":\"job-1\",\"running\":true}]}");
            }
            if (path.endsWith("/files")) {
                return new Route(200, "{\"items\":[{\"name\":\"f.txt\",\"path\":\"/tmp/f.txt\","
                        + "\"is_directory\":false}]}");
            }
            if (path.endsWith("/search")) {
                return new Route(200, "{\"items\":[{\"path\":\"/tmp/f.txt\"}]}");
            }
            if (path.endsWith("/start") || path.endsWith("/stop") || path.endsWith("/restart")) {
                return new Route(200, SANDBOX_JSON);
            }
            if (path.startsWith("/api/v1/sandboxes/")) {
                return new Route(200, SANDBOX_JSON);
            }
            return new Route(404, "{\"detail\":\"not found\"}");
        }

        private void write(OutputStream output, Route route) throws IOException {
            byte[] bytes = route.body().getBytes(StandardCharsets.UTF_8);
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(route.status()).append(" OK\r\n");
            head.append("Content-Type: application/json\r\n");
            if (chunked) {
                head.append("Transfer-Encoding: chunked\r\n");
            } else {
                head.append("Content-Length: ").append(bytes.length).append("\r\n");
            }
            head.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
            output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            if (chunked) {
                int step = Math.max(1, bytes.length / 3);
                for (int start = 0; start < bytes.length; start += step) {
                    int end = Math.min(bytes.length, start + step);
                    output.write((Integer.toHexString(end - start) + "\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    output.write(bytes, start, end - start);
                    output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                }
                output.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                output.write(bytes);
            }
            output.flush();
        }

        private record Route(int status, String body) {
        }

        private static String readLine(InputStream input) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int current;
            while ((current = input.read()) != -1) {
                if (current == '\n') {
                    break;
                }
                if (current != '\r') {
                    line.write(current);
                }
            }
            if (current == -1 && line.size() == 0) {
                return null;
            }
            return line.toString(StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws IOException {
            running = false;
            serverChannel.close();
            Files.deleteIfExists(socketPath);
        }
    }
}

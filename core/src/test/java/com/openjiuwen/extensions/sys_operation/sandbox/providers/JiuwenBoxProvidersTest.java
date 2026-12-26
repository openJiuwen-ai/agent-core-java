/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListDirsResult;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.SearchFilesResult;
import com.openjiuwen.core.sysop.result.WriteFileResult;
import com.openjiuwen.core.sysop.sandbox.SandboxPolicyService;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJob;
import com.openjiuwen.core.sysop.sandbox.model.SandboxKillJobResult;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.ProviderState;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mirrors Python's {@code openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox} and
 * the related jiuwenbox Python tests in
 * {@code tests/unit_tests/extensions/sys_operation/sandbox/test_jiuwenbox.py},
 * {@code test_jiuwenbox_fs_operation.py},
 * {@code test_jiuwenbox_shell_operation.py}, and
 * {@code test_jiuwenbox_code_operation.py}.
 */
class JiuwenBoxProvidersTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        JiuwenBoxProviderSupport.clearSharedSandbox("http://127.0.0.1");
    }

    @Test
    void injectedClientFailureDoesNotReplaceEitherClient() throws Exception {
        HttpClient shared = AioProviderSupport.DefaultTransport.SHARED.client();
        assertEquals(HttpClient.Version.HTTP_1_1, shared.version());
        HttpClient injected = mock(HttpClient.class);
        var closed = new IOException("selector manager closed");
        when(injected.send(any(HttpRequest.class), any())).thenThrow(closed);
        var config = SandboxGatewayConfig.builder().build();
        config.getParams().put("_ojw_http_client", injected);
        var endpoint = new SandboxEndpoint("http://sandbox.mock", null);
        var client = new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getClient();

        assertSame(closed, assertThrows(IOException.class, () -> client.createSandbox(Map.of())));
        assertSame(closed, assertThrows(IOException.class, () -> client.createSandbox(Map.of())));
        verify(injected, times(2)).send(any(HttpRequest.class), any());
        assertSame(shared, AioProviderSupport.DefaultTransport.SHARED.client());
    }

    @Test
    void sandboxGatewayRegistersBuiltinJiuwenBoxProviders() {
        new SandboxGateway();

        assertSame(JiuwenBoxFsProvider.class, SandboxRegistry.getProviderCls("jiuwenbox", "fs"));
        assertSame(JiuwenBoxShellProvider.class, SandboxRegistry.getProviderCls("jiuwenbox", "shell"));
        assertSame(JiuwenBoxCodeProvider.class, SandboxRegistry.getProviderCls("jiuwenbox", "code"));
    }

    @Test
    void fileWriteVerifiesModeInsideTheUploadSandbox() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        var fs = new JiuwenBoxFsProvider(new SandboxEndpoint(url, null), gatewayConfig(url, Map.of()));
        var data = fs.writeFile("/data", "x", "text", false, false, false, true, "644", null, null);
        assertEquals(0, data.join().getCode());
        assertTrue(state.permissionCommand.contains("chmod 644 -- '/data'"));
        assertTrue(state.permissionCommand.contains("stat -c %a -- '/data'"));
        state.forceNonZeroExit = true;
        var script = fs.writeFile("/run", new byte[] {1}, "bytes", false, false, false, true, "755", null, null);
        assertNotEquals(0, script.join().getCode());
        assertTrue(state.permissionCommand.contains("chmod 755 -- '/run'"));
    }

    @Test
    void providersShareAutoCreatedSandboxAndUploadPreservedFiles() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        Path preserveFile = tempDir.resolve("preserve.txt");
        Files.writeString(preserveFile, "preserved-content", StandardCharsets.UTF_8);

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(
                "preserve_files_upload", List.of(Map.of(
                        "host_path", preserveFile.toString(),
                        "sandbox_path", "/persisted/preserve.txt",
                        "kind", "file"))));
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);

        JiuwenBoxFsProvider fsProvider = new JiuwenBoxFsProvider(endpoint, config);
        JiuwenBoxShellProvider shellProvider = new JiuwenBoxShellProvider(endpoint, config);
        JiuwenBoxCodeProvider codeProvider = new JiuwenBoxCodeProvider(endpoint, config);

        ReadFileResult readResult = fsProvider.readFile(
                "/persisted/preserve.txt",
                "text",
                null,
                null,
                null,
                "utf-8",
                0,
                null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), readResult.getCode());
        assertEquals("preserved-content", readResult.getData().getContent());

        ExecuteCmdResult shellResult = shellProvider.executeCmd(
                "echo shared-sandbox",
                null,
                30,
                null,
                null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), shellResult.getCode());
        assertTrue(shellResult.getData().getStdout().contains("shared-sandbox"));

        ExecuteCodeResult codeResult = codeProvider.executeCode(
                "print('code-shared')",
                "python",
                30,
                null,
                null,
                null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), codeResult.getCode());
        assertTrue(codeResult.getData().getStdout().contains("code-shared"));

        SearchFilesResult searchResult = fsProvider.searchFiles("/persisted", "*.txt", null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), searchResult.getCode());
        assertEquals(List.of("preserve.txt"),
                searchResult.getData().getMatchingFiles().stream().map(item -> item.getName()).toList());
        assertEquals(1, state.createCalls.get(), "fs/shell/code should reuse one shared sandbox");
    }

    @Test
    void shellProviderPreRoutesExcludedCommandToLocalHost() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of("excluded_commands", List.of("echo*")));
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, "existing-sandbox");

        JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(endpoint, config);
        ExecuteCmdResult result = provider.executeCmd("echo local-pre-route", null, 30, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertTrue(result.getData().getStdout().toLowerCase().contains("local-pre-route"));
        assertEquals(0, state.execCalls.get(), "pre-routed command should not hit sandbox exec");
    }

    @Test
    void shellProviderFallsBackToLocalWhenSandboxReturnsNonZeroExit() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.forceNonZeroExit = true;
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of("fallback_on_failure", true));
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, "existing-sandbox");

        JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(endpoint, config);
        ExecuteCmdResult result = provider.executeCmd("echo fallback-local", null, 30, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertTrue(result.getData().getStdout().toLowerCase().contains("fallback-local"));
        assertEquals(1, state.execCalls.get());
    }

    @Test
    void codeProviderRecreatesSandboxWhenServerReturnsSandboxNotFound() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.staleSandboxId = "stale-sandbox";
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, "stale-sandbox");

        JiuwenBoxCodeProvider provider = new JiuwenBoxCodeProvider(endpoint, config);
        ExecuteCodeResult result = provider.executeCode(
                "print('code-ok')",
                "python",
                30,
                null,
                null,
                null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertTrue(result.getData().getStdout().contains("code-ok"));
        assertEquals(1, state.createCalls.get(), "sandbox should be recreated exactly once");
        assertEquals(List.of("stale-sandbox"), state.deletedSandboxIds);
    }

    @Test
    void shellProviderDoesNotAttemptHttp2UpgradeOverPlainHttp() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, "existing-sandbox");

        JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(endpoint, config);
        ExecuteCmdResult result = provider.executeCmd("echo plain-http", null, 30, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertEquals(0, state.upgradeHeaderRequests.get(),
                "plain-HTTP sandbox must not receive an h2c upgrade attempt");
    }

    private HttpServer startServer(MockJiuwenBoxState state) throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> state.handle(exchange));
        httpServer.start();
        return httpServer;
    }

    private static void assertConnectionFailureReason(String message) {
        assertNotNull(message);
        int marker = message.indexOf("reason: ");
        assertTrue(marker >= 0, message);
        String reason = message.substring(marker + "reason: ".length()).trim();
        assertFalse(reason.isEmpty(), message);
        String lowered = reason.toLowerCase();
        assertTrue(lowered.contains("connect") || lowered.contains("connection"), message);
    }

    private static SandboxGatewayConfig gatewayConfig(String baseUrl, Map<String, Object> extraParams) {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        launcherConfig.setExtraParams(new LinkedHashMap<>(extraParams));
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(30)
                .build();
    }

    @Test
    void backgroundJobsCanBeSubmittedQueriedListedAndKilled() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        JiuwenBoxShellProvider provider =
                new JiuwenBoxShellProvider(new SandboxEndpoint(baseUrl, "background-id"), config);

        ExecuteCmdBackgroundResult submitted = provider
                .executeCmdBackground("sleep 5", null, null, 30, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), submitted.getCode());
        assertEquals("job-1", submitted.getData().getJobId());
        assertEquals(42, submitted.getData().getPid());
        assertTrue(submitted.getData().getIsStarted());

        SandboxBackgroundJob job = provider.getBackgroundJob("job-1").join();
        assertEquals("job-1", job.jobId());
        assertTrue(job.isRunning());

        List<SandboxBackgroundJob> jobs = provider.listBackgroundJobs(true).join();
        assertEquals(1, jobs.size());
        assertEquals("job-1", jobs.get(0).jobId());

        SandboxKillJobResult killResult = provider.killBackgroundJob("job-1", 15).join();
        assertTrue(killResult.isKilled());
    }

    @Test
    void policyAdminAndFacadeUseControlPlaneEndpoints() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        config.getParams().put(JiuwenBoxProviderSupport.PARAM_AUTH_HEADERS,
                Map.of("Authorization", "Bearer policy-token"));

        JiuwenBoxPolicyAdmin admin = new JiuwenBoxPolicyAdmin(config);
        assertTrue(admin.getDefaultPolicy().containsKey("ok"));
        Map<String, Object> updated = admin.updateSandboxPolicy(
                "existing-sandbox",
                SandboxPolicyUpdateRequest.sandbox(
                        Map.of("network", Map.of("egress", Map.of())), "append"));
        assertEquals("append", updated.get("policy_mode"));
        assertTrue(state.authorizationHeaders.contains("Bearer policy-token"));

        SandboxPolicyService service = new SandboxPolicyService(config);
        Map<String, Object> viaFacade = service.getSandboxPolicy("existing-sandbox").join();
        assertTrue(viaFacade.containsKey("ok"));
    }

    @Test
    void createOptionsForwardEnvRuntimeRedirectsAndExplicitSandboxId() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(
                "env", Map.of("FOO", "bar"),
                "stdout", "/tmp/stdout.log",
                "stderr", "/tmp/stderr.log",
                "command", List.of("bash", "-lc", "sleep 1"),
                "api_sandbox_runtime", "bwrap",
                "create_with_sandbox_id", true,
                "sandbox_id", "explicit-id"));
        JiuwenBoxShellProvider provider =
                new JiuwenBoxShellProvider(new SandboxEndpoint(baseUrl, null), config);

        ExecuteCmdResult result = provider.executeCmd("echo options", null, 30, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertEquals(1, state.createBodies.size());
        JsonNode body = state.createBodies.get(0);
        assertEquals("bar", body.path("env").path("FOO").asText());
        assertEquals("bwrap", body.path("sandbox_runtime").asText());
        assertEquals("explicit-id", body.path("sandbox_id").asText());
        assertEquals("/tmp/stdout.log", body.path("stdout").asText());
        assertEquals("/tmp/stderr.log", body.path("stderr").asText());
        assertEquals("bash", body.path("command").get(0).asText());
    }

    @Test
    void paramsAuthorizationAddsBearerHeader() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        config.getParams().put(JiuwenBoxProviderSupport.PARAM_AUTH_HEADERS,
                Map.of("Authorization", "Bearer secret-token"));
        JiuwenBoxShellProvider provider =
                new JiuwenBoxShellProvider(new SandboxEndpoint(baseUrl, "existing-sandbox"), config);

        ExecuteCmdResult result = provider.executeCmd("echo auth", null, 30, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertTrue(state.authorizationHeaders.contains("Bearer secret-token"));
    }

    @Test
    void stoppedServer_executeCmdReadAndCode_keepNonEmptyConnectionReason() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxShellProvider shellProvider = new JiuwenBoxShellProvider(endpoint, config);
        JiuwenBoxFsProvider fsProvider = new JiuwenBoxFsProvider(endpoint, config);
        JiuwenBoxCodeProvider codeProvider = new JiuwenBoxCodeProvider(endpoint, config);

        ExecuteCmdResult firstCmd = shellProvider.executeCmd("echo shared-sandbox", null, 30, null, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), firstCmd.getCode());
        WriteFileResult writeResult = fsProvider.writeFile(
                "/root/a.txt", "hello", "text", false, false, false, true, "644", "utf-8", null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), writeResult.getCode());
        ReadFileResult firstRead = fsProvider.readFile(
                "/root/a.txt", "text", null, null, null, "utf-8", 0, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), firstRead.getCode());
        ExecuteCodeResult firstCode = codeProvider.executeCode(
                "print('code-ok')", "python", 30, null, null, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), firstCode.getCode());

        server.stop(0);
        server = null;

        ExecuteCmdResult cmdResult = shellProvider.executeCmd("echo again", null, 30, null, null).join();
        ReadFileResult readResult = fsProvider.readFile(
                "/root/a.txt", "text", null, null, null, "utf-8", 0, null).join();
        ExecuteCodeResult codeResult = codeProvider.executeCode(
                "print('again')", "python", 30, null, null, null).join();

        assertEquals(StatusCode.SYS_OPERATION_SHELL_EXECUTION_ERROR.getCode(), cmdResult.getCode());
        assertEquals(StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR.getCode(), readResult.getCode());
        assertEquals(StatusCode.SYS_OPERATION_CODE_EXECUTION_ERROR.getCode(), codeResult.getCode());
        assertConnectionFailureReason(cmdResult.getMessage());
        assertConnectionFailureReason(readResult.getMessage());
        assertConnectionFailureReason(codeResult.getMessage());
    }

    @Test
    void exceptionReason_nullMessageConnectException_describesConnectionFailure() {
        ConnectException connectException = new ConnectException();
        connectException.initCause(new ClosedChannelException());

        String reason = JiuwenBoxProviderSupport.exceptionReason(connectException);

        assertNotNull(reason);
        assertFalse(reason.isBlank());
        assertTrue(reason.toLowerCase().contains("connect") || reason.toLowerCase().contains("connection"),
                reason);
    }

    @Test
    void exceptionReason_keepsExistingMessage() {
        assertEquals("HTTP 500 for GET /api/v1/sandboxes/x",
                JiuwenBoxProviderSupport.exceptionReason(new IOException("HTTP 500 for GET /api/v1/sandboxes/x")));
    }

    @Test
    void udsBaseUrlDetectionSupportsSocketPathsOnly() {
        assertEquals(Paths.get("/tmp/jiuwenbox.sock"),
                JiuwenBoxProviderSupport.resolveUdsPath("http+unix://%2Ftmp%2Fjiuwenbox.sock"));
        assertEquals(Paths.get("/tmp/jiuwenbox.sock"),
                JiuwenBoxProviderSupport.resolveUdsPath("/tmp/jiuwenbox.sock"));
        assertNull(JiuwenBoxProviderSupport.resolveUdsPath("http://127.0.0.1:8321"));
    }

    @Test
    void createBody_containsEnv() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(baseUrl, null, Map.of("env", Map.of("K", "V")));

        assertEquals("sandbox-1", providerState.getSandboxId());
        assertEquals("V", state.createBodies.get(0).path("env").path("K").asText());
    }

    @Test
    void sandboxRuntime_passedThrough() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        providerState(baseUrl, null, Map.of("sandbox_runtime", "lite")).getSandboxId();

        assertEquals("lite", state.createBodies.get(0).path("sandbox_runtime").asText());
    }

    @Test
    void runtimePassthrough_bwrap() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        providerState(baseUrl, null, Map.of("sandbox_runtime", "bwrap")).getSandboxId();

        assertEquals("bwrap", state.createBodies.get(0).path("sandbox_runtime").asText());
    }

    @Test
    void runtimePriority_apiSandboxRuntime() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        providerState(baseUrl, null, Map.of(
                "api_sandbox_runtime", "lite",
                "sandbox_runtime", "bwrap")).getSandboxId();

        assertEquals("lite", state.createBodies.get(0).path("sandbox_runtime").asText());
    }

    @Test
    void envReservedKey_rejectedByServer() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.createStatus = 422;
        state.createErrorBody = Map.of("detail", List.of(Map.of(
                "type", "value_error",
                "loc", List.of("body", "env"),
                "msg", "Value error, SANDBOX_IP is reserved by the sandbox runtime")));
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(
                baseUrl, null, Map.of("env", Map.of("SANDBOX_IP", "10.0.0.1")));

        JiuwenBoxProviderSupport.JiuwenBoxHttpException error = assertThrows(
                JiuwenBoxProviderSupport.JiuwenBoxHttpException.class, providerState::getSandboxId);

        assertEquals("10.0.0.1", state.createBodies.get(0).path("env").path("SANDBOX_IP").asText(),
                "保留键不应被客户端提前拦截，必须原样提交给服务端");
        assertEquals(422, error.getStatusCode());
        assertTrue(error.getMessage().contains(
                        "env: Value error, SANDBOX_IP is reserved by the sandbox runtime"),
                "服务端 422 的错误体应可读上抛: " + error.getMessage());
    }

    @Test
    void sandboxId_default_reuse() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(baseUrl, null, Map.of("sandbox_id", "reuse-id"));

        assertEquals("reuse-id", providerState.getSandboxId());
        assertEquals(0, state.createCalls.get(), "reuse must not create a new sandbox");
    }

    @Test
    void createWithSandboxId_sendsId() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(baseUrl, null, Map.of(
                "create_with_sandbox_id", true,
                "sandbox_id", "explicit-id"));

        assertEquals("sandbox-1", providerState.getSandboxId());
        assertEquals("explicit-id", state.createBodies.get(0).path("sandbox_id").asText());
    }

    @Test
    void endpointSandboxId_reusedWithoutCreate() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(baseUrl, "endpoint-id", Map.of());

        assertEquals("endpoint-id", providerState.getSandboxId());
        assertEquals(0, state.createCalls.get(), "endpoint 指定的物理沙箱必须复用，不再创建");
    }

    @Test
    void endpointSandboxId_winsOverCreateSwitch() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(baseUrl, "endpoint-id", Map.of(
                "create_with_sandbox_id", true,
                "sandbox_id", "explicit-id"));

        assertEquals("endpoint-id", providerState.getSandboxId(),
                "网关已显式指定物理沙箱时，开关不触发创建，避免遗留孤儿沙箱");
        assertEquals(0, state.createCalls.get());
    }

    @Test
    void stdoutRelativePath_rejected() {
        ProviderState providerState = providerState(
                "http://127.0.0.1:1", null, Map.of("stdout", "logs/a.log"));

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                providerState::sandboxCreateOptionsFromLauncherExtraParams);
        assertTrue(error.getMessage().contains("stdout"));
    }

    @Test
    void sandboxIdConflict_readable() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.createStatus = 409;
        state.createError = "sandbox id already exists";
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ProviderState providerState = providerState(baseUrl, null, Map.of(
                "create_with_sandbox_id", true,
                "sandbox_id", "taken"));

        JiuwenBoxProviderSupport.JiuwenBoxHttpException error = assertThrows(
                JiuwenBoxProviderSupport.JiuwenBoxHttpException.class, providerState::getSandboxId);
        assertEquals(409, error.getStatusCode());
        assertTrue(error.getMessage().contains("sandbox id already exists"));
        assertEquals(1, state.createBodies.size(), "conflict must not be retried with a new id");
    }

    // --- R6.2: legacy implementation convergence -------------------------------

    @Test
    void legacyClasses_deprecated() throws Exception {
        String prefix = "com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.";
        List<String> classes = List.of(
                "JiuwenBoxClient",
                "JiuwenBoxCodeProvider",
                "JiuwenBoxFSProvider",
                "JiuwenBoxProviderMixin",
                "JiuwenBoxShellProvider",
                "LifecycleHook",
                "PreserveFilesUpload",
                "SandboxLifecycleHelper",
                "SandboxNotFoundException",
                "SandboxOperationException",
                "SandboxRecreateExhaustedException");

        for (String name : classes) {
            assertTrue(Class.forName(prefix + name).isAnnotationPresent(Deprecated.class),
                    name + " must be @Deprecated");
        }
    }

    @Test
    void registryOnlyMainImpl() {
        new SandboxGateway();

        assertSame(JiuwenBoxFsProvider.class, SandboxRegistry.getProviderCls("jiuwenbox", "fs"));
        assertSame(JiuwenBoxShellProvider.class, SandboxRegistry.getProviderCls("jiuwenbox", "shell"));
        assertSame(JiuwenBoxCodeProvider.class, SandboxRegistry.getProviderCls("jiuwenbox", "code"));
        for (String opType : List.of("fs", "shell", "code")) {
            Class<?> registered = SandboxRegistry.getProviderCls("jiuwenbox", opType);
            assertNotNull(registered, opType);
            assertFalse(registered.getPackageName().endsWith(".jiuwenbox"),
                    opType + " must not route to the legacy package");
        }
    }

    @Test
    void basicOps_regression() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of());
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxShellProvider shellProvider = new JiuwenBoxShellProvider(endpoint, config);
        JiuwenBoxFsProvider fsProvider = new JiuwenBoxFsProvider(endpoint, config);

        ExecuteCmdResult execResult = shellProvider.executeCmd(
                "echo shared-sandbox", null, 30, null, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), execResult.getCode());
        assertTrue(execResult.getData().getStdout().contains("shared-sandbox"));

        WriteFileResult writeResult = fsProvider.writeFile(
                "/root/a.txt", "hello", "text", false, false, false, true, "644", "utf-8", null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), writeResult.getCode());

        ReadFileResult readResult = fsProvider.readFile(
                "/root/a.txt", "text", null, null, null, "utf-8", 0, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), readResult.getCode());
        assertEquals("hello", readResult.getData().getContent());

        ListFilesResult listResult = fsProvider.listFiles(
                "/root", false, null, null, false, null, null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), listResult.getCode());
        assertTrue(listResult.getData().getListItems().stream()
                .anyMatch(item -> "a.txt".equals(item.getName())));

        SearchFilesResult searchResult = fsProvider.searchFiles("/root", "*.txt", null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), searchResult.getCode());
        assertTrue(searchResult.getData().getMatchingFiles().stream()
                .anyMatch(item -> "a.txt".equals(item.getName())));
    }

    private static ProviderState providerState(
            String baseUrl, String sandboxId, Map<String, Object> extraParams) {
        return new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, sandboxId), gatewayConfig(baseUrl, extraParams));
    }

    // --- R6.1: is_directory field parsing ---------------------------------------

    @Test
    void directoryItem_isDirectoryTrue() {
        FileSystemItem item = JiuwenBoxProviderSupport.itemFromPayload(Map.of(
                "name", "dir", "path", "/root/dir", "is_directory", true, "size", 0));

        assertTrue(item.isDirectory());
    }

    @Test
    void fileItem_isDirectoryFalse() {
        FileSystemItem item = JiuwenBoxProviderSupport.itemFromPayload(Map.of(
                "name", "a.txt", "path", "/root/a.txt", "is_directory", false, "size", 3));

        assertFalse(item.isDirectory());
    }

    @Test
    void legacyProvider_usesIsDirectory() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.sandboxFiles.put("legacy-id", Map.of(
                "/root/a.txt", "hello".getBytes(StandardCharsets.UTF_8),
                "/root/sub/b.txt", "world".getBytes(StandardCharsets.UTF_8)));
        server = startServer(state);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.JiuwenBoxFSProvider legacy =
                new com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.JiuwenBoxFSProvider(
                        new SandboxEndpoint(baseUrl, "legacy-id"), gatewayConfig(baseUrl, Map.of()));

        ListDirsResult dirs = legacy.listDirectories("/root", false, null, null, false, null);
        assertEquals(0, dirs.getCode());
        assertTrue(dirs.getData().getListItems().stream()
                        .filter(item -> "sub".equals(item.getName()))
                        .allMatch(FileSystemItem::isDirectory),
                "directory must be parsed from is_directory");

        ListFilesResult files = legacy.listFiles("/root", false, null, null, false, null, null);
        assertEquals(0, files.getCode());
        assertTrue(files.getData().getListItems().stream()
                        .filter(item -> "a.txt".equals(item.getName()))
                        .noneMatch(FileSystemItem::isDirectory),
                "file must not be treated as directory");
    }

    private static final class MockJiuwenBoxState {

        private final Map<String, Map<String, byte[]>> sandboxFiles = new ConcurrentHashMap<>();
        private final List<JsonNode> createBodies = new ArrayList<>();
        private final List<String> authorizationHeaders = new ArrayList<>();
        private final AtomicInteger createCalls = new AtomicInteger();
        private final AtomicInteger execCalls = new AtomicInteger();
        private final AtomicInteger upgradeHeaderRequests = new AtomicInteger();
        private final List<String> deletedSandboxIds = new ArrayList<>();

        private volatile String permissionCommand;
        private volatile boolean forceNonZeroExit;
        private volatile String staleSandboxId;
        private volatile int createStatus = 201;
        private volatile String createError = "";
        private volatile Object createErrorBody;

        void handle(HttpExchange exchange) throws IOException {
            try {
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (authorization != null) {
                    authorizationHeaders.add(authorization);
                }
                if (exchange.getRequestHeaders().containsKey("Upgrade")) {
                    upgradeHeaderRequests.incrementAndGet();
                }
                String path = exchange.getRequestURI().getPath();
                if ("/api/v1/sandboxes".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                    handleCreateSandbox(exchange);
                    return;
                }
                if (path.endsWith("/exec_background") && "POST".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, Map.of(
                            "job_id", "job-1",
                            "sandbox_id", sandboxId(exchange.getRequestURI()),
                            "pid", 42,
                            "started", true,
                            "stdout_redirected", false,
                            "stderr_redirected", false));
                    return;
                }
                if (path.endsWith("/background") && "GET".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, Map.of("items", List.of(Map.of(
                            "job_id", "job-1", "running", true, "pid", 42))));
                    return;
                }
                if (path.matches("/api/v1/sandboxes/[^/]+/background/[^/]+/kill")
                        && "POST".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, Map.of("job_id", "job-1", "killed", true));
                    return;
                }
                if (path.matches("/api/v1/sandboxes/[^/]+/background/[^/]+")
                        && "GET".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, Map.of(
                            "job_id", "job-1", "running", true, "pid", 42, "stdout", "partial\n"));
                    return;
                }
                if ("/api/v1/policies".equals(path)) {
                    handlePolicy(exchange);
                    return;
                }
                if (path.matches("/api/v1/policies/[^/]+")) {
                    handlePolicy(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && path.endsWith("/exec")) {
                    handleExec(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && path.endsWith("/upload")) {
                    handleUpload(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && path.endsWith("/download")) {
                    handleDownload(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && path.endsWith("/files")) {
                    handleListFiles(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && path.endsWith("/search")) {
                    handleSearch(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && "GET".equals(exchange.getRequestMethod())) {
                    handleDescribeSandbox(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && "DELETE".equals(exchange.getRequestMethod())) {
                    handleDeleteSandbox(exchange);
                    return;
                }
                if ("/api/v1/timeout".equals(path) && "PUT".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, Map.of("ok", true));
                    return;
                }
                writeJson(exchange, 404, Map.of("error", "not found"));
            } finally {
                exchange.close();
            }
        }

        private void handleCreateSandbox(HttpExchange exchange) throws IOException {
            createBodies.add(readJson(exchange));
            int status = createStatus;
            if (status != 201) {
                writeJson(exchange, status,
                        createErrorBody != null ? createErrorBody : Map.of("error", createError));
                return;
            }
            String sandboxId = "sandbox-" + createCalls.incrementAndGet();
            sandboxFiles.putIfAbsent(sandboxId, new ConcurrentHashMap<>());
            writeJson(exchange, 201, Map.of("id", sandboxId, "phase", "ready", "runtime", "process"));
        }

        private void handlePolicy(HttpExchange exchange) throws IOException {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            if ("PUT".equals(exchange.getRequestMethod())) {
                Map<String, Object> body = JSON.convertValue(readJson(exchange), Map.class);
                response.put("policy", body.get("policy"));
                response.put("policy_mode", body.get("policy_mode"));
            }
            writeJson(exchange, 200, response);
        }

        private void handleDescribeSandbox(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            if (sandboxId.equals(staleSandboxId)) {
                writeJson(exchange, 404, Map.of("error", "Sandbox '" + sandboxId + "' not found"));
                return;
            }
            writeJson(exchange, 200, Map.of("id", sandboxId, "phase", "ready", "runtime", "process"));
        }

        private void handleExec(HttpExchange exchange) throws IOException {
            execCalls.incrementAndGet();
            String sandboxId = sandboxId(exchange.getRequestURI());
            if (sandboxId.equals(staleSandboxId)) {
                writeJson(exchange, 404, Map.of("error", "Sandbox '" + sandboxId + "' not found"));
                return;
            }
            JsonNode body = readJson(exchange);
            List<String> command = new ArrayList<>();
            for (JsonNode node : body.path("command")) {
                command.add(node.asText());
            }
            if (command.size() == 3 && command.get(2).startsWith("chmod ")) {
                permissionCommand = command.get(2);
                if (sandboxFiles.getOrDefault(sandboxId, Map.of()).isEmpty()) {
                    writeJson(exchange, 200, Map.of("exit_code", 1));
                    return;
                }
            }
            if (forceNonZeroExit) {
                writeJson(exchange, 200, Map.of("stdout", "", "stderr", "sandbox failed", "exit_code", 5));
                return;
            }
            String joined = String.join(" ", command);
            String stdout;
            if (joined.contains("code-ok")) {
                stdout = "code-ok\n";
            } else if (joined.contains("code-shared")) {
                stdout = "code-shared\n";
            } else if (joined.contains("shared-sandbox")) {
                stdout = "shared-sandbox\n";
            } else {
                stdout = "ok\n";
            }
            writeJson(exchange, 200, Map.of("stdout", stdout, "stderr", "", "exit_code", 0));
        }

        private void handleUpload(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            String sandboxPath = firstQuery(exchange.getRequestURI(), "sandbox_path");
            sandboxFiles.computeIfAbsent(sandboxId, ignored -> new ConcurrentHashMap<>())
                    .put(sandboxPath, extractMultipartFileBytes(exchange));
            writeJson(exchange, 200, Map.of("ok", true));
        }

        private void handleDownload(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            String sandboxPath = firstQuery(exchange.getRequestURI(), "sandbox_path");
            byte[] content = sandboxFiles.getOrDefault(sandboxId, Map.of()).get(sandboxPath);
            if (content == null) {
                writeJson(exchange, 404, Map.of("error", "File not found: " + sandboxPath));
                return;
            }
            exchange.getResponseHeaders().add("content-type", "application/octet-stream");
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
        }

        private void handleListFiles(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            String sandboxPath = firstQuery(exchange.getRequestURI(), "sandbox_path");
            boolean includeFiles = Boolean.parseBoolean(firstQuery(exchange.getRequestURI(), "include_files"));
            boolean includeDirs = Boolean.parseBoolean(firstQuery(exchange.getRequestURI(), "include_dirs"));
            boolean recursive = Boolean.parseBoolean(firstQuery(exchange.getRequestURI(), "recursive"));
            List<Map<String, Object>> items = buildItems(
                    sandboxFiles.getOrDefault(sandboxId, Map.of()),
                    sandboxPath,
                    recursive,
                    includeFiles,
                    includeDirs);
            writeJson(exchange, 200, Map.of("items", items));
        }

        private void handleSearch(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            String sandboxPath = firstQuery(exchange.getRequestURI(), "sandbox_path");
            String pattern = firstQuery(exchange.getRequestURI(), "pattern");
            List<String> excludes = query(exchange.getRequestURI()).getOrDefault("exclude_patterns", List.of());
            List<Map<String, Object>> items = buildItems(
                            sandboxFiles.getOrDefault(sandboxId, Map.of()),
                            sandboxPath,
                            true,
                            true,
                            false).stream()
                    .filter(item -> matchesGlob((String) item.get("name"), pattern))
                    .filter(item -> excludes.stream().noneMatch(exclude -> matchesGlob((String) item.get("name"), exclude)))
                    .sorted(Comparator.comparing(item -> String.valueOf(item.get("name"))))
                    .toList();
            writeJson(exchange, 200, Map.of("items", items));
        }

        private void handleDeleteSandbox(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            deletedSandboxIds.add(sandboxId);
            sandboxFiles.remove(sandboxId);
            exchange.sendResponseHeaders(204, -1);
        }

        private List<Map<String, Object>> buildItems(
                Map<String, byte[]> files,
                String rootPath,
                boolean recursive,
                boolean includeFiles,
                boolean includeDirs) {
            String normalizedRoot = rootPath.endsWith("/") ? rootPath : rootPath + "/";
            List<Map<String, Object>> items = new ArrayList<>();
            List<String> seenDirs = new ArrayList<>();
            for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                String filePath = entry.getKey();
                if (!filePath.startsWith(normalizedRoot) && !filePath.equals(rootPath)) {
                    continue;
                }
                String relative = filePath.equals(rootPath) ? Path.of(filePath).getFileName().toString()
                        : filePath.substring(normalizedRoot.length());
                if (!recursive && relative.contains("/")) {
                    String firstDir = relative.substring(0, relative.indexOf('/'));
                    String dirPath = normalizedRoot + firstDir;
                    if (includeDirs && !seenDirs.contains(dirPath)) {
                        seenDirs.add(dirPath);
                        items.add(item(firstDir, dirPath, true, 0));
                    }
                    continue;
                }
                if (includeFiles) {
                    items.add(item(Path.of(filePath).getFileName().toString(), filePath, false, entry.getValue().length));
                }
                if (includeDirs) {
                    String[] segments = relative.split("/");
                    String current = rootPath;
                    for (int index = 0; index < segments.length - 1; index++) {
                        current = current.endsWith("/") ? current + segments[index] : current + "/" + segments[index];
                        if (!seenDirs.contains(current)) {
                            seenDirs.add(current);
                            items.add(item(segments[index], current, true, 0));
                        }
                    }
                }
            }
            items.sort(Comparator.comparing(item -> String.valueOf(item.get("path"))));
            return items;
        }

        private Map<String, Object> item(String name, String path, boolean isDirectory, int size) {
            return Map.of(
                    "name", name,
                    "path", path,
                    "is_directory", isDirectory,
                    "size", size,
                    "modified_time", "2026-06-09T00:00:00Z");
        }

        private byte[] extractMultipartFileBytes(HttpExchange exchange) throws IOException {
            String contentType = exchange.getRequestHeaders().getFirst("content-type");
            byte[] body = readAllBytes(exchange.getRequestBody());
            if (contentType == null || !contentType.contains("boundary=")) {
                return body;
            }
            String boundary = "--" + contentType.substring(contentType.indexOf("boundary=") + "boundary=".length());
            byte[] boundaryBytes = boundary.getBytes(StandardCharsets.UTF_8);
            int headerEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.UTF_8), 0);
            if (headerEnd < 0) {
                return body;
            }
            int contentStart = headerEnd + 4;
            int contentEnd = indexOf(body, boundaryBytes, contentStart) - 2;
            if (contentEnd < contentStart) {
                return new byte[0];
            }
            byte[] result = new byte[contentEnd - contentStart];
            System.arraycopy(body, contentStart, result, 0, result.length);
            return result;
        }

        private JsonNode readJson(HttpExchange exchange) throws IOException {
            try (InputStream inputStream = exchange.getRequestBody()) {
                return JSON.readTree(inputStream);
            }
        }

        private byte[] readAllBytes(InputStream inputStream) throws IOException {
            try (InputStream in = inputStream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                in.transferTo(out);
                return out.toByteArray();
            }
        }

        private void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        private String sandboxId(URI uri) {
            String[] segments = uri.getPath().split("/");
            return segments[4];
        }

        private String firstQuery(URI uri, String key) {
            return query(uri).getOrDefault(key, List.of("")).stream().findFirst().orElse("");
        }

        private Map<String, List<String>> query(URI uri) {
            Map<String, List<String>> values = new LinkedHashMap<>();
            String rawQuery = uri.getRawQuery();
            if (rawQuery == null || rawQuery.isBlank()) {
                return values;
            }
            for (String part : rawQuery.split("&")) {
                String[] kv = part.split("=", 2);
                String key = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
                String value = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
                values.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
            }
            return values;
        }

        private boolean matchesGlob(String text, String pattern) {
            StringBuilder regex = new StringBuilder("^");
            for (int index = 0; index < pattern.length(); index++) {
                char ch = pattern.charAt(index);
                switch (ch) {
                    case '*' -> regex.append(".*");
                    case '?' -> regex.append('.');
                    case '.', '(', ')', '[', ']', '{', '}', '^', '$', '+', '|', '\\' -> regex.append('\\').append(ch);
                    default -> regex.append(ch);
                }
            }
            regex.append('$');
            return text.matches(regex.toString());
        }

        private int indexOf(byte[] source, byte[] target, int fromIndex) {
            outer:
            for (int index = fromIndex; index <= source.length - target.length; index++) {
                for (int offset = 0; offset < target.length; offset++) {
                    if (source[index + offset] != target[offset]) {
                        continue outer;
                    }
                }
                return index;
            }
            return -1;
        }
    }
}

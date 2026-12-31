/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.SearchFilesResult;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Mirrors Python's {@code openjiuwen.extensions.sys_operation.sandbox.providers.aio} in
 * {@code openjiuwen/extensions/sys_operation/sandbox/providers/aio.py}.
 */
class AioProvidersTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;

    @Test
    void asyncPublisherRetainsFastOutputAndRunsOnlyOnce() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch emitted = new CountDownLatch(1);
        Flow.Publisher<Integer> stream = AioProviderSupport.asyncPublisher(publisher -> {
            runs.incrementAndGet();
            publisher.submit(1);
            publisher.submit(2);
            emitted.countDown();
        });

        // Give an eager producer a chance to finish before the first subscription.
        assertFalse(emitted.await(200, TimeUnit.MILLISECONDS));
        assertEquals(List.of(1, 2), collectOutput(stream).get(5, TimeUnit.SECONDS));
        assertTrue(collectOutput(stream).get(5, TimeUnit.SECONDS).isEmpty());
        assertEquals(1, runs.get());
    }

    private static CompletableFuture<List<Integer>> collectOutput(Flow.Publisher<Integer> stream) {
        CompletableFuture<List<Integer>> output = new CompletableFuture<>();
        stream.subscribe(new Flow.Subscriber<>() {
            private final List<Integer> items = new ArrayList<>();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Integer item) {
                items.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                output.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                output.complete(items);
            }
        });
        return output;
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void concurrentCallersShareOneClientAfterInitializationFailure() {
        var attempts = new AtomicInteger();
        var client = mock(HttpClient.class);
        var transport = new AioProviderSupport.DefaultTransport(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("initialization failed");
            }
            return client;
        });

        assertThrows(IllegalStateException.class, transport::client);
        IntStream.range(0, 32).parallel().forEach(i -> assertSame(client, transport.client()));
        assertEquals(2, attempts.get());
    }

    @Test
    void onlyClosedSelectorInvalidatesClientWithoutReplayingTheRequest() throws Exception {
        var original = mock(HttpClient.class);
        var replacement = mock(HttpClient.class);
        var creations = new AtomicInteger();
        var transport = new AioProviderSupport.DefaultTransport(
                () -> creations.incrementAndGet() == 1 ? original : replacement);
        var request = HttpRequest.newBuilder(URI.create("http://sandbox.mock")).build();
        var handler = HttpResponse.BodyHandlers.ofString();
        var timeout = new IOException("connection timed out");
        var closed = new IOException("send failed", new IOException("selector manager closed"));
        when(original.send(request, handler)).thenThrow(timeout, closed);

        assertSame(timeout, assertThrows(IOException.class, () -> transport.send(request, handler)));
        assertSame(original, transport.client());
        assertSame(closed, assertThrows(IOException.class, () -> transport.send(request, handler)));
        assertEquals(1, creations.get());
        transport.send(request, handler);
        verify(replacement).send(request, handler);
        assertEquals(2, creations.get());
    }

    @Test
    void sharedTransportKeepsAuthenticationPerRequest() throws Exception {
        server = startServer(exchange -> {
            String auth = String.join(",", exchange.getRequestHeaders().getOrDefault("Authorization", List.of()));
            writeJson(exchange, 200, Map.of("auth", auth));
        });
        var firstConfig = gatewayConfig();
        firstConfig.getAuthHeaders().put("Authorization", "Bearer first");
        var secondConfig = gatewayConfig();
        secondConfig.getAuthHeaders().put("Authorization", "Bearer second");
        var first = new AioProviderSupport.AioHttpClient(endpoint(), firstConfig, 5);
        var second = new AioProviderSupport.AioHttpClient(endpoint(), secondConfig, 10);

        assertEquals("Bearer first", first.postJson("v1/shell/exec", Map.of()).path("auth").asText());
        assertEquals("Bearer second", second.postJson("v1/shell/exec", Map.of()).path("auth").asText());
    }

    @Test
    void sandboxGatewayRegistersBuiltinAioProviders() {
        new SandboxGateway();

        assertSame(AioFsProvider.class, SandboxRegistry.getProviderCls("aio", "fs"));
        assertSame(AioShellProvider.class, SandboxRegistry.getProviderCls("aio", "shell"));
        assertSame(AioCodeProvider.class, SandboxRegistry.getProviderCls("aio", "code"));
    }

    @Test
    void fileWriteRequiresSuccessfulTargetPermissions() throws Exception {
        AtomicReference<String> command = new AtomicReference<>();
        AtomicBoolean written = new AtomicBoolean();
        server = startServer(exchange -> {
            if ("/v1/file/write".equals(exchange.getRequestURI().getPath())) {
                written.set(true);
                writeJson(exchange, 200, Map.of("bytes_written", 1));
            } else if ("/v1/shell/exec".equals(exchange.getRequestURI().getPath()) && written.getAndSet(false)) {
                command.set(readJson(exchange).path("command").asText());
                writeJson(exchange, 200, Map.of("exit_code", command.get().startsWith("chmod 755 ") ? 0 : 1));
            } else {
                writeJson(exchange, 404, Map.of());
            }
        });
        var fs = new AioFsProvider(endpoint(), gatewayConfig());
        var script = fs.writeFile("/a b", new byte[] {1}, "bytes", false, false, false, true, "755", null, null);
        assertEquals(0, script.join().getCode());
        assertTrue(command.get().contains("stat -c %a -- '/a b'"));
        var data = fs.writeFile("/data", "x", "text", false, false, false, true, "644", null, null);
        assertNotEquals(0, data.join().getCode());
        assertTrue(command.get().startsWith("chmod 644 "));
    }

    @Test
    void shellProviderWrapsCommandAndSplitsStreams() throws Exception {
        AtomicReference<JsonNode> shellRequest = new AtomicReference<>();
        server = startServer(exchange -> {
            if ("/v1/shell/exec".equals(exchange.getRequestURI().getPath())) {
                shellRequest.set(readJson(exchange));
                writeJson(exchange, 200, Map.of(
                        "exit_code", 0,
                        "output", "stdout line\n__OJW_STDERR__:stderr line\n"));
                return;
            }
            writeJson(exchange, 404, Map.of("error", "not found"));
        });

        AioShellProvider provider = new AioShellProvider(endpoint(), gatewayConfig());
        ExecuteCmdResult result = provider.executeCmd(
                "echo hello",
                "/workspace/demo",
                9,
                Map.of("FOO", "bar baz"),
                null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertEquals("stdout line\n", result.getData().getStdout());
        assertEquals("stderr line\n", result.getData().getStderr());
        assertEquals(0, result.getData().getExitCode());

        String wrapped = shellRequest.get().path("command").asText();
        assertTrue(wrapped.contains("timeout 9s /bin/bash -lc"));
        assertTrue(wrapped.contains("/workspace/demo"));
        assertTrue(wrapped.contains("FOO"));
        assertTrue(wrapped.contains("bar baz"));
        assertTrue(wrapped.contains("echo hello"));
    }

    @Test
    void codeProviderIgnoresCwdAndFsSearchFallsBackFromGlob() throws Exception {
        AtomicReference<JsonNode> shellRequest = new AtomicReference<>();
        server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/v1/shell/exec".equals(path)) {
                shellRequest.set(readJson(exchange));
                writeJson(exchange, 200, Map.of("exit_code", 0, "output", "ok\n"));
                return;
            }
            if ("/v1/file/glob".equals(path)) {
                writeJson(exchange, 404, Map.of("error", "glob unsupported"));
                return;
            }
            if ("/v1/file/list".equals(path)) {
                writeJson(exchange, 200, Map.of(
                        "files", List.of(
                                Map.of(
                                        "name", "main.py",
                                        "path", "/tmp/main.py",
                                        "is_directory", false,
                                        "size", 3,
                                        "modified_time", "2026-06-09T00:00:00Z"),
                                Map.of(
                                        "name", "ignore.py",
                                        "path", "/tmp/ignore.py",
                                        "is_directory", false,
                                        "size", 5,
                                        "modified_time", "2026-06-09T00:00:01Z"),
                                Map.of(
                                        "name", "notes.txt",
                                        "path", "/tmp/notes.txt",
                                        "is_directory", false,
                                        "size", 5,
                                        "modified_time", "2026-06-09T00:00:02Z"))));
                return;
            }
            writeJson(exchange, 404, Map.of("error", "not found"));
        });

        AioCodeProvider codeProvider = new AioCodeProvider(endpoint(), gatewayConfig());
        ExecuteCodeResult codeResult = codeProvider.executeCode(
                "print('hello')",
                "python",
                7,
                Map.of(),
                "/should/be/ignored",
                null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), codeResult.getCode());
        assertNotNull(codeResult.getData());
        String wrapped = shellRequest.get().path("command").asText();
        assertTrue(wrapped.contains("python -c"));
        assertFalse(wrapped.contains("/should/be/ignored"));

        AioFsProvider fsProvider = new AioFsProvider(endpoint(), gatewayConfig());
        SearchFilesResult searchResult = fsProvider.searchFiles("/tmp", "*.py", List.of("ignore*")).join();

        assertEquals(StatusCode.SUCCESS.getCode(), searchResult.getCode());
        assertEquals(1, searchResult.getData().getTotalMatches());
        assertEquals("main.py", searchResult.getData().getMatchingFiles().get(0).getName());
    }

    @Test
    void shellProviderDoesNotAttemptHttp2UpgradeOverPlainHttp() throws Exception {
        AtomicBoolean upgradeHeaderSeen = new AtomicBoolean(false);
        server = startServer(exchange -> {
            if (exchange.getRequestHeaders().containsKey("Upgrade")) {
                upgradeHeaderSeen.set(true);
            }
            if ("/v1/shell/exec".equals(exchange.getRequestURI().getPath())) {
                writeJson(exchange, 200, Map.of("exit_code", 0, "output", "plain-http\n"));
                return;
            }
            writeJson(exchange, 404, Map.of("error", "not found"));
        });

        AioShellProvider provider = new AioShellProvider(endpoint(), gatewayConfig());
        ExecuteCmdResult result = provider.executeCmd(
                "echo plain-http",
                "/workspace/demo",
                9,
                null,
                null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertFalse(upgradeHeaderSeen.get(), "plain-HTTP sandbox must not receive an h2c upgrade attempt");
    }

    private SandboxEndpoint endpoint() {
        return new SandboxEndpoint("http://127.0.0.1:" + server.getAddress().getPort(), "unused");
    }

    private SandboxGatewayConfig gatewayConfig() {
        return SandboxGatewayConfig.builder()
                .launcherConfig(new PreDeployLauncherConfig("http://127.0.0.1:" + server.getAddress().getPort()))
                .timeoutSeconds(30)
                .build();
    }

    private HttpServer startServer(HttpHandler handler) throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> handler.handle(exchange));
        httpServer.start();
        return httpServer;
    }

    private JsonNode readJson(HttpExchange exchange) throws IOException {
        try (InputStream inputStream = exchange.getRequestBody()) {
            return JSON.readTree(inputStream);
        }
    }

    private void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("content-type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @FunctionalInterface
    private interface HttpHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}

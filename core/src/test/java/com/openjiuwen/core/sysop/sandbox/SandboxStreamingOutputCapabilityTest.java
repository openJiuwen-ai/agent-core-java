/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.sysop.Cwd;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.SysOperationToolAdapter;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.local.LocalShellOperation;
import com.openjiuwen.core.sysop.result.ExecuteCmdChunkData;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.extensions.sys_operation.sandbox.JiuwenBoxSandboxProfile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Verifies sandbox streaming command output by observing chunks directly.
 *
 * <p>The local shell case is the incremental-streaming control. The jiuwenbox
 * cases exercise the real Java sandbox gateway and provider against a mock
 * HTTP server, because this environment has no live jiuwenbox process.</p>
 */
class SandboxStreamingOutputCapabilityTest {

    private static final String BASE_URL = "http://jiuwenbox.mock:8321";
    private static final int LINE_COUNT = 200;
    private static final long EXEC_DELAY_MILLIS = 1_500L;
    private static final long INCREMENTAL_GAP_MILLIS = 800L;

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() throws Exception {
        Cwd.clear();
        resetGateway();
    }

    @Test
    @DisplayName("local shell stream emits the first chunk before the command finishes")
    void localShellEmitsFirstChunkBeforeCommandFinishes() throws Exception {
        Cwd.initCwd(tempDir.toString(), tempDir.toString(), tempDir.toString(), null);
        LocalShellOperation operation = new LocalShellOperation(LocalWorkConfig.builder()
                .workDir(tempDir.toString())
                .build());

        TimedChunks timed = collectTimed(operation.executeCmdStream(
                delayedTwoLineCommand(),
                tempDir.toString(),
                10,
                null,
                null,
                null));

        assertThat(joinedStdout(timed.chunks())).contains("first").contains("second");
        assertThat(timed.firstStdoutChunkAtMillis())
                .as("local stream should surface the first line while the command is still running")
                .isLessThan(timed.completedAtMillis() - INCREMENTAL_GAP_MILLIS);
    }

    @Test
    @DisplayName("local shell stream concatenates to 200 complete lines")
    void localShellStreamContainsAllTwoHundredLines() throws Exception {
        Cwd.initCwd(tempDir.toString(), tempDir.toString(), tempDir.toString(), null);
        LocalShellOperation operation = new LocalShellOperation(LocalWorkConfig.builder()
                .workDir(tempDir.toString())
                .build());

        TimedChunks timed = collectTimed(operation.executeCmdStream(
                twoHundredLineCommand(),
                tempDir.toString(),
                10,
                null,
                null,
                null));

        assertCompleteTwoHundredLines(timed.chunks());
    }

    @Test
    @DisplayName("jiuwenbox sandbox stream concatenates to 200 complete lines")
    void jiuwenBoxSandboxStreamContainsAllTwoHundredLines() throws Exception {
        SandboxShellOperation operation = sandboxOperation(mockJiuwenBoxClient(twoHundredLineStdout(), 0L));

        TimedChunks timed = collectTimed(operation.executeCmdStream(
                "seq 1 200",
                ".",
                30,
                null,
                null,
                null));

        assertCompleteTwoHundredLines(timed.chunks());
        assertThat(timed.chunks().size())
                .as("sandbox stream should expose more than one chunk for 200 lines")
                .isGreaterThan(1);
    }

    @Test
    @DisplayName("jiuwenbox sandbox stream emits chunks after exec returns")
    void jiuwenBoxSandboxStreamEmitsChunksAfterExecReturns() throws Exception {
        AtomicLong execReturnedAtMillis = new AtomicLong();
        SandboxShellOperation operation = sandboxOperation(
                mockJiuwenBoxClient("first\nsecond\n", EXEC_DELAY_MILLIS, execReturnedAtMillis));

        long startedAt = System.nanoTime();
        TimedChunks timed = collectTimed(operation.executeCmdStream(
                "printf 'first\\n'; sleep 1; printf 'second\\n'",
                ".",
                30,
                null,
                null,
                null));
        long firstChunkDelay = timed.firstStdoutChunkAtMillis();
        long completedDelay = timed.completedAtMillis();
        long execReturnedDelay = TimeUnit.NANOSECONDS.toMillis(execReturnedAtMillis.get() - startedAt);

        assertThat(joinedStdout(timed.chunks())).contains("first").contains("second");
        assertThat(firstChunkDelay)
                .as("sandbox stream first chunk arrived after %d ms, exec returned after %d ms, stream completed after %d ms",
                        firstChunkDelay, execReturnedDelay, completedDelay)
                .isGreaterThanOrEqualTo(EXEC_DELAY_MILLIS - 200L);
    }

    @Test
    @DisplayName("sandbox execute_cmd_stream tool invoke returns the complete command output")
    void sandboxStreamToolInvokeReturnsCompleteOutput() throws Exception {
        SandboxGatewayConfig gatewayConfig = jiuwenBoxConfig(mockJiuwenBoxClient(twoHundredLineStdout(), 0L));
        SysOperationCard card = SysOperationCard.builder()
                .id("sandbox-stream-tool")
                .mode(OperationMode.SANDBOX)
                .gatewayConfig(gatewayConfig)
                .build();
        SysOperation sysOp = new SysOperation(card);
        SysOperationToolAdapter.ToolBinding streamTool = SysOperationToolAdapter.extractTools(card, sysOp).stream()
                .filter(binding -> "execute_cmd_stream".equals(binding.localFunction().getCard().getName()))
                .findFirst()
                .orElseThrow();

        Object result = streamTool.localFunction().invoke(Map.of("command", "seq 1 200"));

        assertThat(result).isInstanceOf(com.openjiuwen.core.sysop.result.ExecuteCmdResult.class);
        com.openjiuwen.core.sysop.result.ExecuteCmdResult cmdResult =
                (com.openjiuwen.core.sysop.result.ExecuteCmdResult) result;
        assertThat(cmdResult.getData().getStdout().lines().filter(line -> !line.isBlank()).toList())
                .containsExactlyElementsOf(
                        java.util.stream.IntStream.rangeClosed(1, LINE_COUNT).mapToObj(String::valueOf).toList());
    }

    @Test
    @DisplayName("bound sandbox execute_cmd_stream tool invoke returns the complete command output")
    void boundSandboxStreamToolInvokeReturnsCompleteOutput() throws Exception {
        SandboxGatewayConfig gatewayConfig = jiuwenBoxConfig(mockJiuwenBoxClient(twoHundredLineStdout(), 0L));
        SysOperationCard card = SysOperationCard.builder()
                .id("sandbox-stream-bind")
                .mode(OperationMode.SANDBOX)
                .gatewayConfig(gatewayConfig)
                .build();
        SysOperation sysOp = new SysOperation(card);
        SysOperationToolAdapter.OperationTool streamTool = (SysOperationToolAdapter.OperationTool)
                SysOperationToolAdapter.extractTools(card, sysOp).stream()
                        .filter(binding -> "execute_cmd_stream".equals(binding.localFunction().getCard().getName()))
                        .findFirst()
                        .orElseThrow()
                        .localFunction();

        Object result = streamTool.bind(sysOp).invoke(Map.of("command", "seq 1 200"));

        assertThat(result).isInstanceOf(com.openjiuwen.core.sysop.result.ExecuteCmdResult.class);
        com.openjiuwen.core.sysop.result.ExecuteCmdResult cmdResult =
                (com.openjiuwen.core.sysop.result.ExecuteCmdResult) result;
        assertThat(cmdResult.getData().getStdout()).contains("1\n").contains("200");
    }

    private static void assertCompleteTwoHundredLines(List<ExecuteCmdStreamResult> chunks) {
        String stdout = joinedStdout(chunks);
        List<String> lines = stdout.lines().filter(line -> !line.isBlank()).toList();
        assertThat(lines).containsExactlyElementsOf(
                IntStream.rangeClosed(1, LINE_COUNT).mapToObj(String::valueOf).toList());
        ExecuteCmdChunkData exit = chunks.stream()
                .map(ExecuteCmdStreamResult::getData)
                .filter(data -> data.getExitCode() != null)
                .reduce((first, second) -> second)
                .orElseThrow();
        assertThat(exit.getExitCode()).isZero();
    }

    private static String joinedStdout(List<ExecuteCmdStreamResult> chunks) {
        return chunks.stream()
                .map(ExecuteCmdStreamResult::getData)
                .filter(data -> data != null && "stdout".equals(data.getType()))
                .map(data -> data.getText() == null ? "" : data.getText())
                .collect(Collectors.joining());
    }

    private SandboxShellOperation sandboxOperation(HttpClient httpClient) {
        return new SandboxShellOperation(
                "shell",
                OperationMode.SANDBOX,
                "Sandbox shell execution operation",
                SandboxRunConfig.builder()
                        .config(jiuwenBoxConfig(httpClient))
                        .isolationKeyTemplate("sandbox-stream-capability")
                        .build());
    }

    private static SandboxGatewayConfig jiuwenBoxConfig(HttpClient httpClient) {
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(BASE_URL);
        config.getParams().put("_ojw_http_client", httpClient);
        return config;
    }

    private static HttpClient mockJiuwenBoxClient(String stdout, long execDelayMillis) throws Exception {
        return mockJiuwenBoxClient(stdout, execDelayMillis, new AtomicLong());
    }

    private static HttpClient mockJiuwenBoxClient(String stdout, long execDelayMillis, AtomicLong execReturnedAtMillis)
            throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any())).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            String path = request.uri().getPath();
            int statusCode = 200;
            String body = "{}";
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                statusCode = 201;
                body = "{\"id\":\"physical-stream\",\"phase\":\"ready\",\"runtime\":\"process\"}";
            } else if ("GET".equals(request.method()) && path.matches("/api/v1/sandboxes/[^/]+")) {
                body = "{\"id\":\"physical-stream\",\"phase\":\"ready\",\"runtime\":\"process\"}";
            } else if ("POST".equals(request.method()) && path.endsWith("/exec")) {
                if (execDelayMillis > 0L) {
                    Thread.sleep(execDelayMillis);
                }
                execReturnedAtMillis.set(System.nanoTime());
                body = "{\"stdout\":" + jsonString(stdout) + ",\"stderr\":\"\",\"exit_code\":0}";
            } else if ("DELETE".equals(request.method())) {
                statusCode = 204;
                body = "";
            } else if ("PUT".equals(request.method()) && "/api/v1/timeout".equals(path)) {
                body = "{}";
            }
            return mockResponse(statusCode, body);
        });
        return httpClient;
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockResponse(int statusCode, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        return response;
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static String twoHundredLineStdout() {
        return IntStream.rangeClosed(1, LINE_COUNT)
                .mapToObj(String::valueOf)
                .collect(Collectors.joining("\n", "", "\n"));
    }

    private static String twoHundredLineCommand() {
        return "python -c \"print('\\n'.join(str(i) for i in range(1,201)))\"";
    }

    private static String delayedTwoLineCommand() {
        return "python -c \"import time; print('first', flush=True); time.sleep(1.2); print('second', flush=True)\"";
    }

    private static TimedChunks collectTimed(Flow.Publisher<ExecuteCmdStreamResult> publisher) throws Exception {
        TimingSubscriber subscriber = new TimingSubscriber();
        publisher.subscribe(subscriber);
        return subscriber.await();
    }

    private static void resetGateway() throws Exception {
        Field field = com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, null);
    }

    private record TimedChunks(
            List<ExecuteCmdStreamResult> chunks,
            long firstStdoutChunkAtMillis,
            long completedAtMillis) {
    }

    private static final class TimingSubscriber implements Flow.Subscriber<ExecuteCmdStreamResult> {
        private final long startedAt = System.nanoTime();
        private final List<ExecuteCmdStreamResult> items = new ArrayList<>();
        private final CompletableFuture<TimedChunks> done = new CompletableFuture<>();
        private volatile long firstStdoutChunkAtMillis = -1L;
        private Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ExecuteCmdStreamResult item) {
            items.add(item);
            if (firstStdoutChunkAtMillis < 0L
                    && item.getData() != null
                    && "stdout".equals(item.getData().getType())
                    && item.getData().getText() != null
                    && !item.getData().getText().isBlank()) {
                firstStdoutChunkAtMillis = elapsedMillis();
            }
        }

        @Override
        public void onError(Throwable throwable) {
            done.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            done.complete(new TimedChunks(List.copyOf(items), firstStdoutChunkAtMillis, elapsedMillis()));
        }

        private TimedChunks await() throws Exception {
            try {
                return done.get(20, TimeUnit.SECONDS);
            } finally {
                if (subscription != null) {
                    subscription.cancel();
                }
            }
        }

        private long elapsedMillis() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        }
    }
}

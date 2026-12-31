/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.protocal.BaseFsProtocal;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ReadFileData;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.WriteFileData;
import com.openjiuwen.core.sysop.result.WriteFileResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGatewayClient;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;
import com.openjiuwen.core.sysop.sandbox.providers.BaseFsProvider;
import com.openjiuwen.core.sysop.sandbox.providers.BaseShellProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * SESSION-scoped sandbox operations must keep each conversation on its own sandbox.
 */
class SandboxSessionIsolationTest {
    private static final String LAUNCHER = "session-isolation-launcher";
    private static final String SANDBOX_TYPE = "session-isolation-sandbox";
    private static final String MARKER_PATH = "/workspace/marker.txt";
    private static final String MARKER_A = "marker-from-session-a";
    private static final String MARKER_B = "marker-from-session-b";

    private static final List<String> LAUNCHED_KEYS = new CopyOnWriteArrayList<>();
    private static final Map<String, Map<String, String>> SANDBOX_FILES = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        LAUNCHED_KEYS.clear();
        SANDBOX_FILES.clear();
        SessionContextHolder.clearCurrentSession();
        LoggingUtils.setSessionId();
        resetGateway();
        Class.forName(SandboxFsOperation.class.getName());
        Class.forName(SandboxShellOperation.class.getName());
        SandboxRegistry.registerLauncher(LAUNCHER, RecordingLauncher.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "fs", InMemoryFsProvider.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "shell", InMemoryShellProvider.class);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (String key : LAUNCHED_KEYS) {
            SandboxGatewayClient.release(key, "keep").handle((ignored, error) -> null).join();
        }
        SandboxRegistry.unregisterLauncher(LAUNCHER);
        SandboxRegistry.unregisterProvider(SANDBOX_TYPE, "fs");
        SandboxRegistry.unregisterProvider(SANDBOX_TYPE, "shell");
        SessionContextHolder.clearCurrentSession();
        LoggingUtils.setSessionId();
        resetGateway();
    }

    @Test
    void sessionBCannotReadFileWrittenBySessionA() {
        SysOperation sysOp = sessionScopedOperation();

        bindSession("session-a");
        writeFile(sysOp, MARKER_A);
        assertEquals(MARKER_A, readFile(sysOp));

        bindSession("session-b");
        assertEquals("<missing>", readFile(sysOp), "session B must not see session A's marker");
        writeFile(sysOp, MARKER_B);
        assertEquals(MARKER_B, readFile(sysOp));

        bindSession("session-a");
        assertEquals(MARKER_A, readFile(sysOp), "session A must keep its own marker");
        assertEquals(2, LAUNCHED_KEYS.size(), "launched keys = " + LAUNCHED_KEYS);
        assertNotEquals(LAUNCHED_KEYS.get(0), LAUNCHED_KEYS.get(1));
    }

    @Test
    void sessionBCannotCatMarkerWrittenBySessionA() {
        SysOperation sysOp = sessionScopedOperation();

        bindSession("session-a");
        exec(sysOp, "write " + MARKER_A);
        assertEquals(MARKER_A, exec(sysOp, "cat marker"));

        bindSession("session-b");
        assertEquals("<missing>", exec(sysOp, "cat marker"), "session B cat must not see session A's marker");
        assertEquals(2, LAUNCHED_KEYS.size(), "launched keys = " + LAUNCHED_KEYS);
    }

    @Test
    void boundSessionWinsOverStaleLoggingSessionOnWorkerThread() throws Exception {
        SysOperation sysOp = sessionScopedOperation();
        LoggingUtils.setSessionId("stale-logging-session");

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> {
                bindSession("session-a");
                writeFile(sysOp, MARKER_A);
            }).get(10, TimeUnit.SECONDS);
            String readByB = worker.submit(() -> {
                bindSession("session-b");
                return readFile(sysOp);
            }).get(10, TimeUnit.SECONDS);
            assertEquals("<missing>", readByB);
        } finally {
            worker.shutdownNow();
        }
        assertEquals(2, LAUNCHED_KEYS.size(), "launched keys = " + LAUNCHED_KEYS);
    }

    @Test
    void concurrentSessionsKeepOwnFileContent() throws Exception {
        SysOperation sysOp = sessionScopedOperation();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch bothWritten = new CountDownLatch(2);
        try {
            Future<String> sessionA = pool.submit(() -> runSessionRound(sysOp, "session-a", MARKER_A, bothWritten));
            Future<String> sessionB = pool.submit(() -> runSessionRound(sysOp, "session-b", MARKER_B, bothWritten));
            assertEquals(MARKER_A, sessionA.get(15, TimeUnit.SECONDS));
            assertEquals(MARKER_B, sessionB.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, LAUNCHED_KEYS.size(), "launched keys = " + LAUNCHED_KEYS);
        assertTrue(LAUNCHED_KEYS.get(0).contains("session-a") || LAUNCHED_KEYS.get(1).contains("session-a"));
        assertTrue(LAUNCHED_KEYS.get(0).contains("session-b") || LAUNCHED_KEYS.get(1).contains("session-b"));
    }

    private static String runSessionRound(
            SysOperation sysOp, String sessionId, String marker, CountDownLatch bothWritten) throws InterruptedException {
        bindSession(sessionId);
        try {
            writeFile(sysOp, marker);
            bothWritten.countDown();
            assertTrue(bothWritten.await(10, TimeUnit.SECONDS));
            return readFile(sysOp);
        } finally {
            SessionContextHolder.clearCurrentSession();
        }
    }

    private static SysOperation sessionScopedOperation() {
        SysOperationCard card = SysOperationCard.builder()
                .id("session-isolation-op")
                .mode(OperationMode.SANDBOX)
                .gatewayConfig(SandboxGatewayConfig.builder()
                        .isolation(SandboxIsolationConfig.builder()
                                .containerScope(ContainerScope.SESSION)
                                .build())
                        .launcherConfig(SandboxLauncherConfig.builder()
                                .launcherType(LAUNCHER)
                                .sandboxType(SANDBOX_TYPE)
                                .baseUrl("http://session-isolation")
                                .build())
                        .timeoutSeconds(30)
                        .build())
                .build();
        return new SysOperation(card);
    }

    private static void bindSession(String sessionId) {
        SessionContextHolder.setCurrentSession(AgentSession.createAgentSession(sessionId, null, null));
        LoggingUtils.setSessionId(sessionId);
    }

    private static void writeFile(SysOperation sysOp, String content) {
        WriteFileResult result = sysOp.fs().writeFile(
                MARKER_PATH,
                content,
                BaseFsOperation.FileMode.TEXT,
                false,
                false,
                false,
                true,
                null,
                "utf-8",
                null).join();
        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
    }

    private static String readFile(SysOperation sysOp) {
        ReadFileResult result = sysOp.fs().readFile(
                MARKER_PATH,
                BaseFsOperation.FileMode.TEXT,
                null,
                null,
                null,
                "utf-8",
                0,
                null).join();
        if (result.getData() == null || result.getData().getContent() == null) {
            return "<missing>";
        }
        return String.valueOf(result.getData().getContent());
    }

    private static String exec(SysOperation sysOp, String command) {
        ExecuteCmdResult result = sysOp.shell().executeCmd(command, null, 30, null, null, null).join();
        return result.getData().getStdout();
    }

    private static void resetGateway() throws Exception {
        Field field = com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, null);
    }

    /**
     * Launcher that records the isolation key of every launch.
     */
    public static final class RecordingLauncher extends SandboxLauncher {
        @Override
        public CompletableFuture<LaunchedSandbox> launch(SandboxLauncherConfig config, int timeoutSeconds,
                String isolationKey) {
            LAUNCHED_KEYS.add(isolationKey);
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox(config.getBaseUrl(), "sbx-" + isolationKey));
        }
    }

    /**
     * File provider backed by an in-memory store per sandbox.
     */
    public static final class InMemoryFsProvider extends BaseFsProvider {
        public InMemoryFsProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            super(endpoint, config);
        }

        @Override
        public CompletableFuture<WriteFileResult> writeFile(String path, String content, String mode,
                boolean prependNewline, boolean appendNewline, boolean append, boolean createIfNotExist,
                String permissions, String encoding, Map<String, Object> options) {
            files().put(path, content);
            WriteFileResult result = new WriteFileResult();
            result.setCode(StatusCode.SUCCESS.getCode());
            result.setData(WriteFileData.builder().path(path).size(content.length()).mode(mode).build());
            return CompletableFuture.completedFuture(result);
        }

        @Override
        public CompletableFuture<ReadFileResult> readFile(String path, String mode, Integer head, Integer tail,
                BaseFsProtocal.LineRange lineRange, String encoding, int chunkSize, Map<String, Object> options) {
            ReadFileResult result = new ReadFileResult();
            result.setCode(StatusCode.SUCCESS.getCode());
            result.setData(ReadFileData.builder()
                    .path(path)
                    .content(files().getOrDefault(path, "<missing>"))
                    .mode(mode)
                    .build());
            return CompletableFuture.completedFuture(result);
        }

        private Map<String, String> files() {
            return SANDBOX_FILES.computeIfAbsent(getEndpoint().sandboxId(), ignored -> new ConcurrentHashMap<>());
        }
    }

    /**
     * Shell provider backed by the same in-memory store per sandbox.
     */
    public static final class InMemoryShellProvider extends BaseShellProvider {
        public InMemoryShellProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            super(endpoint, config);
        }

        @Override
        public CompletableFuture<ExecuteCmdResult> executeCmd(String command, String cwd, Integer timeoutSeconds,
                Map<String, String> environment, Map<String, Object> options) {
            Map<String, String> files = SANDBOX_FILES.computeIfAbsent(
                    getEndpoint().sandboxId(), ignored -> new ConcurrentHashMap<>());
            String stdout;
            if (command.startsWith("write ")) {
                files.put(MARKER_PATH, command.substring("write ".length()));
                stdout = "ok";
            } else {
                stdout = files.getOrDefault(MARKER_PATH, "<missing>");
            }
            ExecuteCmdResult result = new ExecuteCmdResult();
            result.setCode(StatusCode.SUCCESS.getCode());
            result.setData(ExecuteCmdData.builder().command(command).exitCode(0).stdout(stdout).build());
            return CompletableFuture.completedFuture(result);
        }
    }
}

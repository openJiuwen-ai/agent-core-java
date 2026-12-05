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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Concurrency regressions for the JiuwenBox provider lifecycle.
 *
 * <p>The mock HTTP server runs on a real thread pool so create requests from different isolation
 * keys can overlap on the wire. The tests intentionally coordinate arrivals with latches instead
 * of sleeps where a wrong implementation would otherwise hide the serialization.</p>
 */
class JiuwenBoxProviderConcurrencyTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private ThreadPoolExecutor serverExecutor;
    private ThreadPoolExecutor callerExecutor;

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
        if (callerExecutor != null) {
            callerExecutor.shutdownNow();
        }
        JiuwenBoxProviderSupport.clearSharedSandbox("http://127.0.0.1");
    }

    @Test
    void differentIsolationKeysCreateSandboxesInParallel() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdCreatesUntilArrivals(2);
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig first = gatewayConfig(baseUrl, Map.of(), "isolation-a");
        SandboxGatewayConfig second = gatewayConfig(baseUrl, Map.of(), "isolation-b");
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);

        Future<String> firstId = callerExecutor.submit(
                () -> new JiuwenBoxProviderSupport.ProviderState(endpoint, first).getSandboxId());
        Future<String> secondId = callerExecutor.submit(
                () -> new JiuwenBoxProviderSupport.ProviderState(endpoint, second).getSandboxId());

        String idA = firstId.get(10, TimeUnit.SECONDS);
        String idB = secondId.get(10, TimeUnit.SECONDS);

        assertNotEquals(idA, idB);
        assertEquals(2, state.createAttempts.get());
        assertFalse(state.createGateTimedOut.get(),
                "different isolation keys must reach the create endpoint concurrently");
        assertTrue(state.maxActiveCreates.get() >= 2,
                "expected overlapping POST /api/v1/sandboxes, maxActive=" + state.maxActiveCreates.get());
        assertEquals(1, state.timeoutCalls.get(), "idle-timeout PUT should be deduplicated per base URL");
    }

    @Test
    void sameScopeAcrossFsShellAndCodeCreatesOnceAndWaitsForPreserveUpload() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.requireUploadBeforeUse();
        state.holdUploadUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        Path preserveFile = tempDir.resolve("preserve.txt");
        Files.writeString(preserveFile, "preserved-content", StandardCharsets.UTF_8);

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(
                "preserve_files_upload", List.of(Map.of(
                        "host_path", preserveFile.toString(),
                        "sandbox_path", "/persisted/preserve.txt",
                        "kind", "file"))), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxFsProvider fsProvider = new JiuwenBoxFsProvider(endpoint, config);
        JiuwenBoxShellProvider shellProvider = new JiuwenBoxShellProvider(endpoint, config);
        JiuwenBoxCodeProvider codeProvider = new JiuwenBoxCodeProvider(endpoint, config);

        Future<ReadFileResult> readFuture = callerExecutor.submit(() -> fsProvider.readFile(
                "/persisted/preserve.txt", "text", null, null, null, "utf-8", 0, null).join());
        Future<ExecuteCmdResult> shellFuture = callerExecutor.submit(
                () -> shellProvider.executeCmd("echo shared", null, 30, null, null).join());
        Future<ExecuteCodeResult> codeFuture = callerExecutor.submit(
                () -> codeProvider.executeCode("print('shared')", "python", 30, null, null, null).join());

        assertTrue(state.awaitUploadStarted(5, TimeUnit.SECONDS),
                "leader must start the preserve upload before publishing the sandbox as ready");
        Thread.sleep(500);
        assertFalse(state.prematureUse.get(),
                "waiters used the sandbox while preserve upload was still running");
        assertEquals(0, state.execCalls.get(), "no exec may run before preserve upload completes");
        assertEquals(0, state.downloadCalls.get(), "no download may run before preserve upload completes");

        state.releaseUpload();
        ReadFileResult readResult = readFuture.get(10, TimeUnit.SECONDS);
        ExecuteCmdResult shellResult = shellFuture.get(10, TimeUnit.SECONDS);
        ExecuteCodeResult codeResult = codeFuture.get(10, TimeUnit.SECONDS);

        assertEquals(StatusCode.SUCCESS.getCode(), readResult.getCode());
        assertTrue(String.valueOf(readResult.getData().getContent())
                .contains("uploaded:/persisted/preserve.txt"));
        assertEquals(StatusCode.SUCCESS.getCode(), shellResult.getCode());
        assertEquals(StatusCode.SUCCESS.getCode(), codeResult.getCode());
        assertEquals(1, state.createAttempts.get(), "fs/shell/code sharing one scope must create once");
        assertEquals(1, state.uploadCalls.get(), "preserve upload must run once for the shared sandbox");
    }

    @Test
    void createFailureIsSharedWithWaitersAndCanBeRetried() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.failNextCreate();
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxProviderSupport.ProviderState first = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);
        JiuwenBoxProviderSupport.ProviderState second = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);

        Future<String> firstId = callerExecutor.submit(first::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));
        Future<String> secondId = callerExecutor.submit(second::getSandboxId);
        Thread.sleep(200);
        state.releaseCreates();

        ExecutionException firstFailure = assertThrows(ExecutionException.class,
                () -> firstId.get(5, TimeUnit.SECONDS));
        assertTrue(firstFailure.getCause() instanceof JiuwenBoxProviderSupport.JiuwenBoxHttpException);
        ExecutionException secondFailure = assertThrows(ExecutionException.class,
                () -> secondId.get(5, TimeUnit.SECONDS));
        assertTrue(secondFailure.getCause() instanceof JiuwenBoxProviderSupport.JiuwenBoxHttpException,
                "a waiter must observe the shared creation failure instead of issuing another POST");
        assertEquals(1, state.createAttempts.get());

        String retried = first.getSandboxId();
        assertTrue(retried.startsWith("sandbox-"));
        assertEquals(2, state.createAttempts.get(), "failed creation must be retryable");
        assertEquals(retried, new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        assertEquals(2, state.createAttempts.get(), "retry must publish the id into the shared cache");
    }

    @Test
    void coldCreateAndRecreateShareOneCreateAndKeepTheNewId() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.missingSandboxIds.add("stale-1");
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        JiuwenBoxProviderSupport.ProviderState cold = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);
        JiuwenBoxCodeProvider staleProvider = new JiuwenBoxCodeProvider(
                new SandboxEndpoint(baseUrl, "stale-1"), config);

        Future<String> coldIdFuture = callerExecutor.submit(cold::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));
        state.expectExecStart();
        Future<ExecuteCodeResult> codeFuture = callerExecutor.submit(() -> staleProvider.executeCode(
                "print('after-recreate')", "python", 30, null, null, null).join());
        assertTrue(state.awaitExecStarted(5, TimeUnit.SECONDS),
                "the stale provider should attempt an exec against stale-1 while cold create is in flight");
        assertEquals(1, state.execCalls.get());
        state.releaseCreates();

        String coldId = coldIdFuture.get(10, TimeUnit.SECONDS);
        ExecuteCodeResult codeResult = codeFuture.get(10, TimeUnit.SECONDS);

        assertEquals(StatusCode.SUCCESS.getCode(), codeResult.getCode());
        assertEquals(1, state.createAttempts.get(), "cold create and recreate must not create twice");
        assertEquals(coldId, staleProvider.getSandboxId());
        assertTrue(state.deletedSandboxIds.contains("stale-1"));
        assertFalse(state.deletedSandboxIds.contains(coldId), "recreate must not delete the freshly created sandbox");
    }

    @Test
    void lateOldIdDeleteAndOldEndpointDoNotClearOrResurrectTheNewId() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.missingSandboxIds.add("old-A");
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint freshEndpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxProviderSupport.ProviderState fresh = new JiuwenBoxProviderSupport.ProviderState(
                freshEndpoint, config);
        String newId = fresh.getSandboxId();
        assertEquals(1, state.createAttempts.get());

        JiuwenBoxCodeProvider staleProvider = new JiuwenBoxCodeProvider(
                new SandboxEndpoint(baseUrl, "old-A"), config);
        ExecuteCodeResult codeResult = staleProvider.executeCode(
                "print('recovered')", "python", 30, null, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), codeResult.getCode());
        assertEquals(1, state.createAttempts.get(), "old endpoint must recover through the shared cache");
        assertEquals(newId, staleProvider.getSandboxId(), "old endpoint must not write its history id back");

        JiuwenBoxProviderSupport.ProviderState deleter = new JiuwenBoxProviderSupport.ProviderState(
                freshEndpoint, config);
        deleter.deleteSandbox("old-A", Runnable::run).join();
        assertTrue(state.deletedSandboxIds.contains("old-A"));

        assertEquals(List.of(newId), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "a late DELETE for the old id must not invalidate the new shared id");
        assertEquals(1, state.createAttempts.get());
    }

    @Test
    void validExplicitSandboxIdDoesNotTriggerCreate() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        JiuwenBoxCodeProvider provider = new JiuwenBoxCodeProvider(
                new SandboxEndpoint(baseUrl, "explicit-1"), config);

        ExecuteCodeResult result = provider.executeCode(
                "print('explicit')", "python", 30, null, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), result.getCode());
        assertEquals(0, state.createAttempts.get());
        assertEquals("explicit-1", provider.getSandboxId());
    }

    @Test
    void explicitEndpointAndLauncherPinsBeatCachedIdWithoutCreating() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();

        String cachedId = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), gatewayConfig(baseUrl, Map.of(), null)).getSandboxId();
        assertEquals(1, state.createAttempts.get());

        JiuwenBoxCodeProvider endpointPinned = new JiuwenBoxCodeProvider(
                new SandboxEndpoint(baseUrl, "endpoint-pin-B"), gatewayConfig(baseUrl, Map.of(), null));
        ExecuteCodeResult endpointResult = endpointPinned.executeCode(
                "print('endpoint-pin')", "python", 30, null, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), endpointResult.getCode());
        assertEquals("endpoint-pin-B", endpointPinned.getSandboxId(),
                "a directly constructed endpoint pin must not be replaced by the cached id");

        JiuwenBoxCodeProvider launcherPinned = new JiuwenBoxCodeProvider(
                new SandboxEndpoint(baseUrl, null),
                gatewayConfig(baseUrl, Map.of("sandbox_id", "launcher-pin-B"), null));
        ExecuteCodeResult launcherResult = launcherPinned.executeCode(
                "print('launcher-pin')", "python", 30, null, null, null).join();

        assertEquals(StatusCode.SUCCESS.getCode(), launcherResult.getCode());
        assertEquals("launcher-pin-B", launcherPinned.getSandboxId(),
                "a launcher sandbox_id pin must not be replaced by the cached id");
        assertEquals(List.of("endpoint-pin-B", "launcher-pin-B"), state.execSandboxIds);
        assertTrue(state.execSandboxIds.stream().noneMatch(cachedId::equals),
                "pinned operations must never execute against the unrelated cached sandbox");
        assertEquals(1, state.createAttempts.get(), "explicit pins must not trigger a create");
        assertEquals(List.of(cachedId), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "explicit pins may seed only an empty cache and must not overwrite the published id");
    }

    @Test
    void coldCallerWaitsForInflightRecreateInsteadOfReturningStaleCache() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        String staleId = new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId();
        assertEquals(1, state.createAttempts.get());

        state.holdCreatesUntilReleased();
        JiuwenBoxProviderSupport.ProviderState recreateLeader = new JiuwenBoxProviderSupport.ProviderState(
                endpoint, config);
        Future<String> leaderId = callerExecutor.submit(() -> recreateLeader.recreateSandboxAfterLoss(staleId));
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS),
                "the recreate leader must be blocked in its create before the cold caller runs");

        Future<String> coldId = callerExecutor.submit(
                () -> new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        Thread.sleep(200);
        assertFalse(coldId.isDone(),
                "a cold caller must wait for the in-flight recreate instead of reading the stale cache");

        state.releaseCreates();
        String newId = leaderId.get(10, TimeUnit.SECONDS);
        String coldResolved = coldId.get(10, TimeUnit.SECONDS);

        assertEquals(newId, coldResolved, "both callers must observe the recreated sandbox id");
        assertNotEquals(staleId, coldResolved, "the cold caller must not use the stale cached id");
        assertEquals(2, state.createAttempts.get(), "the cold caller must join the recreate instead of creating");
    }

    @Test
    void coldWaiterSharesInflightRecreateFailureInsteadOfUsingStaleCache() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        String staleId = new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId();
        assertEquals(1, state.createAttempts.get());

        state.failNextCreate();
        state.holdCreatesUntilReleased();
        JiuwenBoxProviderSupport.ProviderState recreateLeader = new JiuwenBoxProviderSupport.ProviderState(
                endpoint, config);
        Future<String> leaderId = callerExecutor.submit(() -> recreateLeader.recreateSandboxAfterLoss(staleId));
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));

        Future<String> coldId = callerExecutor.submit(
                () -> new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        Thread.sleep(200);
        assertFalse(coldId.isDone(),
                "a cold caller must wait for the in-flight recreate instead of reading the stale cache");

        state.releaseCreates();
        ExecutionException leaderFailure = assertThrows(ExecutionException.class,
                () -> leaderId.get(10, TimeUnit.SECONDS));
        ExecutionException coldFailure = assertThrows(ExecutionException.class,
                () -> coldId.get(10, TimeUnit.SECONDS));

        assertTrue(leaderFailure.getCause() instanceof JiuwenBoxProviderSupport.JiuwenBoxHttpException);
        assertSame(leaderFailure.getCause(), coldFailure.getCause(),
                "the cold waiter must receive the leader's failure instead of falling back to the stale id");
        assertEquals(2, state.createAttempts.get(), "the cold waiter must not start its own create");
    }

    @Test
    void deleteAfterCompletionBeforeSlotRetirementDoesNotReturnTheDeletedId() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxProviderSupport.ProviderState leader = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);
        Future<String> leaderId = callerExecutor.submit(leader::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));

        // Run inside the leader thread: complete(B) invokes this dependent before the leader
        // retires the old slot, so DELETE(B) lands exactly in the completion/retirement window.
        CompletableFuture<String> completedSlot = inFlightFuture(leader.sharedScopeKey());
        AtomicReference<Throwable> deleteFailure = new AtomicReference<>();
        CountDownLatch deleted = new CountDownLatch(1);
        completedSlot.whenComplete((publishedId, ignoredError) -> {
            try {
                new JiuwenBoxProviderSupport.ProviderState(endpoint, config)
                        .deleteSandbox(publishedId, Runnable::run).join();
            } catch (Throwable error) {
                deleteFailure.set(error);
            } finally {
                deleted.countDown();
            }
        });

        state.releaseCreates();
        String leaderResult = leaderId.get(10, TimeUnit.SECONDS);
        assertTrue(deleted.await(5, TimeUnit.SECONDS), "the DELETE must run after complete and before slot retirement");
        assertNull(deleteFailure.get(), () -> "DELETE failed: " + deleteFailure.get());

        assertEquals("sandbox-2", leaderResult,
                "the completed future must abandon the deleted id and rebuild");
        assertEquals(2, state.createAttempts.get());
        assertEquals(List.of("sandbox-1"), List.copyOf(state.deletedSandboxIds));
        assertTrue(state.deletedSandboxIds.contains("sandbox-1"), "the deleted generation must be gone");

        String subsequent = new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId();
        assertEquals(leaderResult, subsequent, "later callers must observe the rebuilt generation");
        assertEquals(2, state.createAttempts.get(), "the rebuilt id must be cached, not created again");
    }

    @Test
    void completedFutureAdoptsNewerIdWithoutCreatingAgain() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxProviderSupport.ProviderState leader = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);
        Future<String> leaderId = callerExecutor.submit(leader::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));

        // The dependent runs after complete(B) but before the leader retires B's slot. It deletes
        // B and lets another same-scope caller publish C, which the leader must adopt.
        CompletableFuture<String> completedSlot = inFlightFuture(leader.sharedScopeKey());
        AtomicReference<String> newerId = new AtomicReference<>();
        AtomicReference<Throwable> adoptionFailure = new AtomicReference<>();
        CountDownLatch adopted = new CountDownLatch(1);
        completedSlot.whenComplete((publishedId, ignoredError) -> {
            try {
                new JiuwenBoxProviderSupport.ProviderState(endpoint, config)
                        .deleteSandbox(publishedId, Runnable::run).join();
                newerId.set(new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
            } catch (Throwable error) {
                adoptionFailure.set(error);
            } finally {
                adopted.countDown();
            }
        });

        state.releaseCreates();
        String leaderResult = leaderId.get(10, TimeUnit.SECONDS);
        assertTrue(adopted.await(5, TimeUnit.SECONDS));
        assertNull(adoptionFailure.get(), () -> "newer create failed: " + adoptionFailure.get());
        assertEquals("sandbox-2", newerId.get());

        assertEquals(newerId.get(), leaderResult,
                "the leader must adopt the id published after its own completed value was deleted");
        assertEquals(2, state.createAttempts.get(), "adopting the newer id must not create a third sandbox");
        assertEquals(List.of("sandbox-1"), List.copyOf(state.deletedSandboxIds));

        assertEquals(leaderResult, new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        assertEquals(2, state.createAttempts.get());
    }

    @Test
    void gatewayHistoryEndpointWaitsForInflightCreateInsteadOfReadingCache() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayHistoryConfig(baseUrl);
        JiuwenBoxProviderSupport.ProviderState coldLeader = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);
        Future<String> leaderId = callerExecutor.submit(coldLeader::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));

        Future<String> historyId = callerExecutor.submit(() -> new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, "history-old"), config).getSandboxId());
        Thread.sleep(200);
        assertFalse(historyId.isDone(),
                "a gateway history endpoint must wait for the in-flight create instead of reading the cache");

        state.releaseCreates();
        String created = leaderId.get(10, TimeUnit.SECONDS);
        String adopted = historyId.get(10, TimeUnit.SECONDS);
        assertEquals(created, adopted, "the history endpoint must adopt the in-flight replacement");
        assertEquals("sandbox-1", adopted);
        assertEquals(1, state.createAttempts.get());
    }

    @Test
    void gatewayHistoryEndpointSharesInflightFailureInsteadOfUsingHistoryId() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.failNextCreate();
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayHistoryConfig(baseUrl);
        JiuwenBoxProviderSupport.ProviderState coldLeader = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);
        Future<String> leaderId = callerExecutor.submit(coldLeader::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));
        Future<String> historyId = callerExecutor.submit(() -> new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, "history-old"), config).getSandboxId());
        Thread.sleep(200);
        assertFalse(historyId.isDone());

        state.releaseCreates();
        ExecutionException leaderFailure = assertThrows(ExecutionException.class,
                () -> leaderId.get(10, TimeUnit.SECONDS));
        ExecutionException historyFailure = assertThrows(ExecutionException.class,
                () -> historyId.get(10, TimeUnit.SECONDS));
        assertSame(leaderFailure.getCause(), historyFailure.getCause(),
                "the history endpoint must share the in-flight failure, not fall back to its stale id");
        assertEquals(1, state.createAttempts.get());
    }

    @Test
    void gatewayHistoryEndpointDoesNotFallBackAfterWaitedIdWasDeleted() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        SandboxGatewayConfig config = gatewayHistoryConfig(baseUrl);
        SandboxEndpoint historyEndpoint = new SandboxEndpoint(baseUrl, "history-old");
        JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl);

        String sharedKey = new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).sharedScopeKey();
        seedCompletedSharedFuture(sharedKey, "deleted-B");
        try {
            IOException failure = assertThrows(IOException.class,
                    () -> new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).getSandboxId());
            assertTrue(String.valueOf(failure.getMessage()).contains("refusing to fall back"),
                    "a history endpoint must not fall back to its old id after the waited id was deleted");
            assertEquals(0, state.createAttempts.get(), "the history path must never create");
        } finally {
            removeSharedKeyState(sharedKey);
        }
    }

    @Test
    void recreateReturningStaleIdFailsOnceAndSharesFailureWithWaiters() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);

        String initial = new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId();
        assertEquals("sandbox-1", initial);

        state.forceNextCreateId(initial);
        state.holdCreatesUntilReleased();
        JiuwenBoxProviderSupport.ProviderState recreateLeader = new JiuwenBoxProviderSupport.ProviderState(
                endpoint, config);
        Future<String> leaderId = callerExecutor.submit(() -> recreateLeader.recreateSandboxAfterLoss(initial));
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));
        Future<String> waiterId = callerExecutor.submit(
                () -> new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        Thread.sleep(200);
        assertFalse(waiterId.isDone());

        state.releaseCreates();
        ExecutionException leaderFailure = assertThrows(ExecutionException.class,
                () -> leaderId.get(10, TimeUnit.SECONDS));
        ExecutionException waiterFailure = assertThrows(ExecutionException.class,
                () -> waiterId.get(10, TimeUnit.SECONDS));

        assertTrue(leaderFailure.getCause() instanceof IOException);
        assertTrue(waiterFailure.getCause() instanceof IOException);
        assertSame(leaderFailure.getCause(), waiterFailure.getCause(),
                "a waiter must share the stale-id recreate failure");
        assertEquals(2, state.createAttempts.get(),
                "returning the stale id must fail once instead of looping more POSTs");
        assertEquals(initial, new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        assertEquals(2, state.createAttempts.get());
    }

    @Test
    void interruptedWaiterDoesNotCancelTheSharedCreation() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdCreatesUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();

        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);
        JiuwenBoxProviderSupport.ProviderState leader = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);
        JiuwenBoxProviderSupport.ProviderState waiter = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);
        AtomicBoolean waiterInterrupted = new AtomicBoolean();

        Future<String> leaderId = callerExecutor.submit(leader::getSandboxId);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS));
        Future<String> waiterId = callerExecutor.submit(() -> {
            try {
                return waiter.getSandboxId();
            } catch (InterruptedException exception) {
                waiterInterrupted.set(true);
                return null;
            }
        });
        Thread.sleep(200);
        waiterId.cancel(true);
        state.releaseCreates();

        assertEquals("sandbox-1", leaderId.get(10, TimeUnit.SECONDS));
        Thread.sleep(200);
        assertTrue(waiterInterrupted.get(), "only the interrupted waiter should abort");
        assertEquals(1, state.createAttempts.get(), "waiter interruption must not restart or cancel creation");
    }

    @Test
    void completedScopesReclaimSingleFlightState() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);

        int scopes = 64;
        Map<String, String> createdByIsolationKey = new LinkedHashMap<>();
        for (int index = 0; index < scopes; index++) {
            String isolationKey = "reclaim-" + index;
            String sandboxId = new JiuwenBoxProviderSupport.ProviderState(
                    endpoint, gatewayConfig(baseUrl, Map.of(), isolationKey)).getSandboxId();
            createdByIsolationKey.put(isolationKey, sandboxId);
        }
        assertEquals(scopes, state.createAttempts.get());
        assertTrue(sharedKeyStates().isEmpty(),
                "completed task-level scopes must not keep single-flight state: " + sharedKeyStates().keySet());

        // Behavioral check: the published ids are still cached even though their state slots are gone.
        for (Map.Entry<String, String> entry : createdByIsolationKey.entrySet()) {
            String reused = new JiuwenBoxProviderSupport.ProviderState(
                    endpoint, gatewayConfig(baseUrl, Map.of(), entry.getKey())).getSandboxId();
            assertEquals(entry.getValue(), reused);
        }
        assertEquals(scopes, state.createAttempts.get(), "cache hits must not create again");
        assertTrue(sharedKeyStates().isEmpty(), "cache hits must not retain single-flight state");
    }

    @Test
    void clearAndDeleteRebuildOnceUnderConcurrentSameScopeCalls() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        SandboxEndpoint endpoint = new SandboxEndpoint(baseUrl, null);

        String warmId = new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId();
        assertEquals(1, state.createAttempts.get());
        assertTrue(sharedKeyStates().isEmpty(), "a completed create must release its state slot");

        // Clear the published id while a wave of same-scope callers rebuilds concurrently.
        state.holdCreatesUntilReleased();
        assertEquals(List.of(warmId), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl));
        List<Future<String>> clearWave = submitConcurrentSandboxIds(endpoint, config, 8);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS),
                "one caller must lead the rebuild after a clear");
        Thread.sleep(200);
        assertTrue(sharedKeyStates().size() <= 1,
                "same-scope callers must share one single-flight state, size=" + sharedKeyStates().size());
        state.releaseCreates();
        List<String> rebuiltIds = awaitSandboxIds(clearWave);

        assertEquals(2, state.createAttempts.get(), "a cleared same-scope wave must create exactly once");
        assertTrue(rebuiltIds.stream().allMatch(rebuiltIds.get(0)::equals),
                "all same-scope callers must observe the rebuilt id: " + rebuiltIds);
        assertTrue(sharedKeyStates().isEmpty(), "the rebuild wave must release its state slot");

        // Delete the current id and repeat: the delete must invalidate the cache, and the next
        // same-scope wave must still single-flight one create instead of duplicating state.
        String rebuiltId = rebuiltIds.get(0);
        new JiuwenBoxProviderSupport.ProviderState(endpoint, config)
                .deleteSandbox(rebuiltId, Runnable::run).join();
        assertTrue(state.deletedSandboxIds.contains(rebuiltId));
        assertEquals(List.of(), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "deleting the current id must invalidate the shared cache");

        state.holdCreatesUntilReleased();
        List<Future<String>> deleteWave = submitConcurrentSandboxIds(endpoint, config, 8);
        assertTrue(state.awaitCreateEntered(5, TimeUnit.SECONDS),
                "one caller must lead the rebuild after a delete");
        Thread.sleep(200);
        state.releaseCreates();
        List<String> deleteRebuiltIds = awaitSandboxIds(deleteWave);

        assertEquals(3, state.createAttempts.get(), "a deleted same-scope wave must create exactly once");
        assertTrue(deleteRebuiltIds.stream().allMatch(deleteRebuiltIds.get(0)::equals),
                "all same-scope callers must observe the rebuilt id: " + deleteRebuiltIds);
        assertNotEquals(rebuiltId, deleteRebuiltIds.get(0));
        assertTrue(sharedKeyStates().isEmpty(), "the post-delete wave must release its state slot");
        assertEquals(deleteRebuiltIds.get(0),
                new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId());
        assertEquals(3, state.createAttempts.get(), "the rebuilt id must be cached for later callers");
    }

    @Test
    void staleEndpointIdDoesNotResurrectAfterClearOrDelete() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        // Simulate the gateway handing back a stored sandbox record: its endpoint id is history,
        // not an explicit pin (the gateway marks such configs with its internal ID callback).
        SandboxGatewayConfig config = gatewayHistoryConfig(baseUrl);
        SandboxEndpoint historyEndpoint = new SandboxEndpoint(baseUrl, "history-old");
        SandboxEndpoint freshEndpoint = new SandboxEndpoint(baseUrl, null);

        // An empty cache must not be seeded from a historical endpoint id. The probe is behavioral:
        // clearSharedSandbox returns the currently published ids for the scope.
        assertEquals("history-old",
                new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).getSandboxId());
        assertEquals(List.of(), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "a historical endpoint id must not seed an empty shared cache");

        // The cache still works: a cold provider creates and the history provider adopts that id.
        String created = new JiuwenBoxProviderSupport.ProviderState(freshEndpoint, config).getSandboxId();
        assertEquals(1, state.createAttempts.get());
        assertEquals(created,
                new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).getSandboxId());

        // Clear, then repeatedly resolve the history endpoint: it may use its own id for the
        // current operation but must never re-seed the cache that clear just emptied.
        assertEquals(List.of(created), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl));
        assertEquals("history-old",
                new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).getSandboxId());
        assertEquals(List.of(), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "clear plus a stale endpoint get must not resurrect the shared id");
        assertEquals("history-old",
                new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).getSandboxId());
        assertEquals(List.of(), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "repeated stale endpoint gets must not resurrect the shared id");

        // Delete the current id, then resolve the history endpoint again: deleting must not be
        // undone by the stale endpoint writing its old id back.
        String rebuilt = new JiuwenBoxProviderSupport.ProviderState(freshEndpoint, config).getSandboxId();
        assertEquals(2, state.createAttempts.get());
        new JiuwenBoxProviderSupport.ProviderState(freshEndpoint, config)
                .deleteSandbox(rebuilt, Runnable::run).join();
        assertTrue(state.deletedSandboxIds.contains(rebuilt));
        assertEquals("history-old",
                new JiuwenBoxProviderSupport.ProviderState(historyEndpoint, config).getSandboxId());
        assertEquals(List.of(), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "delete plus a stale endpoint get must not resurrect the shared id");
    }

    @Test
    void publicationThrowBeforeActionDeletesCreatedSandboxAndAllowsFreshRetry() throws Exception {
        assertPublicationThrowIsCompensated(false);
    }

    @Test
    void publicationThrowAfterActionUndoesTentativeStateAndAllowsFreshRetry() throws Exception {
        assertPublicationThrowIsCompensated(true);
    }

    @Test
    void explicitPinWaitsForThrowingPublicationAndCleanupBeforeCallback() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdFirstDeleteUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        SandboxLifecycleProvider.ProviderScope scope = new SandboxLifecycleProvider.ProviderScope();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        List<String> callbacks = new CopyOnWriteArrayList<>();
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PROVIDER_SCOPE_PARAM, scope);
        config.getParams().put(
                SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, (Consumer<String>) callbacks::add);
        CountDownLatch publishActionRan = new CountDownLatch(1);
        CountDownLatch failPublication = new CountDownLatch(1);
        RuntimeException publicationFailure = new IllegalStateException("gated publication failure");
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM,
                (SandboxLifecycleProvider.SandboxPublicationHook) (sandboxId, publishAction) -> {
                    publishAction.run();
                    publishActionRan.countDown();
                    try {
                        if (!failPublication.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("gated publication was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("gated publication was interrupted", exception);
                    }
                    throw publicationFailure;
                });
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);
        Future<String> creation = callerExecutor.submit(provider::getSandboxId);
        Future<String> explicitPin;
        AtomicReference<Thread> explicitThread = new AtomicReference<>();
        try {
            assertTrue(publishActionRan.await(5, TimeUnit.SECONDS));
            assertEquals("sandbox-1", provider.currentSandboxId(),
                    "the publication action must expose the tentative id before the hook throws");
            assertTrue(isSandboxIdResolved(provider));

            config.getLauncherConfig().getExtraParams().put("sandbox_id", "pin-A");
            explicitPin = callerExecutor.submit(() -> {
                explicitThread.set(Thread.currentThread());
                return provider.getSandboxId();
            });
            awaitPublicationWaitOrCompletion(explicitPin, explicitThread);
            assertFalse(explicitPin.isDone(),
                    "an explicit pin must not return the tentative id while its publication is unresolved");
            assertTrue(callbacks.isEmpty(),
                    "an explicit pin must not invoke the callback for a tentative publication");

            failPublication.countDown();
            assertTrue(state.awaitDeleteEntered(5, TimeUnit.SECONDS));
            assertFalse(explicitPin.isDone(),
                    "the waiter must stay parked until failure cleanup and physical discard complete");
            assertTrue(callbacks.isEmpty());
        } finally {
            failPublication.countDown();
            state.releaseDeletes();
        }

        ExecutionException creationFailure = assertThrows(ExecutionException.class,
                () -> creation.get(5, TimeUnit.SECONDS));
        assertTrue(creationFailure.getCause() instanceof IOException);
        assertSame(publicationFailure, creationFailure.getCause().getCause(),
                "cleanup must retain the original publication failure");
        assertEquals("pin-A", explicitPin.get(5, TimeUnit.SECONDS),
                "after discard, the explicit pin must resolve normally instead of returning deleted B");
        assertEquals(List.of("sandbox-1"), state.deletedSandboxIds);
        assertEquals(List.of("pin-A"), callbacks,
                "the deleted tentative id must never reach the publication callback");

        config.getLauncherConfig().getExtraParams().remove("sandbox_id");
        scope.sharedSandboxIds().clear();
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM,
                (SandboxLifecycleProvider.SandboxPublicationHook) (sandboxId, publishAction) -> {
                    publishAction.run();
                    return true;
                });
        assertEquals("sandbox-2", provider.getSandboxId(),
                "a later un-pinned resolution must create and publish a coherent fresh sandbox");
        assertEquals("sandbox-2", provider.currentSandboxId());
        assertEquals("sandbox-2", scope.sharedSandboxIds().get(provider.sharedScopeKey()));
        assertEquals(List.of("pin-A", "sandbox-2"), callbacks);
        assertEquals(2, state.createAttempts.get());
        assertEquals(List.of("sandbox-1"), state.deletedSandboxIds,
                "fresh publication must not compensate the new id or repeat the old delete");
    }

    @Test
    void unknownCommitDoesNotDiscardPossiblyAuthoritativeSandbox() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        SandboxLifecycleProvider.ProviderScope scope = new SandboxLifecycleProvider.ProviderScope();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        List<String> callbacks = new CopyOnWriteArrayList<>();
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PROVIDER_SCOPE_PARAM, scope);
        config.getParams().put(
                SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, (Consumer<String>) callbacks::add);
        Constructor<SandboxLifecycleProvider.PublicationCommitUnknownException> constructor =
                SandboxLifecycleProvider.PublicationCommitUnknownException.class.getDeclaredConstructor(
                        String.class, Throwable.class, Throwable.class);
        constructor.setAccessible(true);
        IllegalStateException publicationFailure = new IllegalStateException("store write failed");
        SandboxLifecycleProvider.PublicationCommitUnknownException unknownCommit = constructor.newInstance(
                "publication commit outcome unknown", publicationFailure, null);
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM,
                (SandboxLifecycleProvider.SandboxPublicationHook) (sandboxId, publishAction) -> {
                    publishAction.run();
                    throw unknownCommit;
                });
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);

        IOException failure = assertThrows(IOException.class, provider::getSandboxId);

        assertSame(unknownCommit, failure.getCause(), "the unknown-commit signal must be retained");
        assertSame(publicationFailure, failure.getCause().getCause(),
                "the original publication failure must remain the nested cause");
        assertTrue(state.deletedSandboxIds.isEmpty(),
                "an unknown commit outcome must never physically discard a possibly authoritative id");
        assertEquals("sandbox-1", provider.currentSandboxId());
        assertTrue(isSandboxIdResolved(provider));
        assertEquals("sandbox-1", scope.sharedSandboxIds().get(provider.sharedScopeKey()));
        assertTrue(callbacks.isEmpty(), "the failed call must not publish a callback");

        assertEquals("sandbox-1", provider.getSandboxId(),
                "a later resolution must coherently retain the possibly authoritative id");
        assertEquals(List.of("sandbox-1"), callbacks);
        assertEquals(1, state.createAttempts.get());
        assertTrue(state.deletedSandboxIds.isEmpty());
    }

    @Test
    void pausedExplicitPinCannotOverwriteRecreatePublication() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of("sandbox_id", "pin-A"), null);
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);
        AtomicReference<Thread> explicitThread = new AtomicReference<>();
        Future<String> explicitId;
        String recreatedId;

        // Own the provider monitor so the explicit-pin caller pauses after its unresolved check.
        // The main thread can still recreate reentrantly and publish B before releasing that caller.
        synchronized (provider) {
            explicitId = callerExecutor.submit(() -> {
                explicitThread.set(Thread.currentThread());
                return provider.getSandboxId();
            });
            awaitMonitorBlockOrCompletion(explicitId, explicitThread);
            recreatedId = provider.recreateSandboxAfterLoss("pin-A");
            assertEquals("sandbox-1", recreatedId);
        }

        assertEquals(recreatedId, explicitId.get(5, TimeUnit.SECONDS),
                "the paused explicit pin must observe, not overwrite, the newer recreated id");
        assertEquals(recreatedId, provider.currentSandboxId());
        assertTrue(isSandboxIdResolved(provider));
        assertEquals(List.of(recreatedId), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl));
    }

    @Test
    void directSharedResolutionAdoptionCommitsUnderProviderMonitor() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), gatewayConfig(baseUrl, Map.of(), null));
        AtomicReference<Thread> callerThread = new AtomicReference<>();
        Future<String> resolved;

        synchronized (provider) {
            resolved = callerExecutor.submit(() -> {
                callerThread.set(Thread.currentThread());
                return provider.getSandboxId();
            });
            awaitMonitorBlockOrCompletion(resolved, callerThread);
            assertFalse(resolved.isDone(),
                    "direct no-hook adoption must wait for the provider monitor before committing id/flag");
        }

        assertEquals("sandbox-1", resolved.get(5, TimeUnit.SECONDS));
        assertEquals("sandbox-1", provider.currentSandboxId());
        assertTrue(isSandboxIdResolved(provider));
    }

    @Test
    void launcherFastRecoveryCommitsIdAndFlagUnderProviderMonitor() throws Exception {
        String baseUrl = "http://127.0.0.1";
        callerExecutor = newCallerExecutor();
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null),
                gatewayConfig(baseUrl, Map.of("sandbox_id", "fast-B"), null));
        AtomicReference<Thread> callerThread = new AtomicReference<>();
        Future<String> recovered;

        synchronized (provider) {
            recovered = callerExecutor.submit(() -> {
                callerThread.set(Thread.currentThread());
                return provider.recreateSandboxAfterLoss("stale-A");
            });
            awaitMonitorBlockOrCompletion(recovered, callerThread);
            assertFalse(recovered.isDone(),
                    "launcher fast recovery must commit its id and resolved flag under the provider monitor");
        }

        assertEquals("fast-B", recovered.get(5, TimeUnit.SECONDS));
        assertEquals("fast-B", provider.currentSandboxId());
        assertTrue(isSandboxIdResolved(provider));
    }

    @Test
    void interruptedStaleDeleteRestoresFlagInvalidatesAndStopsCleanup() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdFirstDeleteUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        String sharedKey = baseUrl;
        callerExecutor = newCallerExecutor();
        JiuwenBoxProviderSupport.registerSharedSandboxId(sharedKey, "stale-A");

        Class<?> scopeClass = Class.forName(JiuwenBoxProviderSupport.class.getName() + "$SandboxScope");
        Method directScope = scopeClass.getDeclaredMethod("direct", String.class);
        directScope.setAccessible(true);
        Object scope = directScope.invoke(null, sharedKey);
        Method cleanup = JiuwenBoxProviderSupport.class.getDeclaredMethod(
                "deleteStaleSandboxes", JiuwenBoxProviderSupport.JiuwenBoxClient.class, scopeClass,
                String.class, List.class, String.class);
        cleanup.setAccessible(true);
        AtomicReference<Thread> cleanupThread = new AtomicReference<>();
        AtomicBoolean interruptedAfterCleanup = new AtomicBoolean();

        try (JiuwenBoxProviderSupport.JiuwenBoxClient client =
                new JiuwenBoxProviderSupport.JiuwenBoxClient(baseUrl, 30)) {
            Future<Void> result = callerExecutor.submit(() -> {
                cleanupThread.set(Thread.currentThread());
                try {
                    cleanup.invoke(null, client, scope, sharedKey, List.of("stale-A", "stale-B"), "current-C");
                } catch (ReflectiveOperationException exception) {
                    throw new AssertionError("stale cleanup invocation failed", exception);
                } finally {
                    interruptedAfterCleanup.set(Thread.currentThread().isInterrupted());
                    Thread.interrupted();
                }
                return null;
            });
            assertTrue(state.awaitDeleteEntered(5, TimeUnit.SECONDS));
            cleanupThread.get().interrupt();
            try {
                result.get(5, TimeUnit.SECONDS);
            } finally {
                state.releaseDeletes();
            }
        }

        assertTrue(interruptedAfterCleanup.get(),
                "the actual interrupted cleanup thread must retain its restored interrupt flag");
        assertEquals(List.of("stale-A"), state.deletedSandboxIds,
                "an interrupted caller must not issue another stale DELETE");
        assertEquals(List.of(), JiuwenBoxProviderSupport.clearSharedSandbox(baseUrl),
                "the interrupted stale id must still be invalidated from the shared cache");
    }

    @Test
    void interruptedTimeoutPutRestoresFlagAndDoesNotCacheFailure() throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        state.holdFirstTimeoutUntilReleased();
        server = startServer(state);
        String baseUrl = baseUrl();
        callerExecutor = newCallerExecutor();
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), gatewayConfig(baseUrl, Map.of(), null));
        AtomicReference<Thread> timeoutThread = new AtomicReference<>();
        AtomicBoolean interruptedAfterTimeout = new AtomicBoolean();

        Future<Void> result = callerExecutor.submit(() -> {
            timeoutThread.set(Thread.currentThread());
            try {
                provider.configureServerIdleTimeout();
            } finally {
                interruptedAfterTimeout.set(Thread.currentThread().isInterrupted());
                Thread.interrupted();
            }
            return null;
        });
        assertTrue(state.awaitTimeoutEntered(5, TimeUnit.SECONDS));
        timeoutThread.get().interrupt();
        try {
            result.get(5, TimeUnit.SECONDS);
        } finally {
            state.releaseTimeouts();
        }

        assertTrue(interruptedAfterTimeout.get(),
                "the actual interrupted timeout caller must retain its restored interrupt flag");
        assertEquals(1, state.timeoutCalls.get(),
                "the interrupted leader must not continue with another timeout PUT");
        provider.configureServerIdleTimeout();
        assertEquals(2, state.timeoutCalls.get(),
                "a failed interrupted PUT must not be cached as successfully applied");
        provider.configureServerIdleTimeout();
        assertEquals(2, state.timeoutCalls.get(), "only the successful retry may populate the timeout cache");
    }

    private void assertPublicationThrowIsCompensated(boolean runPublishAction) throws Exception {
        MockJiuwenBoxState state = new MockJiuwenBoxState();
        server = startServer(state);
        String baseUrl = baseUrl();
        SandboxLifecycleProvider.ProviderScope scope = new SandboxLifecycleProvider.ProviderScope();
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        List<String> callbacks = new CopyOnWriteArrayList<>();
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PROVIDER_SCOPE_PARAM, scope);
        config.getParams().put(
                SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, (Consumer<String>) callbacks::add);
        RuntimeException publicationFailure = runPublishAction
                ? new IllegalStateException("store failed after publish action")
                : new UnsupportedOperationException("store failed before publish action");
        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM,
                (SandboxLifecycleProvider.SandboxPublicationHook) (sandboxId, publishAction) -> {
                    if (runPublishAction) {
                        publishAction.run();
                    }
                    throw publicationFailure;
                });
        JiuwenBoxProviderSupport.ProviderState provider = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(baseUrl, null), config);

        IOException failure = assertThrows(IOException.class, provider::getSandboxId);

        assertSame(publicationFailure, failure.getCause(), "the original publication failure must be retained");
        assertEquals(List.of("sandbox-1"), state.deletedSandboxIds,
                "a throwing publication must issue exactly one compensating DELETE");
        assertNull(provider.currentSandboxId(), "the discarded id must not remain provider-local");
        assertFalse(isSandboxIdResolved(provider), "a discarded tentative id must clear the resolved flag");
        assertFalse(scope.sharedSandboxIds().containsValue("sandbox-1"),
                "the discarded id must not remain in the generation cache");
        assertTrue(callbacks.isEmpty(), "a failed publication must not invoke the stale-id callback");

        config.getParams().put(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM,
                (SandboxLifecycleProvider.SandboxPublicationHook) (sandboxId, publishAction) -> {
                    publishAction.run();
                    return true;
                });
        assertEquals("sandbox-2", provider.getSandboxId(),
                "the retry must create a fresh sandbox instead of resurrecting the discarded id");
        assertEquals(List.of("sandbox-2"), callbacks,
                "only the fresh retry may reach the publication callback");
        assertEquals(2, state.createAttempts.get());
        assertEquals(List.of("sandbox-1"), state.deletedSandboxIds,
                "the successful retry must not trigger another compensation");
    }

    private static boolean isSandboxIdResolved(
            JiuwenBoxProviderSupport.ProviderState provider) throws ReflectiveOperationException {
        Field field = provider.getClass().getDeclaredField("isSandboxIdResolved");
        field.setAccessible(true);
        return field.getBoolean(provider);
    }

    private static void awaitMonitorBlockOrCompletion(
            Future<?> future, AtomicReference<Thread> callerThread) {
        awaitThreadStateOrCompletion(future, callerThread, Thread.State.BLOCKED);
    }

    private static void awaitPublicationWaitOrCompletion(
            Future<?> future, AtomicReference<Thread> callerThread) {
        awaitThreadStateOrCompletion(future, callerThread, Thread.State.WAITING);
    }

    private static void awaitThreadStateOrCompletion(
            Future<?> future, AtomicReference<Thread> callerThread, Thread.State expectedState) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread thread = callerThread.get();
            if (future.isDone() || thread != null && thread.getState() == expectedState) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("caller neither reached " + expectedState + " nor completed within 5 seconds");
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private List<Future<String>> submitConcurrentSandboxIds(
            SandboxEndpoint endpoint, SandboxGatewayConfig config, int callers) {
        List<Future<String>> futures = new ArrayList<>(callers);
        for (int index = 0; index < callers; index++) {
            futures.add(callerExecutor.submit(
                    () -> new JiuwenBoxProviderSupport.ProviderState(endpoint, config).getSandboxId()));
        }
        return futures;
    }

    private static List<String> awaitSandboxIds(List<Future<String>> futures) throws Exception {
        List<String> sandboxIds = new ArrayList<>(futures.size());
        for (Future<String> future : futures) {
            sandboxIds.add(future.get(15, TimeUnit.SECONDS));
        }
        return sandboxIds;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ?> sharedKeyStates() throws Exception {
        Field field = JiuwenBoxProviderSupport.class.getDeclaredField("SHARED_KEY_STATES");
        field.setAccessible(true);
        return (Map<String, ?>) field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<String> inFlightFuture(String sharedKey) throws Exception {
        Object keyState = sharedKeyStates().get(sharedKey);
        assertNotNull(keyState, "expected a single-flight state for scope " + sharedKey);
        Field inFlight = keyState.getClass().getDeclaredField("inFlight");
        inFlight.setAccessible(true);
        return (CompletableFuture<String>) inFlight.get(keyState);
    }

    @SuppressWarnings("unchecked")
    private static void seedCompletedSharedFuture(String sharedKey, String sandboxId) throws Exception {
        Class<?> keyStateClass = Class.forName(JiuwenBoxProviderSupport.class.getName() + "$SandboxKeyState");
        Constructor<?> constructor = keyStateClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object keyState = constructor.newInstance();
        Field inFlight = keyStateClass.getDeclaredField("inFlight");
        inFlight.setAccessible(true);
        inFlight.set(keyState, CompletableFuture.completedFuture(sandboxId));

        Field statesField = JiuwenBoxProviderSupport.class.getDeclaredField("SHARED_KEY_STATES");
        statesField.setAccessible(true);
        ((Map<String, Object>) statesField.get(null)).put(sharedKey, keyState);
    }

    @SuppressWarnings("unchecked")
    private static void removeSharedKeyState(String sharedKey) throws Exception {
        Field statesField = JiuwenBoxProviderSupport.class.getDeclaredField("SHARED_KEY_STATES");
        statesField.setAccessible(true);
        ((Map<String, Object>) statesField.get(null)).remove(sharedKey);
    }

    private HttpServer startServer(MockJiuwenBoxState state) throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> state.handle(exchange));
        serverExecutor = new ThreadPoolExecutor(
                16,
                16,
                30,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                namedThreads("jiuwenbox-mock-"));
        serverExecutor.allowCoreThreadTimeOut(true);
        httpServer.setExecutor(serverExecutor);
        httpServer.start();
        return httpServer;
    }

    private static ThreadPoolExecutor newCallerExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                8,
                8,
                30,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                namedThreads("jiuwenbox-caller-"));
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static ThreadFactory namedThreads(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private SandboxGatewayConfig gatewayConfig(String baseUrl, Map<String, Object> extraParams,
            String isolationKey) {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        launcherConfig.setIdleTtlSeconds(60);
        launcherConfig.setExtraParams(new LinkedHashMap<>(extraParams));
        Map<String, Object> params = new LinkedHashMap<>();
        if (isolationKey != null) {
            params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        }
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(30)
                .params(params)
                .build();
    }

    private SandboxGatewayConfig gatewayHistoryConfig(String baseUrl) {
        SandboxGatewayConfig config = gatewayConfig(baseUrl, Map.of(), null);
        config.getParams().put(
                SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM,
                (Consumer<String>) sandboxId -> { });
        return config;
    }

    private static final class MockJiuwenBoxState {

        private final Map<String, Map<String, byte[]>> sandboxFiles = new ConcurrentHashMap<>();
        private final AtomicInteger createAttempts = new AtomicInteger();
        private final AtomicInteger createSuccesses = new AtomicInteger();
        private final AtomicInteger activeCreates = new AtomicInteger();
        private final AtomicInteger maxActiveCreates = new AtomicInteger();
        private final AtomicInteger execCalls = new AtomicInteger();
        private final AtomicInteger downloadCalls = new AtomicInteger();
        private final AtomicInteger uploadCalls = new AtomicInteger();
        private final AtomicInteger timeoutCalls = new AtomicInteger();
        private final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private final List<String> execSandboxIds = new CopyOnWriteArrayList<>();
        private final Set<String> missingSandboxIds = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean createGateTimedOut = new AtomicBoolean();
        private final AtomicBoolean uploadFinished = new AtomicBoolean();
        private final AtomicBoolean prematureUse = new AtomicBoolean();
        private final AtomicInteger createFailuresRemaining = new AtomicInteger();
        private volatile String forcedNextCreateId;

        private volatile CountDownLatch createOverlapGate;
        private volatile CountDownLatch createEntered;
        private volatile CountDownLatch createRelease;
        private volatile CountDownLatch uploadEntered;
        private volatile CountDownLatch uploadRelease;
        private volatile CountDownLatch execEntered;
        private volatile CountDownLatch deleteEntered;
        private volatile CountDownLatch deleteRelease;
        private volatile CountDownLatch timeoutEntered;
        private volatile CountDownLatch timeoutRelease;
        private volatile boolean requireUploadBeforeUse;

        void holdCreatesUntilArrivals(int arrivals) {
            createOverlapGate = new CountDownLatch(arrivals);
        }

        void holdCreatesUntilReleased() {
            createEntered = new CountDownLatch(1);
            createRelease = new CountDownLatch(1);
        }

        void releaseCreates() {
            createRelease.countDown();
        }

        boolean awaitCreateEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return createEntered.await(timeout, unit);
        }

        void failNextCreate() {
            createFailuresRemaining.set(1);
        }

        void forceNextCreateId(String sandboxId) {
            forcedNextCreateId = sandboxId;
        }

        void requireUploadBeforeUse() {
            requireUploadBeforeUse = true;
        }

        void holdUploadUntilReleased() {
            uploadEntered = new CountDownLatch(1);
            uploadRelease = new CountDownLatch(1);
        }

        boolean awaitUploadStarted(long timeout, TimeUnit unit) throws InterruptedException {
            return uploadEntered.await(timeout, unit);
        }

        void releaseUpload() {
            uploadRelease.countDown();
        }

        void expectExecStart() {
            execEntered = new CountDownLatch(1);
        }

        boolean awaitExecStarted(long timeout, TimeUnit unit) throws InterruptedException {
            return execEntered.await(timeout, unit);
        }

        void holdFirstDeleteUntilReleased() {
            deleteEntered = new CountDownLatch(1);
            deleteRelease = new CountDownLatch(1);
        }

        boolean awaitDeleteEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return deleteEntered.await(timeout, unit);
        }

        void releaseDeletes() {
            deleteRelease.countDown();
        }

        void holdFirstTimeoutUntilReleased() {
            timeoutEntered = new CountDownLatch(1);
            timeoutRelease = new CountDownLatch(1);
        }

        boolean awaitTimeoutEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return timeoutEntered.await(timeout, unit);
        }

        void releaseTimeouts() {
            timeoutRelease.countDown();
        }

        void handle(HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                if ("/api/v1/sandboxes".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                    handleCreateSandbox(exchange);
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
                if (path.startsWith("/api/v1/sandboxes/") && "DELETE".equals(exchange.getRequestMethod())) {
                    handleDeleteSandbox(exchange);
                    return;
                }
                if ("/api/v1/timeout".equals(path) && "PUT".equals(exchange.getRequestMethod())) {
                    timeoutCalls.incrementAndGet();
                    CountDownLatch entered = timeoutEntered;
                    if (entered != null) {
                        timeoutEntered = null;
                        entered.countDown();
                        awaitQuietly(timeoutRelease, 5, TimeUnit.SECONDS);
                    }
                    writeJson(exchange, 200, Map.of("ok", true));
                    return;
                }
                writeJson(exchange, 404, Map.of("error", "not found"));
            } finally {
                exchange.close();
            }
        }

        private void handleCreateSandbox(HttpExchange exchange) throws IOException {
            createAttempts.incrementAndGet();
            int active = activeCreates.incrementAndGet();
            maxActiveCreates.accumulateAndGet(active, Math::max);
            try {
                CountDownLatch overlapGate = createOverlapGate;
                if (overlapGate != null) {
                    overlapGate.countDown();
                    awaitQuietly(overlapGate, 2, TimeUnit.SECONDS);
                    if (overlapGate.getCount() > 0) {
                        createGateTimedOut.set(true);
                    }
                }
                CountDownLatch entered = createEntered;
                if (entered != null) {
                    entered.countDown();
                }
                CountDownLatch release = createRelease;
                if (release != null) {
                    awaitQuietly(release, 5, TimeUnit.SECONDS);
                }
                if (createFailuresRemaining.getAndUpdate(value -> Math.max(value - 1, 0)) > 0) {
                    writeJson(exchange, 500, Map.of("error", "create failed"));
                    return;
                }
                String forcedId = forcedNextCreateId;
                String sandboxId;
                if (forcedId != null) {
                    forcedNextCreateId = null;
                    sandboxId = forcedId;
                } else {
                    sandboxId = "sandbox-" + createSuccesses.incrementAndGet();
                }
                sandboxFiles.putIfAbsent(sandboxId, new ConcurrentHashMap<>());
                writeJson(exchange, 201, Map.of("id", sandboxId));
            } finally {
                activeCreates.decrementAndGet();
            }
        }

        private void handleExec(HttpExchange exchange) throws IOException {
            execCalls.incrementAndGet();
            CountDownLatch entered = execEntered;
            if (entered != null) {
                entered.countDown();
            }
            String sandboxId = sandboxId(exchange.getRequestURI());
            execSandboxIds.add(sandboxId);
            markPrematureUseIfNeeded();
            if (missingSandboxIds.contains(sandboxId)) {
                writeJson(exchange, 404, Map.of("error", "Sandbox '" + sandboxId + "' not found"));
                return;
            }
            writeJson(exchange, 200, Map.of("stdout", "ok\n", "stderr", "", "exit_code", 0));
        }

        private void handleUpload(HttpExchange exchange) throws IOException {
            uploadCalls.incrementAndGet();
            CountDownLatch entered = uploadEntered;
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch release = uploadRelease;
            if (release != null) {
                awaitQuietly(release, 5, TimeUnit.SECONDS);
            }
            String sandboxId = sandboxId(exchange.getRequestURI());
            String sandboxPath = firstQuery(exchange.getRequestURI(), "sandbox_path");
            byte[] body = readAllBytes(exchange.getRequestBody());
            sandboxFiles.computeIfAbsent(sandboxId, ignored -> new ConcurrentHashMap<>())
                    .put(sandboxPath, ("uploaded:" + sandboxPath).getBytes(StandardCharsets.UTF_8));
            if (body.length == 0) {
                writeJson(exchange, 400, Map.of("error", "empty upload"));
                return;
            }
            uploadFinished.set(true);
            writeJson(exchange, 200, Map.of("ok", true));
        }

        private void handleDownload(HttpExchange exchange) throws IOException {
            downloadCalls.incrementAndGet();
            markPrematureUseIfNeeded();
            String sandboxId = sandboxId(exchange.getRequestURI());
            String sandboxPath = firstQuery(exchange.getRequestURI(), "sandbox_path");
            if (missingSandboxIds.contains(sandboxId)) {
                writeJson(exchange, 404, Map.of("error", "Sandbox '" + sandboxId + "' not found"));
                return;
            }
            byte[] content = sandboxFiles.getOrDefault(sandboxId, Map.of()).get(sandboxPath);
            if (content == null) {
                writeJson(exchange, 404, Map.of("error", "File not found: " + sandboxPath));
                return;
            }
            exchange.getResponseHeaders().add("content-type", "application/octet-stream");
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
        }

        private void handleDeleteSandbox(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            deletedSandboxIds.add(sandboxId);
            sandboxFiles.remove(sandboxId);
            CountDownLatch entered = deleteEntered;
            if (entered != null) {
                deleteEntered = null;
                entered.countDown();
                awaitQuietly(deleteRelease, 5, TimeUnit.SECONDS);
            }
            exchange.sendResponseHeaders(204, -1);
        }

        private void markPrematureUseIfNeeded() {
            if (requireUploadBeforeUse && !uploadFinished.get()) {
                prematureUse.set(true);
            }
        }

        private static void awaitQuietly(CountDownLatch latch, long timeout, TimeUnit unit) {
            try {
                latch.await(timeout, unit);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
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
            Map<String, List<String>> values = query(uri);
            return values.getOrDefault(key, List.of("")).stream().findFirst().orElse("");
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
    }
}

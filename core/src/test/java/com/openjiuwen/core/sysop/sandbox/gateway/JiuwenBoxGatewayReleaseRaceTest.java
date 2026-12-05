/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.GatewayInvokeRequest;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.PreDeploymentLauncher;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;
import com.openjiuwen.extensions.sys_operation.sandbox.JiuwenBoxSandboxProfile;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * End-to-end regression for a provider recreate that crosses a gateway release.
 *
 * <p>The first request creates sandbox A. The second request hits 404 on A and starts POST B,
 * which is held on the wire. The release then deletes A and detaches the provider. When B returns,
 * the publication hook must reject it, delete B best effort, and fail that request rather than
 * publishing/reusing B. A later request must create and use a fresh C.</p>
 */
class JiuwenBoxGatewayReleaseRaceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ISOLATION_KEY = "release-recreate";
    private static final String COMPENSATION_LAUNCHER = "jiuwenbox-compensation-launcher";

    private HttpServer server;
    private ThreadPoolExecutor serverExecutor;
    private final ThreadPoolExecutor callerExecutor = newCallerExecutor();
    private final MockJiuwenBoxState state = new MockJiuwenBoxState();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
        callerExecutor.shutdownNow();
        SandboxRegistry.unregisterLauncher(COMPENSATION_LAUNCHER);
        SandboxRegistry.registerLauncher("pre_deploy", PreDeploymentLauncher.class);
        HoldingNullPreDeployLauncher.reset();
        CompensationLauncher.reset();
    }

    @Test
    void freshRequestAfterReleaseBuildsCWhileHeldOldCreateIsStillInFlight() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), first.code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        state.failExecOnA.set(true);
        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitSecondCreateEntered(5, TimeUnit.SECONDS),
                "the crossing request must be blocked in POST B");

        // Release returns success before POST B produces a result: A is deleted and the released
        // generation must never own a sandbox again.
        GatewayResponse release = gateway.releaseSandbox(ISOLATION_KEY, "delete").join();
        assertEquals(Boolean.TRUE, release.data(),
                "release must succeed while the old generation's POST B is still in flight");
        assertTrue(state.deletedSandboxIds.contains("A"), "release must delete the known generation A");

        // A genuinely fresh request (the release detached every cached provider) must be able to
        // build the next generation C without waiting for the held B of the released generation.
        CompletableFuture<GatewayResponse> fresh = gateway.handleRequest(config, shellRequest());
        GatewayResponse freshResponse;
        try {
            freshResponse = fresh.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new AssertionError("a fresh request after release must create and use C while the "
                    + "released generation's POST B is still held, but it did not finish: "
                    + "creates=" + state.createCalls.get() + ", stored="
                    + store.get(ISOLATION_KEY).map(SandboxRecord::getSandboxId).orElse("<none>")
                    + ", exec=" + state.execSandboxIds, timeout);
        } finally {
            // Always unblock the held create so a failing run cannot leak the mock thread.
            state.releaseSecondCreate();
        }
        assertEquals(StatusCode.SUCCESS.getCode(), freshResponse.code(),
                "the fresh generation must succeed: " + freshResponse.data());
        assertTrue(freshResponse.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) freshResponse.data()).getCode());
        assertEquals("C", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the fresh request must publish C while the released generation's B is still held");
        assertEquals("C", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "the fresh request must execute against C");

        GatewayResponse crossingResponse = crossing.get(10, TimeUnit.SECONDS);
        assertTrue(crossingResponse.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) crossingResponse.data()).getCode(),
                "the released generation's B result must be rejected");
        assertTrue(String.valueOf(((ExecuteCmdResult) crossingResponse.data()).getMessage())
                        .contains("released"),
                "the failure must identify the rejected publication: "
                        + ((ExecuteCmdResult) crossingResponse.data()).getMessage());
        assertTrue(state.deletedSandboxIds.contains("B"),
                "the rejected physical sandbox B must be deleted best effort");
        assertFalse(state.deletedSandboxIds.contains("C"),
                "B's compensation must never delete the fresh generation C");
        assertFalse(state.execSandboxIds.contains("B"), "B must never execute");
        assertEquals("C", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "rejecting B must not overwrite C");
        assertEquals("C", store.get(ISOLATION_KEY).orElseThrow()
                .getMetadata().get("_ojw_provider_published_sandbox_id"),
                "rejecting B must not overwrite C's authoritative publication metadata");
        assertEquals(3, state.createCalls.get(), "A, B and C are the only physical creates");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), next.code());
        assertEquals("C", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "a later request must keep using C after B was rejected");
        assertEquals(3, state.createCalls.get(),
                "the rejected B must not force another generation after C was published");
    }

    @Test
    void recreateCrossingReleaseIsRejectedAndNextRequestUsesFreshGeneration() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), first.code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertTrue(state.execSandboxIds.contains("A"));

        state.failExecOnA.set(true);
        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitSecondCreateEntered(5, TimeUnit.SECONDS),
                "the second request must reach POST B after A returns 404");

        GatewayResponse release = gateway.releaseSandbox(ISOLATION_KEY, "delete").join();
        assertEquals(Boolean.TRUE, release.data());
        assertTrue(state.deletedSandboxIds.contains("A"), "release must delete the known generation A");

        state.releaseSecondCreate();
        GatewayResponse crossingResponse = crossing.get(10, TimeUnit.SECONDS);
        assertTrue(crossingResponse.data() instanceof ExecuteCmdResult,
                "the crossing request must return an explicit command result, not hang: " + crossingResponse.data());
        ExecuteCmdResult crossingResult = (ExecuteCmdResult) crossingResponse.data();
        assertNotEquals(StatusCode.SUCCESS.getCode(), crossingResult.getCode(),
                "the crossing request must expose an explicit failure instead of adopting B; message="
                        + crossingResult.getMessage() + ", deleted=" + state.deletedSandboxIds
                        + ", exec=" + state.execSandboxIds + ", creates=" + state.createCalls.get()
                        + ", stored=" + store.get(ISOLATION_KEY).map(SandboxRecord::getSandboxId).orElse("<none>"));
        assertTrue(String.valueOf(crossingResult.getMessage()).contains("released"),
                "the failure must identify the rejected publication: " + crossingResult.getMessage());

        assertTrue(state.deletedSandboxIds.contains("B"),
                "the rejected physical sandbox B must be deleted best effort");
        assertTrue(store.get(ISOLATION_KEY).isEmpty(),
                "the rejected generation must not be written back to the store");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), next.code());
        assertEquals("C", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertTrue(state.execSandboxIds.contains("C"), "the next request must execute against C");
        assertFalse(state.execSandboxIds.contains("B"), "B must never become reusable");
        assertEquals(3, state.createCalls.get());
    }

    @Test
    void releaseInCompletionWindowDeletesPublishedBAndRebuildsAfterwards() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        state.failExecOnA.set(true);
        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitSecondCreateEntered(5, TimeUnit.SECONDS),
                "the recreate must be blocked in POST B");
        CompletableFuture<String> inFlight = requireInFlightFuture();
        AtomicReference<Throwable> releaseFailure = new AtomicReference<>();
        // Runs in the leader thread after complete(B) but before acquire returns. The hook must
        // already have advanced the provider state to B so release can find and delete B.
        inFlight.whenComplete((publishedId, error) -> {
            try {
                GatewayResponse release = gateway.releaseSandbox(ISOLATION_KEY, "delete").join();
                if (!Boolean.TRUE.equals(release.data())) {
                    throw new AssertionError("release failed: " + release.message());
                }
            } catch (Throwable failure) {
                releaseFailure.set(failure);
            }
        });

        state.releaseSecondCreate();
        GatewayResponse crossingResponse = crossing.get(10, TimeUnit.SECONDS);
        assertNull(releaseFailure.get(), () -> "release in completion window failed: " + releaseFailure.get());
        assertTrue(state.deletedSandboxIds.contains("B"),
                "release after complete(B) must find the hook-published B and delete it");
        assertTrue(crossingResponse.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) crossingResponse.data()).getCode(),
                "the old request must not succeed against B");
        assertFalse(state.execSandboxIds.contains("B"), "the released B must never execute");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertTrue(next.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) next.data()).getCode());
        assertEquals("D", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "a later request must build a legitimate new generation instead of reusing B");
        assertTrue(state.execSandboxIds.contains("D"));
        assertFalse(state.deletedSandboxIds.contains("D"));
    }

    @Test
    void shellSyncAfterCodePublishesNewGenerationMustNotWriteBackOldId() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        state.doNotHoldSecondCreate();
        state.failCodeOnA.set(true);
        state.holdShellExecOnA.set(true);
        CompletableFuture<GatewayResponse> shell = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitShellExecEntered(5, TimeUnit.SECONDS),
                "the shell operation must still be executing against A");

        GatewayResponse code = gateway.handleRequest(config, codeRequest()).join();
        assertTrue(code.data() instanceof ExecuteCodeResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) code.data()).getCode(),
                "code should recover from the stale A by publishing B: " + code.data());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the code publication is the authoritative new generation");

        state.releaseShellExec();
        GatewayResponse shellResponse = shell.get(10, TimeUnit.SECONDS);
        assertTrue(shellResponse.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) shellResponse.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the late shell sync/callback must not overwrite code's B with A");
        assertFalse(state.deletedSandboxIds.contains("B"), "B must still exist before the release");

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ISOLATION_KEY, "delete").join().data());
        assertTrue(state.deletedSandboxIds.contains("B"), "release must delete the authoritative B");
        assertTrue(store.get(ISOLATION_KEY).isEmpty());
    }

    @Test
    void lateNullPreDeployEndpointAdoptsPublishedProviderSandbox() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.firstCreateId = "B";
        SandboxRegistry.registerLauncher("pre_deploy", HoldingNullPreDeployLauncher.class);
        HoldingNullPreDeployLauncher.reset();
        HoldingNullPreDeployLauncher.holdFirstLaunch();

        // This endpoint resolves its pre_deploy launch with a null id after the provider request
        // below has already published a real sandbox B.
        CompletableFuture<SandboxEndpoint> lateEndpoint = CompletableFuture.supplyAsync(
                        () -> gateway.getEndpoint(config, ISOLATION_KEY), callerExecutor)
                .thenCompose(future -> future);
        assertTrue(HoldingNullPreDeployLauncher.awaitFirstLaunch(5, TimeUnit.SECONDS));

        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), first.code());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        HoldingNullPreDeployLauncher.releaseFirstLaunch();
        SandboxEndpoint late = lateEndpoint.get(10, TimeUnit.SECONDS);

        assertEquals("B", late.sandboxId(), "the late null pre_deploy result must adopt the published B");
        SandboxRecord record = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("B", record.getSandboxId(), "the null placeholder must not overwrite record B");
        assertEquals("B", record.getMetadata().get("_ojw_provider_published_sandbox_id"),
                "the provider publication metadata must survive the late endpoint");

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ISOLATION_KEY, "delete").join().data());
        assertTrue(state.deletedSandboxIds.contains("B"), "release must delete the adopted B");
    }

    @Test
    void delayedOldProviderResolutionCannotRollBackPublishedB() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        state.doNotHoldSecondCreate();
        state.failExecOnA.set(true);
        GatewayResponse rebuilt = gateway.handleRequest(config, shellRequest()).join();
        assertTrue(rebuilt.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) rebuilt.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        Object provider = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        Field stateField = provider.getClass().getDeclaredField("state");
        stateField.setAccessible(true);
        Object providerState = stateField.get(provider);
        Field localId = providerState.getClass().getDeclaredField("sandboxId");
        localId.setAccessible(true);
        localId.set(providerState, "A");

        Method sharedScopeKey = providerState.getClass().getDeclaredMethod("sharedScopeKey");
        sharedScopeKey.setAccessible(true);
        String sharedKey = (String) sharedScopeKey.invoke(providerState);
        Method sandboxScope = providerState.getClass().getDeclaredMethod("sandboxScope", String.class);
        sandboxScope.setAccessible(true);
        Object scope = sandboxScope.invoke(providerState, sharedKey);
        Method adopt = providerState.getClass().getDeclaredMethod(
                "adoptSharedSandboxResolution", scope.getClass(), String.class, String.class);
        adopt.setAccessible(true);
        adopt.invoke(providerState, scope, sharedKey, "A");

        assertEquals("B", localId.get(providerState),
                "a delayed old resolution A must adopt the already published B");
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ISOLATION_KEY, "delete").join().data());
        assertTrue(state.deletedSandboxIds.contains("B"),
                "release must delete the authoritative B even with a delayed old local resolution");
    }

    @Test
    void publicDeleteFailureRetainsLifecycleProviderForPhysicalRetry() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        SandboxRecord record = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("A", record.getSandboxId());

        state.failDeleteOf("A");
        assertThrows(CompletionException.class, () -> gateway.deleteSandbox(record).join());
        assertEquals(1, state.deletedSandboxIds.stream().filter("A"::equals).count());

        state.failedDeleteSandboxIds.remove("A");
        gateway.deleteSandbox(record).join();

        assertEquals(2, state.deletedSandboxIds.stream().filter("A"::equals).count(),
                "a failed physical delete must retain the provider for a real retry");
    }

    @Test
    void publicDeleteFailureRestoresStaleShellProviderAfterCodePublishesB() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        SandboxRecord record = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("A", record.getSandboxId());
        // Retained A snapshot: the live record instance is mutated to B by the code publication.
        SandboxRecord retainedA = new SandboxRecord(
                "A", record.getBaseUrl(), SandboxStatus.RUNNING,
                record.getLauncherType(), record.getSandboxType(), record.getContainerConfigHash());
        Object shellProvider = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();

        state.doNotHoldSecondCreate();
        state.failCodeOnA.set(true);
        GatewayResponse code = gateway.handleRequest(config, codeRequest()).join();
        assertTrue(code.data() instanceof ExecuteCodeResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) code.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the code publication must be the authoritative new generation");
        assertEquals("A", ((SandboxLifecycleProvider) shellProvider).getSandboxId(),
                "the shell provider must still own the stale physical A");

        state.failDeleteOf("A");
        long deletesOfABeforeFailure = state.deletedSandboxIds.stream().filter("A"::equals).count();
        assertThrows(CompletionException.class, () -> gateway.deleteSandbox(retainedA).join());
        assertEquals(deletesOfABeforeFailure + 1, state.deletedSandboxIds.stream()
                        .filter("A"::equals).count(),
                "the public DELETE must submit the retained physical A once");

        assertTrue(gatewayMap(gateway, "providerCache").containsValue(shellProvider),
                "a failed A delete must restore the shell provider even though the record snapshot is B");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());

        state.failedDeleteSandboxIds.remove("A");
        // Direct retry with the same retained snapshot: the restored shell provider must perform
        // the second real A DELETE without any provider reacquisition.
        gateway.deleteSandbox(retainedA).join();

        assertEquals(deletesOfABeforeFailure + 2, state.deletedSandboxIds.stream()
                        .filter("A"::equals).count(),
                "the direct retry must issue a second real shell A DELETE and succeed");
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(shellProvider),
                "a successful retry must evict the shell provider");
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the public helper must not rewrite the published record");
    }

    @Test
    void publicDeleteTreatsRemote404AsSuccessAndEvictsProvider() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        SandboxRecord record = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("A", record.getSandboxId());
        Object provider = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();

        state.remoteMissingOnDelete("A");
        gateway.deleteSandbox(record).join();

        assertTrue(state.deletedSandboxIds.contains("A"), "the physical DELETE must be issued");
        assertTrue(store.get(ISOLATION_KEY).isPresent(),
                "the public helper must not remove the managed record itself");
        Object rebuilt = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        assertNotSame(provider, rebuilt,
                "a remote 404 is a successful delete and must evict the provider that owned A");
        assertEquals("A", ((SandboxLifecycleProvider) rebuilt).getSandboxId());
    }

    @Test
    void publicDeleteOfBKeepsShellProviderAndAllowsFreshCWithoutOwnershipRejection() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        Object oldShell = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();

        state.doNotHoldSecondCreate();
        state.failCodeOnA.set(true);
        GatewayResponse code = gateway.handleRequest(config, codeRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) code.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        Object oldCode = gateway.getOrCreateProvider(config, ISOLATION_KEY, "code").join();

        SandboxRecord publishedB = store.get(ISOLATION_KEY).orElseThrow();
        gateway.deleteSandbox(publishedB).join();

        assertTrue(state.deletedSandboxIds.contains("B"));
        assertSame(oldShell, gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join(),
                "the public physical delete must remove only the local B provider");
        Object newCode = gateway.getOrCreateProvider(config, ISOLATION_KEY, "code").join();
        assertNotSame(oldCode, newCode, "the local B provider must be evicted by the public delete");

        // The shell provider still holds A locally. Its rebuild to C is a legitimate new
        // publication and must not be rejected merely because A differs from the record's old B.
        state.failCodeOnA.set(false);
        state.failExecOnA.set(true);
        GatewayResponse rebuilt = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), rebuilt.code());
        assertEquals("C", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the shell recreate C must become the published record: " + rebuilt.data());
        assertEquals("C", state.execSandboxIds.get(state.execSandboxIds.size() - 1));
        assertFalse(state.deletedSandboxIds.contains("C"),
                "a legitimate C publication must not be compensation-deleted");
        assertEquals(3, state.createCalls.get());
    }

    @Test
    void lazyProviderPostCrossingTtlIsRejectedAndCompensated() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.holdFirstCreate();
        state.doNotHoldSecondCreate();

        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitFirstCreateEntered(5, TimeUnit.SECONDS),
                "the first provider POST must be in flight");
        SandboxRecord placeholder = store.get(ISOLATION_KEY).orElseThrow();
        assertNull(placeholder.getSandboxId(), "the pre-deploy placeholder must not have a physical id");

        placeholder.setLastUsedTs(0);
        store.set(ISOLATION_KEY, placeholder);
        config.getLauncherConfig().setIdleTtlSeconds(1);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0, config).join();

        assertTrue(store.get(ISOLATION_KEY).isEmpty(), "TTL must remove the placeholder record");
        assertTrue(state.deletedSandboxIds.isEmpty(), "a placeholder-only claim has no physical DELETE");

        state.releaseFirstCreate();
        GatewayResponse crossingResponse = crossing.get(10, TimeUnit.SECONDS);
        assertTrue(crossingResponse.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) crossingResponse.data()).getCode(),
                "a provider sandbox published after its placeholder was evicted must be rejected: "
                        + crossingResponse.data());
        assertTrue(state.deletedSandboxIds.contains("A"),
                "the rejected physical sandbox A must be deleted best effort");
        assertTrue(store.get(ISOLATION_KEY).isEmpty(), "the rejected generation must not be republished");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), next.code());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                () -> "next response=" + next.data() + ", exec=" + state.execSandboxIds
                        + ", creates=" + state.createCalls.get() + ", deleted=" + state.deletedSandboxIds);
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "the next request must execute on a fresh sandbox, never the evicted A");
        assertFalse(state.execSandboxIds.contains("A"), "A must not stay reusable");
    }

    @Test
    void lazyProviderPostCompensationFailureStillDoesNotPublishOrReuse() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.holdFirstCreate();
        state.doNotHoldSecondCreate();
        state.failDeleteOf("A");

        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitFirstCreateEntered(5, TimeUnit.SECONDS));
        SandboxRecord placeholder = store.get(ISOLATION_KEY).orElseThrow();
        placeholder.setLastUsedTs(0);
        store.set(ISOLATION_KEY, placeholder);
        config.getLauncherConfig().setIdleTtlSeconds(1);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0, config).join();

        state.releaseFirstCreate();
        GatewayResponse crossingResponse = crossing.get(10, TimeUnit.SECONDS);
        assertTrue(crossingResponse.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) crossingResponse.data()).getCode());
        assertTrue(state.deletedSandboxIds.contains("A"),
                "compensation DELETE must actually be attempted even though the server fails it");
        assertTrue(store.get(ISOLATION_KEY).isEmpty(),
                "a failed compensation must not be rewritten as a published/usable sandbox");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), next.code());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1));
        assertFalse(state.execSandboxIds.contains("A"), "the failed compensation must not make A reusable");
    }

    @Test
    void multiProviderTtlRemovesAllOpTypesAndNextCreateUsesFreshRecord() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        Object oldShell = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();

        state.doNotHoldSecondCreate();
        state.failCodeOnA.set(true);
        GatewayResponse code = gateway.handleRequest(config, codeRequest()).join();
        assertTrue(code.data() instanceof ExecuteCodeResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) code.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        Object oldCode = gateway.getOrCreateProvider(config, ISOLATION_KEY, "code").join();
        int deletesBeforeTtl = state.deletedSandboxIds.size();

        SandboxRecord expired = store.get(ISOLATION_KEY).orElseThrow();
        expired.setLastUsedTs(0);
        store.set(ISOLATION_KEY, expired);
        config.getLauncherConfig().setIdleTtlSeconds(1);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0, config).join();

        assertTrue(store.get(ISOLATION_KEY).isEmpty());
        assertEquals(List.of("B"), state.deletedSandboxIds.subList(deletesBeforeTtl, state.deletedSandboxIds.size()),
                "TTL must delete only the authoritative physical B, never the stale shell id A");

        Object newShell = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), next.code());
        Object newCode = gateway.getOrCreateProvider(config, ISOLATION_KEY, "code").join();
        assertNotSame(oldShell, newShell, "TTL must detach the shell provider even when it held the stale id A");
        assertNotSame(oldCode, newCode, "TTL must detach the code provider that published B");
        assertTrue(state.createCalls.get() >= 3, "the next acquisition must create a new sandbox");
        assertEquals("C", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("C", state.execSandboxIds.get(state.execSandboxIds.size() - 1));
    }

    @Test
    void nonEmptyPreDeployPinDoesNotOverridePublishedProviderSandbox() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.firstCreateId = "B";
        SandboxRegistry.registerLauncher("pre_deploy", HoldingNullPreDeployLauncher.class);
        HoldingNullPreDeployLauncher.reset();
        HoldingNullPreDeployLauncher.resultSandboxId("pinned-A");
        HoldingNullPreDeployLauncher.holdFirstLaunch();

        CompletableFuture<SandboxEndpoint> lateEndpoint = CompletableFuture.supplyAsync(
                        () -> gateway.getEndpoint(config, ISOLATION_KEY), callerExecutor)
                .thenCompose(future -> future);
        assertTrue(HoldingNullPreDeployLauncher.awaitFirstLaunch(5, TimeUnit.SECONDS));

        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), first.code());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow()
                .getMetadata().get("_ojw_provider_published_sandbox_id"));

        HoldingNullPreDeployLauncher.releaseFirstLaunch();
        SandboxEndpoint late = lateEndpoint.get(10, TimeUnit.SECONDS);

        assertEquals("B", late.sandboxId(),
                "a late non-empty pre-deploy pin A must adopt the authoritative provider id B");
        SandboxRecord record = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("B", record.getSandboxId());
        assertEquals("B", record.getMetadata().get("_ojw_provider_published_sandbox_id"));

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ISOLATION_KEY, "delete").join().data());
        assertEquals(List.of("B"), state.deletedSandboxIds,
                "release must delete only the authoritative B, never the stale pre-deploy pin A");
    }

    @Test
    void pausedReleaseRejectsCrossingProviderPostAndKeepsOldGeneration() throws Exception {
        server = startServer();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest()).join().code());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());

        state.failExecOnA.set(true);
        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitSecondCreateEntered(5, TimeUnit.SECONDS));

        GatewayResponse paused = gateway.releaseSandbox(ISOLATION_KEY, "pause").join();
        assertEquals(Boolean.TRUE, paused.data());
        state.releaseSecondCreate();

        GatewayResponse crossingResponse = crossing.get(10, TimeUnit.SECONDS);
        assertTrue(crossingResponse.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) crossingResponse.data()).getCode(),
                "a POST crossing a pause must not republish its provider: " + crossingResponse.data());
        assertTrue(state.deletedSandboxIds.contains("B"),
                "the rejected physical B must be deleted best effort");
        SandboxRecord pausedRecord = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("A", pausedRecord.getSandboxId());
        assertEquals(SandboxStatus.PAUSED, pausedRecord.getStatus());
        assertEquals("A", pausedRecord.getMetadata().get("_ojw_provider_published_sandbox_id"));
        assertFalse(state.deletedSandboxIds.contains("A"), "pause must not delete the original A");

        state.failExecOnA.set(false);
        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), next.code());
        assertEquals("A", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "a normal request after pause must resume the restored generation A");
        assertFalse(state.execSandboxIds.contains("B"));
    }

    @Test
    void providerPublicationStoreFailureCompensatesAndDoesNotResurrectA() throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        store.failNextProviderPublication();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.doNotHoldSecondCreate();

        GatewayResponse failed = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(failed.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) failed.data()).getCode(),
                "the real store publication failure must fail the request");
        assertEquals(List.of("A"), state.deletedSandboxIds,
                "a store.set failure must issue exactly one compensating DELETE for A");
        assertNotEquals("A", store.get(ISOLATION_KEY).map(SandboxRecord::getSandboxId).orElse(null),
                "the failed store write must not publish A");

        Object provider = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        Field stateField = provider.getClass().getDeclaredField("state");
        stateField.setAccessible(true);
        Object providerState = stateField.get(provider);
        Field localId = providerState.getClass().getDeclaredField("sandboxId");
        localId.setAccessible(true);
        assertNull(localId.get(providerState), "the failed publication must undo tentative local A");
        Field resolved = providerState.getClass().getDeclaredField("isSandboxIdResolved");
        resolved.setAccessible(true);
        assertFalse(resolved.getBoolean(providerState));
        Field scopeField = providerState.getClass().getDeclaredField("providerScope");
        scopeField.setAccessible(true);
        Optional<?> providerScope = (Optional<?>) scopeField.get(providerState);
        SandboxLifecycleProvider.ProviderScope scope =
                (SandboxLifecycleProvider.ProviderScope) providerScope.orElseThrow();
        assertFalse(scope.sharedSandboxIds().containsValue("A"),
                "the failed publication must undo tentative shared-cache A");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertTrue(next.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) next.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "the next request must create B rather than resurrect A through a stale callback");
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1));
        assertFalse(state.execSandboxIds.contains("A"), "discarded A must never execute");
        assertEquals(List.of("A"), state.deletedSandboxIds,
                "the fresh publication must not compensate B or delete A twice");
        assertEquals(2, state.createCalls.get());
    }

    @Test
    void commitThenThrowKeepsAuthoritativeBWithoutCompensation() throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        store.failNextProviderPublicationAfterCommit();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.firstCreateId = "B";
        state.doNotHoldSecondCreate();

        GatewayResponse publication = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(publication.data() instanceof ExecuteCmdResult);
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                "an exact readback of the committed write must keep B authoritative");
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow()
                .getMetadata().get("_ojw_provider_published_sandbox_id"));
        assertFalse(state.deletedSandboxIds.contains("B"),
                "a store that committed B before throwing must not cause physical compensation");

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();
        assertTrue(next.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) next.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "the next request must reuse the authoritative B");
        assertEquals(1, state.createCalls.get(),
                "commit-then-throw must not strand B and force a duplicate physical create");
        assertFalse(state.deletedSandboxIds.contains("B"));
    }

    @Test
    void blankEndpointCommitThenThrowUsesResidentRecordTarget() throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = fallbackConfig(baseUrl());
        store.set(ISOLATION_KEY, new SandboxRecord(null, "", SandboxStatus.RUNNING,
                "pre_deploy", config.getLauncherConfig().getSandboxType(), "hash"));
        store.failNextProviderPublicationAfterCommit();
        state.firstCreateId = "B";
        state.doNotHoldSecondCreate();

        GatewayResponse publication = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(publication.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) publication.data()).getCode(),
                "commit-then-throw must recognize B at the blank URL inherited from the resident record");
        SandboxRecord committed = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("B", committed.getSandboxId());
        assertEquals("", committed.getBaseUrl(),
                "provider fallback A must not replace the resident record's blank publication URL");
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "the original request must run its deferred action and return B");
        assertFalse(state.deletedSandboxIds.contains("B"),
                "a provider-derived A|B readback target must not compensate committed blank|B");
        assertEquals(1, state.createCalls.get());

        GatewayResponse next = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(next.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) next.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1));
        assertEquals(1, state.createCalls.get(), "the committed B must remain resident and reusable");
        assertFalse(state.deletedSandboxIds.contains("B"));
    }

    @Test
    void providerPublicationBehindLauncherCompensationIsRetryableWithoutSecondDelete() throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        SandboxRegistry.registerLauncher(COMPENSATION_LAUNCHER, CompensationLauncher.class);
        CompensationLauncher.reset();
        config.getLauncherConfig().setLauncherType(COMPENSATION_LAUNCHER);
        store.set(ISOLATION_KEY, new SandboxRecord("A", baseUrl(), SandboxStatus.RUNNING,
                COMPENSATION_LAUNCHER, config.getLauncherConfig().getSandboxType(), "hash"));
        gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        CompensationLauncher.prepare(baseUrl(), "B", new CompletableFuture<>());
        store.failNextProviderPublication();
        CompletableFuture<LaunchedSandbox> failedLauncherPublication =
                gateway.createNewSandbox(ISOLATION_KEY, 0, config);
        assertTrue(CompensationLauncher.awaitDeleteEntered(5, TimeUnit.SECONDS),
                "the launcher failure must own the first held DELETE for B");
        state.firstCreateId = "B";
        state.doNotHoldSecondCreate();
        state.failExecOnA.set(true);
        store.failNextProviderPublicationGenerationRead();

        GatewayResponse rejected;
        try {
            rejected = gateway.handleRequest(config, shellRequest()).join();
            assertTrue(rejected.data() instanceof ExecuteCmdResult);
            assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) rejected.data()).getCode(),
                    "provider publication must reject B while launcher compensation owns its target");
            assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId(),
                    "the rejected provider publication must not install B");
            assertFalse(state.execSandboxIds.contains("B"), "rejected B must never execute");
            assertTrue(state.deletedSandboxIds.isEmpty(),
                    "the provider lane must not issue a second compensating DELETE");
            assertEquals(0, store.providerPublicationGenerationReads(),
                    "the busy fence must reject before copy/renew reaches the throwing witness");
            assertEquals(List.of("B"), CompensationLauncher.deletedSandboxIds);
        } finally {
            CompensationLauncher.completeDelete();
        }
        assertThrows(CompletionException.class, failedLauncherPublication::join);
        store.clearProviderPublicationGenerationReadFailure();

        GatewayResponse retry = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(retry.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) retry.data()).getCode(),
                "once the first DELETE settles, the same provider must be able to retry publication");
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals(2, state.createCalls.get(), "the rejected POST and retry are the only creates");
        assertFalse(state.deletedSandboxIds.contains("B"),
                () -> "neither provider attempt may compensate B; provider deletes=" + state.deletedSandboxIds);
        assertEquals(List.of("B"), CompensationLauncher.deletedSandboxIds,
                "the original launcher compensation remains the only physical DELETE");
    }

    @Test
    void keepDetachedProviderPublicationBehindLauncherCompensationDoesNotDiscardB() throws Exception {
        assertKeepDetachedProviderPublicationDoesNotDiscardB(false);
    }

    @Test
    void compensationFencePrecedesFailingStoreReadForKeepDetachedProvider() throws Exception {
        assertKeepDetachedProviderPublicationDoesNotDiscardB(true);
    }

    private void assertKeepDetachedProviderPublicationDoesNotDiscardB(boolean failProviderRead)
            throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), first.code());
        SandboxRecord resident = store.get(ISOLATION_KEY).orElseThrow();
        assertEquals("A", resident.getSandboxId());
        SandboxRegistry.registerLauncher(COMPENSATION_LAUNCHER, CompensationLauncher.class);
        CompensationLauncher.reset();
        resident.setLauncherType(COMPENSATION_LAUNCHER);
        config.getLauncherConfig().setLauncherType(COMPENSATION_LAUNCHER);
        state.failExecOnA.set(true);
        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitSecondCreateEntered(5, TimeUnit.SECONDS),
                "the stale provider must be held in POST B before keep detaches A");

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ISOLATION_KEY, "keep").join().data());
        assertTrue(store.get(ISOLATION_KEY).isEmpty(),
                "keep must detach the record and provider without a physical DELETE");
        CompensationLauncher.prepare(baseUrl(), "B", new CompletableFuture<>());
        store.failNextProviderPublication();
        CompletableFuture<LaunchedSandbox> failedLauncherPublication =
                gateway.createNewSandbox(ISOLATION_KEY, 0, config);
        assertTrue(CompensationLauncher.awaitDeleteEntered(5, TimeUnit.SECONDS),
                "launcher compensation must own the only DELETE for B");
        if (failProviderRead) {
            store.failNextProviderRead();
        }

        GatewayResponse rejected;
        try {
            state.releaseSecondCreate();
            rejected = crossing.get(10, TimeUnit.SECONDS);
            assertTrue(rejected.data() instanceof ExecuteCmdResult);
            ExecuteCmdResult result = (ExecuteCmdResult) rejected.data();
            assertNotEquals(StatusCode.SUCCESS.getCode(), result.getCode());
            assertTrue(String.valueOf(result.getMessage()).contains("publication commit outcome is unknown"),
                    "the typed busy signal must use the provider's no-discard path: " + result.getMessage());
            if (failProviderRead) {
                assertEquals(0, store.providerReadAttemptsAfterArming(),
                        "the compensation fence must reject before any store.get call");
                store.clearFailedProviderRead();
            }
            assertTrue(store.get(ISOLATION_KEY).isEmpty(),
                    "the rejected stale provider must not publish B after keep detached A");
            assertFalse(state.execSandboxIds.contains("B"), "rejected B must never execute");
            assertTrue(state.deletedSandboxIds.isEmpty(),
                    "launcher compensation already owns B; the provider must not DELETE it again");
            assertEquals(List.of("B"), CompensationLauncher.deletedSandboxIds,
                    "the held launcher compensation must be exactly one physical DELETE");
        } finally {
            state.releaseSecondCreate();
            store.clearFailedProviderRead();
            CompensationLauncher.completeDelete();
        }
        assertThrows(CompletionException.class, failedLauncherPublication::join);
        assertTrue(state.deletedSandboxIds.isEmpty(),
                "settling launcher compensation must not add a provider DELETE");
        assertEquals(List.of("B"), CompensationLauncher.deletedSandboxIds);
    }

    @Test
    void compensationFenceUsesSandboxIdAfterFallbackBaseUrlMutation() throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = fallbackConfig(baseUrl());
        SandboxRegistry.registerLauncher(COMPENSATION_LAUNCHER, CompensationLauncher.class);
        CompensationLauncher.reset();
        store.set(ISOLATION_KEY, new SandboxRecord(null, "", SandboxStatus.RUNNING,
                "pre_deploy", config.getLauncherConfig().getSandboxType(), "hash"));
        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertEquals(StatusCode.SUCCESS.getCode(), first.code());
        SandboxLifecycleProvider cachedProvider = (SandboxLifecycleProvider)
                gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        assertEquals(baseUrl(), cachedProvider.getSandboxBaseUrl(),
                "the first request must warm the cached client through fallback backend A");

        state.failExecOnA.set(true);
        CompletableFuture<GatewayResponse> crossing = gateway.handleRequest(config, shellRequest());
        assertTrue(state.awaitSecondCreateEntered(5, TimeUnit.SECONDS),
                "the warmed cached client on A must hold its POST B on the wire");
        String mutatedFallback = "http://fallback-mutated.invalid";
        config.getLauncherConfig().setBaseUrl(mutatedFallback);
        assertEquals(mutatedFallback, cachedProvider.getSandboxBaseUrl(),
                "the scenario must expose the mutable fallback while the cached client remains on A");
        SandboxRecord resident = store.get(ISOLATION_KEY).orElseThrow();
        resident.setLauncherType(COMPENSATION_LAUNCHER);
        config.getLauncherConfig().setLauncherType(COMPENSATION_LAUNCHER);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ISOLATION_KEY, "keep").join().data());
        assertTrue(store.get(ISOLATION_KEY).isEmpty(),
                "keep must detach the record and provider without a physical DELETE");
        CompensationLauncher.prepare(baseUrl(), "B", new CompletableFuture<>());
        store.failNextProviderPublication();
        CompletableFuture<LaunchedSandbox> failedLauncherPublication =
                gateway.createNewSandbox(ISOLATION_KEY, 0, config);
        assertTrue(CompensationLauncher.awaitDeleteEntered(5, TimeUnit.SECONDS),
                "launcher compensation must hold the A|B DELETE before the cached POST returns");

        try {
            state.releaseSecondCreate();
            GatewayResponse rejected = crossing.get(10, TimeUnit.SECONDS);
            assertTrue(rejected.data() instanceof ExecuteCmdResult);
            assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) rejected.data()).getCode());
            assertTrue(store.get(ISOLATION_KEY).isEmpty(),
                    "the keep-detached provider must not publish B");
            assertFalse(state.execSandboxIds.contains("B"), "rejected B must never execute");
            assertTrue(state.deletedSandboxIds.isEmpty(),
                    "same-ID fencing must reject before store/provider gates and prevent a second DELETE");
            assertEquals(List.of("B"), CompensationLauncher.deletedSandboxIds);
        } finally {
            state.releaseSecondCreate();
            CompensationLauncher.completeDelete();
        }
        assertThrows(CompletionException.class, failedLauncherPublication::join);
        assertTrue(state.deletedSandboxIds.isEmpty(),
                "settling launcher compensation must not add a provider DELETE");

        GatewayResponse retry = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(retry.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) retry.data()).getCode(),
                "a retry must proceed normally after launcher compensation settles");
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1));
        assertEquals(2, state.createCalls.get(), "the warmed A POST and initial A create are the only POSTs");
        assertTrue(state.deletedSandboxIds.isEmpty());
        assertEquals(List.of("B"), CompensationLauncher.deletedSandboxIds,
                "the original launcher compensation remains the only physical DELETE");
    }

    @Test
    void unknownCommitResetsSharedScopeSoCachedSiblingUsesResidentB() throws Exception {
        server = startServer();
        ProviderPublicationFailingStore store = new ProviderPublicationFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(baseUrl());
        state.doNotHoldSecondCreate();
        GatewayResponse first = gateway.handleRequest(config, shellRequest()).join();
        assertTrue(first.data() instanceof ExecuteCmdResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) first.data()).getCode());
        assertEquals("A", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        Object staleShell = gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join();
        Object staleFs = gateway.getOrCreateProvider(config, ISOLATION_KEY, "fs").join();
        Object staleCode = gateway.getOrCreateProvider(config, ISOLATION_KEY, "code").join();
        store.failNextProviderPublicationAfterCommitWithReadbackFailure();
        state.failExecOnA.set(true);

        GatewayResponse publication = gateway.handleRequest(config, shellRequest()).join();

        assertTrue(publication.data() instanceof ExecuteCmdResult);
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) publication.data()).getCode(),
                "an unreadable commit outcome must fail instead of executing retroactively");
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertFalse(state.execSandboxIds.contains("B"), "the failed publication must not run its action");
        assertTrue(state.deletedSandboxIds.isEmpty(), "unknown commit must not compensate B");
        assertEquals(2, state.createCalls.get(), "the setup must really share A before committing B");

        GatewayResponse next = gateway.handleRequest(config, codeRequest()).join();

        assertTrue(next.data() instanceof ExecuteCodeResult);
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) next.data()).getCode());
        assertEquals("B", store.get(ISOLATION_KEY).orElseThrow().getSandboxId());
        assertEquals("B", state.execSandboxIds.get(state.execSandboxIds.size() - 1),
                "the cached code sibling must be rebuilt from resident B, not reuse shared A");
        assertEquals(2, state.createCalls.get(), "no cold-create C may overwrite authoritative B");
        assertTrue(state.deletedSandboxIds.isEmpty(), "recovery must not DELETE B");
        assertNotSame(staleShell, gateway.getOrCreateProvider(config, ISOLATION_KEY, "shell").join());
        assertNotSame(staleFs, gateway.getOrCreateProvider(config, ISOLATION_KEY, "fs").join(),
                "unknown commit must evict every exact-key provider, including the FS sibling");
        assertNotSame(staleCode, gateway.getOrCreateProvider(config, ISOLATION_KEY, "code").join(),
                "the cached code sibling must not survive with its old shared A scope");
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<String> requireInFlightFuture() throws Exception {
        Class<?> support = Class.forName(
                "com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport");
        Field statesField = support.getDeclaredField("SHARED_KEY_STATES");
        statesField.setAccessible(true);
        Map<?, ?> states = (Map<?, ?>) statesField.get(null);
        for (Object keyState : states.values()) {
            Field inFlightField = keyState.getClass().getDeclaredField("inFlight");
            inFlightField.setAccessible(true);
            Object value = inFlightField.get(keyState);
            if (value instanceof CompletableFuture<?> future && !future.isDone()) {
                return (CompletableFuture<String>) future;
            }
        }
        return null;
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static SandboxGatewayConfig fallbackConfig(String baseUrl) {
        PreDeployLauncherConfig launcherConfig = new PreDeployLauncherConfig(baseUrl);
        launcherConfig.setSandboxType("jiuwenbox");
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .gatewayUrl(baseUrl)
                .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> gatewayMap(SandboxGateway gateway, String fieldName) throws Exception {
        Field field = SandboxGateway.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Field storeField = SandboxGateway.class.getDeclaredField("store");
        storeField.setAccessible(true);
        Object store = storeField.get(gateway);
        synchronized (store) {
            return new LinkedHashMap<>((Map<?, ?>) field.get(gateway));
        }
    }

    private static GatewayInvokeRequest shellRequest() {
        return GatewayInvokeRequest.builder()
                .opType("shell")
                .method("executeCmd")
                .params(Map.of("command", "echo release-race"))
                .isolationKey(ISOLATION_KEY)
                .build();
    }

    private static GatewayInvokeRequest codeRequest() {
        return GatewayInvokeRequest.builder()
                .opType("code")
                .method("executeCode")
                .params(Map.of("code", "print('release-race')", "language", "python"))
                .isolationKey(ISOLATION_KEY)
                .build();
    }

    private HttpServer startServer() throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", state::handle);
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "jiuwenbox-release-race-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        serverExecutor = new ThreadPoolExecutor(
                8, 8, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), threadFactory);
        serverExecutor.allowCoreThreadTimeOut(true);
        httpServer.setExecutor(serverExecutor);
        httpServer.start();
        return httpServer;
    }

    private static ThreadPoolExecutor newCallerExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "jiuwenbox-race-caller-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), threadFactory);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /** Pre-deploy launcher that resolves a null id and can hold its first launch. */
    public static final class HoldingNullPreDeployLauncher extends SandboxLauncher {
        private static volatile CountDownLatch firstLaunch;
        private static volatile CountDownLatch firstLaunchRelease;
        private static volatile boolean holdFirst;
        private static volatile String resultSandboxId;

        static void reset() {
            firstLaunch = new CountDownLatch(1);
            firstLaunchRelease = new CountDownLatch(1);
            holdFirst = false;
            resultSandboxId = null;
        }

        static void resultSandboxId(String sandboxId) {
            resultSandboxId = sandboxId;
        }

        static void holdFirstLaunch() {
            holdFirst = true;
        }

        static boolean awaitFirstLaunch(long timeout, TimeUnit unit) throws InterruptedException {
            return firstLaunch.await(timeout, unit);
        }

        static void releaseFirstLaunch() {
            firstLaunchRelease.countDown();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            String baseUrl = config.getBaseUrl() != null && !config.getBaseUrl().isBlank()
                    ? config.getBaseUrl()
                    : config.getGatewayUrl();
            if (holdFirst) {
                holdFirst = false;
                String heldResultId = resultSandboxId;
                firstLaunch.countDown();
                try {
                    if (!firstLaunchRelease.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("held pre_deploy launch was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("held pre_deploy launch interrupted", exception);
                }
                return CompletableFuture.completedFuture(new LaunchedSandbox(baseUrl, heldResultId));
            }
            return CompletableFuture.completedFuture(new LaunchedSandbox(baseUrl));
        }
    }

    /** Launcher that owns a held physical compensation DELETE for a provider target. */
    public static final class CompensationLauncher extends SandboxLauncher {
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static volatile String baseUrl;
        private static volatile String launchId;
        private static volatile CompletableFuture<Void> deleteWire;
        private static volatile CountDownLatch deleteEntered;

        static void reset() {
            deletedSandboxIds.clear();
            baseUrl = null;
            launchId = null;
            deleteWire = null;
            deleteEntered = new CountDownLatch(1);
        }

        static void prepare(String endpoint, String sandboxId, CompletableFuture<Void> deletion) {
            baseUrl = endpoint;
            launchId = sandboxId;
            deleteWire = deletion;
        }

        static boolean awaitDeleteEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return deleteEntered.await(timeout, unit);
        }

        static void completeDelete() {
            CompletableFuture<Void> deletion = deleteWire;
            if (deletion != null) {
                deletion.complete(null);
            }
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox(baseUrl, launchId));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            deleteEntered.countDown();
            CompletableFuture<Void> deletion = deleteWire;
            return deletion == null ? CompletableFuture.completedFuture(null) : deletion;
        }
    }

    /** Real gateway store whose next non-null physical publication fails at a configured commit point. */
    private static final class ProviderPublicationFailingStore extends AbstractSandboxStore {
        private final InMemorySandboxStore delegate = new InMemorySandboxStore();
        private boolean failNextProviderPublication;
        private boolean commitBeforeThrow;
        private boolean failReadbackAfterCommit;
        private boolean failNextGet;
        private boolean failNextGenerationRead;
        private int providerReadAttemptsAfterArming;
        private int generationReadsAfterArming;

        void failNextProviderPublication() {
            failNextProviderPublication = true;
        }

        void failNextProviderPublicationAfterCommit() {
            failNextProviderPublication = true;
            commitBeforeThrow = true;
        }

        void failNextProviderPublicationAfterCommitWithReadbackFailure() {
            failNextProviderPublicationAfterCommit();
            failReadbackAfterCommit = true;
        }

        void failNextProviderPublicationGenerationRead() {
            failNextGenerationRead = true;
            generationReadsAfterArming = 0;
        }

        int providerPublicationGenerationReads() {
            return generationReadsAfterArming;
        }

        void failNextProviderRead() {
            failNextGet = true;
            providerReadAttemptsAfterArming = 0;
        }

        int providerReadAttemptsAfterArming() {
            return providerReadAttemptsAfterArming;
        }

        void clearFailedProviderRead() {
            failNextGet = false;
        }

        void clearProviderPublicationGenerationReadFailure() {
            failNextGenerationRead = false;
        }

        @Override
        synchronized Optional<Object> generationIdentity(SandboxRecord record) {
            if (failNextGenerationRead) {
                failNextGenerationRead = false;
                generationReadsAfterArming++;
                throw new IllegalStateException("provider publication generation witness failed");
            }
            return super.generationIdentity(record);
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            if (failNextGet) {
                providerReadAttemptsAfterArming++;
                failNextGet = false;
                throw new IllegalStateException("provider publication readback failed");
            }
            return delegate.get(key);
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            if (failNextProviderPublication && record.getSandboxId() != null) {
                failNextProviderPublication = false;
                if (commitBeforeThrow) {
                    delegate.set(key, record);
                    failNextGet = failReadbackAfterCommit;
                }
                commitBeforeThrow = false;
                failReadbackAfterCommit = false;
                throw new IllegalStateException("provider publication store write failed");
            }
            delegate.set(key, record);
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return delegate.hdel(key);
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            return delegate.flushdb();
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return delegate.evictExpired(idleTtlSeconds, now);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            return delegate.evictExpired(idleTtlSeconds, now, mayEvict);
        }
    }

    private static final class MockJiuwenBoxState {

        private final AtomicInteger createCalls = new AtomicInteger();
        private volatile String firstCreateId = "A";
        private final AtomicBoolean failExecOnA = new AtomicBoolean();
        private final AtomicBoolean holdFirstCreate = new AtomicBoolean();
        private final AtomicBoolean holdSecondCreate = new AtomicBoolean(true);
        private final AtomicBoolean failCodeOnA = new AtomicBoolean();
        private final AtomicBoolean holdShellExecOnA = new AtomicBoolean();
        private final List<String> execSandboxIds = new CopyOnWriteArrayList<>();
        private final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private final Set<String> failedDeleteSandboxIds = ConcurrentHashMap.newKeySet();
        private final Set<String> remoteMissingDeleteSandboxIds = ConcurrentHashMap.newKeySet();
        private final CountDownLatch firstCreateEntered = new CountDownLatch(1);
        private final CountDownLatch firstCreateRelease = new CountDownLatch(1);
        private final CountDownLatch secondCreateEntered = new CountDownLatch(1);
        private final CountDownLatch secondCreateRelease = new CountDownLatch(1);
        private final CountDownLatch shellExecEntered = new CountDownLatch(1);
        private final CountDownLatch shellExecRelease = new CountDownLatch(1);

        void holdFirstCreate() {
            holdFirstCreate.set(true);
        }

        boolean awaitFirstCreateEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return firstCreateEntered.await(timeout, unit);
        }

        void releaseFirstCreate() {
            firstCreateRelease.countDown();
        }

        void failDeleteOf(String sandboxId) {
            failedDeleteSandboxIds.add(sandboxId);
        }

        void remoteMissingOnDelete(String sandboxId) {
            remoteMissingDeleteSandboxIds.add(sandboxId);
        }

        boolean awaitSecondCreateEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return secondCreateEntered.await(timeout, unit);
        }

        void releaseSecondCreate() {
            secondCreateRelease.countDown();
        }

        void doNotHoldSecondCreate() {
            holdSecondCreate.set(false);
        }

        boolean awaitShellExecEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return shellExecEntered.await(timeout, unit);
        }

        void releaseShellExec() {
            shellExecRelease.countDown();
        }

        void handle(HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                if ("/api/v1/sandboxes".equals(path) && "POST".equals(exchange.getRequestMethod())) {
                    handleCreate(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && path.endsWith("/exec")) {
                    handleExec(exchange);
                    return;
                }
                if (path.startsWith("/api/v1/sandboxes/") && "DELETE".equals(exchange.getRequestMethod())) {
                    String deletedId = sandboxId(exchange.getRequestURI());
                    deletedSandboxIds.add(deletedId);
                    if (remoteMissingDeleteSandboxIds.contains(deletedId)) {
                        writeJson(exchange, 404, Map.of("error", "sandbox not found"));
                        return;
                    }
                    if (failedDeleteSandboxIds.contains(deletedId)) {
                        writeJson(exchange, 500, Map.of("error", "delete failed"));
                        return;
                    }
                    exchange.sendResponseHeaders(204, -1);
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

        private void handleCreate(HttpExchange exchange) throws IOException {
            int call = createCalls.incrementAndGet();
            if (call == 1 && holdFirstCreate.get()) {
                firstCreateEntered.countDown();
                try {
                    if (!firstCreateRelease.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("first create was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException("first create interrupted", exception);
                }
            }
            if (call == 2 && holdSecondCreate.get()) {
                secondCreateEntered.countDown();
                try {
                    if (!secondCreateRelease.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("second create was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException("second create interrupted", exception);
                }
            }
            String sandboxId = switch (call) {
                case 1 -> firstCreateId;
                case 2 -> "B";
                case 3 -> "C";
                default -> "D";
            };
            writeJson(exchange, 201, Map.of("id", sandboxId));
        }

        private void handleExec(HttpExchange exchange) throws IOException {
            String sandboxId = sandboxId(exchange.getRequestURI());
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean codeRequest = body.contains("python");
            execSandboxIds.add(sandboxId);
            if ("A".equals(sandboxId) && failExecOnA.get()) {
                writeJson(exchange, 404, Map.of("error", "Sandbox 'A' not found"));
                return;
            }
            if ("A".equals(sandboxId) && codeRequest && failCodeOnA.get()) {
                writeJson(exchange, 404, Map.of("error", "Sandbox 'A' not found"));
                return;
            }
            if ("A".equals(sandboxId) && !codeRequest && holdShellExecOnA.get()) {
                shellExecEntered.countDown();
                try {
                    if (!shellExecRelease.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("shell exec was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException("shell exec interrupted", exception);
                }
            }
            writeJson(exchange, 200, Map.of("stdout", "ok\n", "stderr", "", "exit_code", 0));
        }

        private static String sandboxId(URI uri) {
            String[] segments = uri.getPath().split("/");
            return segments.length > 4 ? segments[4] : "";
        }

        private static void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}

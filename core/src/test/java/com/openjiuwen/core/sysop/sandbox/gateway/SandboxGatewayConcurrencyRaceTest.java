/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import com.openjiuwen.core.sysop.sandbox.model.SandboxInfo;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPhase;
import com.openjiuwen.extensions.sys_operation.sandbox.JiuwenBoxSandboxProfile;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxShellProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Deterministic latch-gated concurrency and generation-fence tests for {@link SandboxGateway}
 * parallel sandbox creation and release isolation.
 */
class SandboxGatewayConcurrencyRaceTest {

    private static final String BASE_URL = "http://gateway-race.mock:8321";
    private static final String C2_PROVIDER_TYPE = "c2_managed_cleanup";
    private static final String C6_PROVIDER_TYPE = "c6_legacy_constructor";

    @TempDir
    Path tempDir;

    private final ExecutorService executor = new ThreadPoolExecutor(
            12, 12, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64),
            runnable -> {
                Thread thread = new Thread(runnable, "sandbox-gateway-race-test");
                thread.setDaemon(true);
                return thread;
            });

    @AfterEach
    void tearDown() {
        SandboxRegistry.unregisterProvider("g2test", "shell");
        SandboxRegistry.unregisterProvider("g2test", "fs");
        SandboxRegistry.unregisterProvider("blocking_lifecycle", "shell");
        SandboxRegistry.unregisterProvider("legacy_cb_race", "shell");
        SandboxRegistry.unregisterProvider("r2_cb_sync", "shell");
        SandboxRegistry.unregisterProvider("jiuwenbox", "r4fs");
        SandboxRegistry.unregisterProvider("r6_managed_ctor", "shell");
        SandboxRegistry.unregisterProvider(C2_PROVIDER_TYPE, "shell");
        SandboxRegistry.unregisterProvider(C2_PROVIDER_TYPE, "c2n");
        SandboxRegistry.unregisterProvider(C2_PROVIDER_TYPE, "c2o");
        SandboxRegistry.unregisterProvider(C6_PROVIDER_TYPE, "shell");
        SandboxRegistry.unregisterLauncher("status_race");
        SandboxRegistry.unregisterLauncher("stateful_race");
        SandboxRegistry.unregisterLauncher("failing_cold");
        SandboxRegistry.unregisterLauncher("p1_status_late");
        SandboxRegistry.unregisterLauncher("p1_fail_then_live");
        SandboxRegistry.unregisterLauncher("p1_release_block");
        SandboxRegistry.unregisterLauncher("r1_seq");
        SandboxRegistry.unregisterLauncher("r2_live");
        SandboxRegistry.unregisterLauncher("frozen_pause");
        SandboxRegistry.unregisterLauncher("remediation_blank");
        SandboxGateway.registerBuiltinLaunchers();
        SandboxGateway.registerBuiltinProviders();
        SlowPreDeployLauncher.reset();
        StatefulRaceLauncher.reset();
        StatusRaceLauncher.reset();
        ProviderConstructGateProvider.reset();
        LateStatusRaceLauncher.reset();
        FailThenLiveLauncher.reset();
        BlockingDeleteLauncher.reset();
        BlockingGetterLifecycleProvider.reset();
        LegacyCallbackRaceProvider.reset();
        StaticSequenceLauncher.reset();
        R2LiveLauncher.reset();
        R2CallbackSyncProvider.reset();
        R4TrackingCustomFsProvider.reset();
        R6ManagedCtorPublishProvider.reset();
        C2ManagedProvider.reset();
        C6LegacyConstructorProvider.reset();
        executor.shutdownNow();
    }

    @Test
    void parallelColdCreateAnd404RecreateAcrossKeysRunConcurrently() throws Exception {
        CountDownLatch firstPostEntered = new CountDownLatch(1);
        CountDownLatch secondPostEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstPost = new CountDownLatch(1);
        CountDownLatch firstRecreateEntered = new CountDownLatch(1);
        CountDownLatch secondRecreateEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstRecreate = new CountDownLatch(1);
        AtomicInteger activeColdPosts = new AtomicInteger();
        AtomicInteger maxActiveColdPosts = new AtomicInteger();
        AtomicInteger activeRecreatePosts = new AtomicInteger();
        AtomicInteger maxActiveRecreatePosts = new AtomicInteger();
        AtomicInteger seq = new AtomicInteger();
        Set<String> fail404Once = ConcurrentHashMap.newKeySet();

        HttpClient http = mockHttp(req -> {
            String path = req.uri().getPath();
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(path)) {
                int id = seq.incrementAndGet();
                if (id <= 2) {
                    int active = activeColdPosts.incrementAndGet();
                    maxActiveColdPosts.accumulateAndGet(active, Math::max);
                    try {
                        if (id == 1) {
                            firstPostEntered.countDown();
                            assertTrue(releaseFirstPost.await(5, TimeUnit.SECONDS));
                        } else {
                            secondPostEntered.countDown();
                        }
                    } finally {
                        activeColdPosts.decrementAndGet();
                    }
                } else {
                    int active = activeRecreatePosts.incrementAndGet();
                    maxActiveRecreatePosts.accumulateAndGet(active, Math::max);
                    try {
                        if (id == 3) {
                            firstRecreateEntered.countDown();
                            assertTrue(releaseFirstRecreate.await(5, TimeUnit.SECONDS));
                        } else if (id == 4) {
                            secondRecreateEntered.countDown();
                        }
                    } finally {
                        activeRecreatePosts.decrementAndGet();
                    }
                }
                return mockResp(201, "{\"id\":\"par-" + id + "\"}");
            }
            if ("POST".equals(req.method()) && path.endsWith("/exec")) {
                for (String target : List.of("par-1", "par-2")) {
                    if (path.contains("/" + target + "/") && fail404Once.remove(target)) {
                        return mockResp(404, "{\"detail\":\"Sandbox " + target + " not found\"}");
                    }
                }
                return mockResp(200, "{\"stdout\":\"ok\",\"stderr\":\"\",\"exit_code\":0}");
            }
            return mockResp(204, "");
        });

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(http, Map.of());
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        // Part 1: Gateway parallel cold create across independent keys
        CompletableFuture<GatewayResponse> reqA = gateway.handleRequest(cfg, shellReq("par-key-A"));
        assertTrue(firstPostEntered.await(5, TimeUnit.SECONDS));
        CompletableFuture<GatewayResponse> reqB = gateway.handleRequest(cfg, shellReq("par-key-B"));
        assertTrue(secondPostEntered.await(5, TimeUnit.SECONDS),
                "Key B POST must overlap while Key A POST is blocked");
        releaseFirstPost.countDown();

        assertEquals(StatusCode.SUCCESS.getCode(), reqA.get(5, TimeUnit.SECONDS).code());
        assertEquals(StatusCode.SUCCESS.getCode(), reqB.get(5, TimeUnit.SECONDS).code());
        assertTrue(maxActiveColdPosts.get() >= 2, "Expected overlapping cold POSTs, got " + maxActiveColdPosts.get());
        String idA1 = store.get("par-key-A").orElseThrow().getSandboxId();
        String idB1 = store.get("par-key-B").orElseThrow().getSandboxId();
        assertNotEquals(idA1, idB1);

        // Part 2: Gateway parallel 404 recreate across independent keys
        fail404Once.add(idA1);
        fail404Once.add(idB1);
        CompletableFuture<GatewayResponse> recA = gateway.handleRequest(cfg, shellReq("par-key-A"));
        assertTrue(firstRecreateEntered.await(5, TimeUnit.SECONDS));
        CompletableFuture<GatewayResponse> recB = gateway.handleRequest(cfg, shellReq("par-key-B"));
        assertTrue(secondRecreateEntered.await(5, TimeUnit.SECONDS),
                "Key B 404 recreate POST must overlap while Key A 404 recreate POST is blocked");
        releaseFirstRecreate.countDown();

        assertEquals(StatusCode.SUCCESS.getCode(), recA.get(5, TimeUnit.SECONDS).code());
        assertEquals(StatusCode.SUCCESS.getCode(), recB.get(5, TimeUnit.SECONDS).code());
        assertTrue(maxActiveRecreatePosts.get() >= 2,
                "Expected overlapping 404 recreate POSTs, got " + maxActiveRecreatePosts.get());
        String idA2 = store.get("par-key-A").orElseThrow().getSandboxId();
        String idB2 = store.get("par-key-B").orElseThrow().getSandboxId();
        assertNotEquals(idA1, idA2);
        assertNotEquals(idB1, idB2);
        assertNotEquals(idA2, idB2);

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox("par-key-A", "delete").get(5, TimeUnit.SECONDS).code());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox("par-key-B", "delete").get(5, TimeUnit.SECONDS).code());
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void concurrentProviderMissConvergesToSingleInstanceAndCoalescesSameKeyColdCreate() throws Exception {
        Path preserveFile = tempDir.resolve("init.txt");
        Files.writeString(preserveFile, "ready", StandardCharsets.UTF_8);

        CountDownLatch uploadEntered = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        AtomicBoolean uploadDone = new AtomicBoolean(false);
        AtomicInteger postCount = new AtomicInteger();
        AtomicInteger execBeforeUpload = new AtomicInteger();

        HttpClient http = mockHttp(req -> {
            String path = req.uri().getPath();
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(path)) {
                return mockResp(201, "{\"id\":\"coal-" + postCount.incrementAndGet() + "\"}");
            }
            if ("POST".equals(req.method()) && path.endsWith("/upload")) {
                uploadEntered.countDown();
                assertTrue(releaseUpload.await(5, TimeUnit.SECONDS));
                uploadDone.set(true);
                return mockResp(200, "{\"ok\":true}");
            }
            if ("POST".equals(req.method()) && path.endsWith("/exec")) {
                if (!uploadDone.get()) {
                    execBeforeUpload.incrementAndGet();
                }
                return mockResp(200, "{\"stdout\":\"ok\",\"stderr\":\"\",\"exit_code\":0}");
            }
            return mockResp(204, "");
        });

        Map<String, Object> extra = Map.of("preserve_files_upload", List.of(Map.of(
                "host_path", preserveFile.toString(),
                "sandbox_path", "/work/init.txt",
                "kind", "file")));
        SandboxGatewayConfig cfg = gatewayConfig(http, extra);
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);

        // Concurrent provider cache miss on same (key, opType) must converge to 1 instance
        int missThreads = 6;
        CountDownLatch ready = new CountDownLatch(missThreads);
        CountDownLatch go = new CountDownLatch(1);
        Set<Object> providers = ConcurrentHashMap.newKeySet();
        List<Future<?>> missFutures = new ArrayList<>();
        for (int i = 0; i < missThreads; i++) {
            missFutures.add(executor.submit(() -> {
                ready.countDown();
                assertTrue(go.await(5, TimeUnit.SECONDS));
                providers.add(gateway.getOrCreateProvider(cfg, "miss-key", "shell").get(5, TimeUnit.SECONDS));
                return null;
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        for (Future<?> f : missFutures) {
            f.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, providers.size(), "Concurrent provider misses must converge to a single instance");

        // Concurrent shell + code cold create on same key coalesces to 1 POST and waits for upload
        CompletableFuture<GatewayResponse> shellCall = gateway.handleRequest(cfg, shellReq("miss-key"));
        assertTrue(uploadEntered.await(5, TimeUnit.SECONDS));
        CompletableFuture<GatewayResponse> codeCall = gateway.handleRequest(cfg, codeReq("miss-key"));
        CompletableFuture<GatewayResponse> shellCall2 = gateway.handleRequest(cfg, shellReq("miss-key"));

        assertEquals(0, execBeforeUpload.get());
        releaseUpload.countDown();

        GatewayResponse shellResp = shellCall.get(5, TimeUnit.SECONDS);
        GatewayResponse codeResp = codeCall.get(5, TimeUnit.SECONDS);
        GatewayResponse shellResp2 = shellCall2.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), shellResp.code());
        assertEquals(StatusCode.SUCCESS.getCode(), codeResp.code());
        assertEquals(StatusCode.SUCCESS.getCode(), shellResp2.code());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) shellResp.data()).getCode());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) codeResp.data()).getCode());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) shellResp2.data()).getCode());
        assertEquals(1, postCount.get(), "Concurrent shell+code cold create must issue exactly 1 POST");
        assertEquals(0, execBeforeUpload.get(), "No exec allowed before preserve_files_upload completes");
        assertEquals("coal-1", store.get("miss-key").orElseThrow().getSandboxId());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox("miss-key", "delete").get(5, TimeUnit.SECONDS).code());
    }

    @Test
    void crossReleaseProviderConstructionDiscardsStaleProviderWithoutCachePollution() throws Exception {
        String key = "g2-cross-release";
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRegistry.registerProvider("g2test", "shell", ProviderConstructGateProvider.class);

        CountDownLatch constructEntered = new CountDownLatch(1);
        CountDownLatch releaseConstruct = new CountDownLatch(1);
        ProviderConstructGateProvider.gateFirst(constructEntered, releaseConstruct);

        SandboxGatewayConfig cfg = preDeployConfig("g2test");

        Future<Object> gen1ProviderFuture = executor.submit(
                () -> gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
        assertTrue(constructEntered.await(5, TimeUnit.SECONDS));

        // Release generation 1 while provider #1 is still being constructed
        assertReleaseOk(gateway, key, "delete");
        assertTrue(store.get(key).isEmpty());

        releaseConstruct.countDown();
        Object installedAfterRetry = gen1ProviderFuture.get(5, TimeUnit.SECONDS);
        ProviderConstructGateProvider firstStaleInstance = ProviderConstructGateProvider.FIRST_INSTANCE.get();

        assertNotEquals(firstStaleInstance, installedAfterRetry,
                "[G2] Stale provider constructed across release must be discarded, never installed");
        assertSame(installedAfterRetry, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void providerInstalledAfterReleaseSnapshotCannotJoinDetachedGeneration() throws Exception {
        String key = "b1-install-after-snapshot";
        String originalId = "custom-unrelated-id";
        String nextId = "next-generation-B";
        SandboxRegistry.registerProvider("blocking_lifecycle", "shell", BlockingGetterLifecycleProvider.class);
        SandboxRegistry.registerProvider("g2test", "fs", ProviderConstructGateProvider.class);
        BlockingGetterLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord(originalId, "blocking_lifecycle"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig shellCfg = preDeployConfig("blocking_lifecycle");
        gateway.getOrCreateProvider(shellCfg, key, "shell").get(5, TimeUnit.SECONDS);

        CountDownLatch constructEntered = new CountDownLatch(1);
        CountDownLatch releaseConstruct = new CountDownLatch(1);
        ProviderConstructGateProvider.gateFirst(constructEntered, releaseConstruct);
        SandboxGatewayConfig fsCfg = preDeployConfig("g2test");
        Future<Object> fsProvider = executor.submit(
                () -> gateway.getOrCreateProvider(fsCfg, key, "fs").get(5, TimeUnit.SECONDS));
        assertTrue(constructEntered.await(5, TimeUnit.SECONDS));

        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        BlockingGetterLifecycleProvider.blockNextGetId(getterEntered, releaseGetter);
        CompletableFuture<GatewayResponse> release = CompletableFuture.supplyAsync(
                () -> gateway.releaseSandbox(key, "delete").join(), executor);
        assertTrue(getterEntered.await(5, TimeUnit.SECONDS));
        releaseGetter.countDown();
        assertEquals(StatusCode.SUCCESS.getCode(), release.get(5, TimeUnit.SECONDS).code());
        assertEquals(1, BlockingGetterLifecycleProvider.GET_ID_CALLS.get(),
                "The provider present in the release snapshot must be resolved exactly once");

        store.set(key, runningRecord(nextId, "g2test"));
        releaseConstruct.countDown();
        Object installed = fsProvider.get(5, TimeUnit.SECONDS);
        assertNotSame(ProviderConstructGateProvider.FIRST_INSTANCE.get(), installed,
                "The constructor that lost the snapshot race must be deactivated and retried after detach");
        assertEquals(nextId, store.get(key).orElseThrow().getSandboxId());
        assertSame(installed, gateway.getOrCreateProvider(fsCfg, key, "fs").get(5, TimeUnit.SECONDS));
    }

    @Test
    void slowPreDeployColdCreateNeverOverwritesAuthoritativeSandboxId() throws Exception {
        String key = "sc11-slow-predeploy";
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRegistry.registerLauncher("pre_deploy", SlowPreDeployLauncher.class);

        CountDownLatch firstLaunchEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstLaunch = new CountDownLatch(1);
        SlowPreDeployLauncher.blockFirstLaunch(firstLaunchEntered, releaseFirstLaunch);

        MockJiuwenBox box = new MockJiuwenBox("auth-B-");
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        CompletableFuture<SandboxEndpoint> slowCreate = gateway.getEndpoint(cfg, key);
        assertTrue(firstLaunchEntered.await(5, TimeUnit.SECONDS));

        // Second caller completes cold create + publishes authoritative auth-B-1 into store
        execShellOk(gateway, cfg, key);
        assertEquals("auth-B-1", store.get(key).orElseThrow().getSandboxId());

        // Release slow pre_deploy launch (sandboxId == null): MUST adopt auth-B-1, NEVER overwrite with null
        releaseFirstLaunch.countDown();
        SandboxEndpoint slowResult = slowCreate.get(5, TimeUnit.SECONDS);
        assertEquals("auth-B-1", slowResult.sandboxId());
        assertEquals("auth-B-1", store.get(key).orElseThrow().getSandboxId());
        assertEquals(1, box.postSeq.get());
        assertReleaseOk(gateway, key, "delete");
    }

    @Test
    void multiOpType404RecreateRemainsMonotonicAgainstLateStaleSyncAndCallback() throws Exception {
        String key = "multi-op-monotonic";
        AtomicInteger postSeq = new AtomicInteger();
        AtomicBoolean failSb1OnShell = new AtomicBoolean(false);
        CountDownLatch codeExecEntered = new CountDownLatch(1);
        CountDownLatch releaseCodeExec = new CountDownLatch(1);
        List<String> execPaths = new CopyOnWriteArrayList<>();

        HttpClient http = mockHttp(req -> {
            String path = req.uri().getPath();
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(path)) {
                return mockResp(201, "{\"id\":\"sb-" + postSeq.incrementAndGet() + "\"}");
            }
            if ("POST".equals(req.method()) && path.endsWith("/exec")) {
                execPaths.add(path);
                if (path.contains("/sb-1/")) {
                    if (failSb1OnShell.compareAndSet(true, false)) {
                        return mockResp(404, "{\"detail\":\"Sandbox sb-1 not found\"}");
                    }
                    if (codeExecEntered.getCount() == 1 && postSeq.get() == 1 && execPaths.size() >= 2) {
                        codeExecEntered.countDown();
                        assertTrue(releaseCodeExec.await(5, TimeUnit.SECONDS));
                    }
                }
                return mockResp(200, "{\"stdout\":\"ok\",\"stderr\":\"\",\"exit_code\":0}");
            }
            return mockResp(204, "");
        });

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(http, Map.of());
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        // Prime sb-1 via shell
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS).code());
        assertEquals("sb-1", store.get(key).orElseThrow().getSandboxId());

        // Start code call on sb-1 and pause it in-flight
        CompletableFuture<GatewayResponse> slowCode = gateway.handleRequest(cfg, codeReq(key));
        assertTrue(codeExecEntered.await(5, TimeUnit.SECONDS));

        // Trigger 404 recreate on shell -> advances authoritative ID to sb-2
        failSb1OnShell.set(true);
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS).code());
        assertEquals("sb-2", store.get(key).orElseThrow().getSandboxId());

        // Let slow code finish its sb-1 call -> its post-call sync MUST NOT regress store back to sb-1
        releaseCodeExec.countDown();
        assertEquals(StatusCode.SUCCESS.getCode(), slowCode.get(5, TimeUnit.SECONDS).code());
        assertEquals("sb-2", store.get(key).orElseThrow().getSandboxId(),
                "Late stale opType sync must never regress authoritative sandbox ID");

        // Next code call adopts sb-2 directly without another POST
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(cfg, codeReq(key)).get(5, TimeUnit.SECONDS).code());
        assertTrue(execPaths.get(execPaths.size() - 1).contains("/sb-2/"));
        assertEquals(2, postSeq.get());

        // Public deleteSandbox evicts both resolved (shell/code) and any unresolved sibling opType (fs)
        Object fsBeforeDelete = gateway.getOrCreateProvider(cfg, key, "fs").get(5, TimeUnit.SECONDS);
        SandboxRecord currentRecord = store.get(key).orElseThrow();
        gateway.deleteSandbox(currentRecord).get(5, TimeUnit.SECONDS);
        Object fsAfterDelete = gateway.getOrCreateProvider(cfg, key, "fs").get(5, TimeUnit.SECONDS);
        assertNotEquals(fsBeforeDelete, fsAfterDelete,
                "deleteSandbox must evict unresolved sibling providers when advancing GenerationScope");
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS).code());
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void releasedOldGenerationSlowPostIsRejectedCompensatedAndNeverBlocksNewGeneration() throws Exception {
        String key = "slow-post-vs-release";
        CountDownLatch gen1PostEntered = new CountDownLatch(1);
        CountDownLatch releaseGen1Post = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("sb-gen2-")
                .gatePost(1, "sb-old-orphan", gen1PostEntered, releaseGen1Post);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        CompletableFuture<GatewayResponse> gen1Req = gateway.handleRequest(cfg, shellReq(key));
        assertTrue(gen1PostEntered.await(5, TimeUnit.SECONDS));

        // Release gen 1 while gen 1 POST is still blocked
        assertReleaseOk(gateway, key, "delete");

        // Gen 2 MUST proceed immediately without being blocked by gen 1's slow POST
        execShellOk(gateway, cfg, key);
        assertEquals("sb-gen2-2", store.get(key).orElseThrow().getSandboxId());

        // Unblock gen 1 slow POST -> publish rejected, orphan compensated, gen 2 untouched
        releaseGen1Post.countDown();
        assertShellCmdFailed(gen1Req.get(5, TimeUnit.SECONDS),
                "Old-gen slow POST rejected by generation fence must report shell execution error");
        assertTrue(box.deletedIds.contains("sb-old-orphan"),
                "Rejected old-gen dynamic sandbox must be compensated via DELETE");
        assertFalse(box.deletedIds.contains("sb-gen2-2"));
        assertEquals("sb-gen2-2", store.get(key).orElseThrow().getSandboxId());

        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void storeWriteFailureDistinguishesPreWriteCompensateFromPostWriteUnknown() throws Exception {
        String key = "store-fail-publish";
        FaultStore flakyStore = new FaultStore();
        flakyStore.failBeforeWriteSet.set(true);
        MockJiuwenBox box = new MockJiuwenBox("sb-fail-");

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        // Part 1: Pre-write throw (confirmed not persisted) -> no store pollution, orphan sb-fail-1 compensated
        assertShellCmdFailed(gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS),
                "Store pre-write failure during publish must report shell execution error");
        assertEquals(null, flakyStore.rawSandboxId(key),
                "Failed pre-write store set must not pollute record sandboxId");
        assertEquals(List.of("sb-fail-1"), box.deletedIds,
                "Confirmed uncommitted dynamic sandbox must be compensated via DELETE");

        // Recover store -> succeeds with sb-fail-2, then release cleanly
        flakyStore.failBeforeWriteSet.set(false);
        execShellOk(gateway, cfg, key);
        assertEquals("sb-fail-2", flakyStore.rawSandboxId(key));
        assertReleaseOk(gateway, key, "delete");
        box.deletedIds.clear();

        // Part 2: Post-write throw (record ALREADY persisted in store) -> MUST NOT blind-delete sb-fail-3
        flakyStore.failPostWriteSet.set(true);
        assertShellCmdFailed(gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS));
        assertEquals("sb-fail-3", flakyStore.rawSandboxId(key),
                "Persisted sandboxId must remain in store");
        assertTrue(box.deletedIds.isEmpty(),
                "Post-write store throw must NOT physically delete an already-persisted sandbox");

        // Next call after store recovers reuses persisted sb-fail-3 without creating a duplicate
        flakyStore.failPostWriteSet.set(false);
        execShellOk(gateway, cfg, key);
        assertEquals("sb-fail-3", flakyStore.rawSandboxId(key));
        assertEquals(3, box.postSeq.get());
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of("sb-fail-3"), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void nonRunningCheckStatusRunningDoesNotResurrectRecordRemovedAsStopped() throws Exception {
        String key = "status-race";
        SandboxRegistry.registerLauncher("status_race", StatusRaceLauncher.class);

        CountDownLatch runningCheckEntered = new CountDownLatch(1);
        CountDownLatch releaseRunningCheck = new CountDownLatch(1);
        StatusRaceLauncher.configure(runningCheckEntered, releaseRunningCheck);

        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, new SandboxRecord(
                "old-paused-id", BASE_URL, SandboxStatus.PAUSED, "status_race", "jiuwenbox", "h"));

        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = launcherConfig("status_race", "jiuwenbox");

        // Caller 1 gets slow RUNNING from checkStatus
        CompletableFuture<SandboxEndpoint> slowRunning = gateway.getEndpoint(cfg, key);
        assertTrue(runningCheckEntered.await(5, TimeUnit.SECONDS));

        // Caller 2 gets STOPPED, deletes old-paused-id, advances generation, launches fresh-id-1
        SandboxEndpoint stoppedRebuilt = gateway.getEndpoint(cfg, key).get(5, TimeUnit.SECONDS);
        assertEquals("fresh-id-1", stoppedRebuilt.sandboxId());

        // Caller 1 resumes with stale RUNNING: MUST NOT overwrite fresh-id-1 back to old-paused-id
        releaseRunningCheck.countDown();
        SandboxEndpoint slowEndpoint = slowRunning.get(5, TimeUnit.SECONDS);
        assertEquals("fresh-id-1", slowEndpoint.sandboxId());
        assertEquals("fresh-id-1", store.get(key).orElseThrow().getSandboxId());
    }

    @Test
    void keepReleaseReusesSameConfigAndCreatesFreshSandboxOnChangedPolicyMode() throws Exception {
        String keySame = "keep-same-config-reuse";
        String keyDiff = "keep-policy-change";
        MockJiuwenBox box = new MockJiuwenBox("pol-");

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);

        // Part 1: Same key + same URL + same policy_mode after "keep" -> MUST reuse pol-1 (0 extra POST)
        SandboxGatewayConfig strictCfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));
        execShellOk(gateway, strictCfg, keySame);
        assertEquals("pol-1", store.get(keySame).orElseThrow().getSandboxId());

        assertReleaseOk(gateway, keySame, "keep");
        assertTrue(box.deletedIds.isEmpty(), "keep release must not delete pol-1");
        assertTrue(store.get(keySame).isEmpty());

        execShellOk(gateway, strictCfg, keySame);
        assertEquals("pol-1", store.get(keySame).orElseThrow().getSandboxId(),
                "Same full sharedScopeKey after keep must reuse pol-1");
        assertEquals(1, box.postSeq.get(), "Same-config reuse after keep must issue 0 additional POST");

        assertReleaseOk(gateway, keySame, "delete");
        assertEquals(List.of("pol-1"), box.deletedIds);
        box.deletedIds.clear();

        // Part 2: Same key + changed policy_mode after "keep" -> MUST create fresh pol-3 with relaxed policy
        execShellOk(gateway, strictCfg, keyDiff);
        assertEquals("pol-2", store.get(keyDiff).orElseThrow().getSandboxId());

        assertReleaseOk(gateway, keyDiff, "keep");
        assertTrue(box.deletedIds.isEmpty(), "keep release must not delete pol-2");

        SandboxGatewayConfig relaxedCfg = gatewayConfig(box.client(), Map.of("policy_mode", "relaxed"));
        execShellOk(gateway, relaxedCfg, keyDiff);
        assertEquals("pol-3", store.get(keyDiff).orElseThrow().getSandboxId());
        assertEquals(3, box.createBodies.size());
        assertTrue(box.createBodies.get(1).contains("strict"));
        assertTrue(box.createBodies.get(2).contains("relaxed"));

        assertReleaseOk(gateway, keyDiff, "delete");
        assertEquals(List.of("pol-3"), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void customLauncherLateReturnMatchingLiveGenerationIdNeverMisDeletesLiveSandbox() throws Exception {
        String key = "stateful-launcher-race";
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRegistry.registerLauncher("stateful_race", StatefulRaceLauncher.class);

        CountDownLatch twoLaunchesOverlap = new CountDownLatch(2);
        CountDownLatch releaseLaunches = new CountDownLatch(1);
        StatefulRaceLauncher.configureConcurrentPair(twoLaunchesOverlap, releaseLaunches);

        SandboxGatewayConfig cfg = launcherConfig("stateful_race", "jiuwenbox");

        // Part 1: Two concurrent cold creates on same key converge to winning ID without blind delete
        CompletableFuture<SandboxEndpoint> call1 = gateway.getEndpoint(cfg, key);
        CompletableFuture<SandboxEndpoint> call2 = gateway.getEndpoint(cfg, key);
        assertTrue(twoLaunchesOverlap.await(5, TimeUnit.SECONDS));
        releaseLaunches.countDown();

        SandboxEndpoint ep1 = call1.get(5, TimeUnit.SECONDS);
        SandboxEndpoint ep2 = call2.get(5, TimeUnit.SECONDS);
        assertEquals(ep1.sandboxId(), ep2.sandboxId(), "Both callers must converge to the winning sandbox ID");
        assertEquals(ep1.sandboxId(), store.get(key).orElseThrow().getSandboxId());
        assertTrue(StatefulRaceLauncher.DELETED_IDS.isEmpty(),
                "Gateway must not speculatively delete custom launcher resources");

        // Part 2: Old-gen late launch returning same physical ID "shared-B" as new gen MUST NOT delete "shared-B"
        assertReleaseOk(gateway, key, "delete");
        StatefulRaceLauncher.DELETED_IDS.clear();

        CountDownLatch lateLaunchEntered = new CountDownLatch(1);
        CountDownLatch releaseLateLaunch = new CountDownLatch(1);
        StatefulRaceLauncher.configureSingleBlockedWithFixedId(
                lateLaunchEntered, releaseLateLaunch, "shared-B");

        CompletableFuture<SandboxEndpoint> lateOldGenCall = gateway.getEndpoint(cfg, key);
        assertTrue(lateLaunchEntered.await(5, TimeUnit.SECONDS));

        // Release old gen and establish new gen holding the same physical ID "shared-B"
        store.set(key, new SandboxRecord("old-seed", BASE_URL, SandboxStatus.RUNNING,
                "stateful_race", "jiuwenbox", "h"));
        assertReleaseOk(gateway, key, "delete");
        StatefulRaceLauncher.DELETED_IDS.clear();

        SandboxEndpoint gen2Ep = gateway.getEndpoint(cfg, key).get(5, TimeUnit.SECONDS);
        assertEquals("shared-B", gen2Ep.sandboxId());
        assertEquals("shared-B", store.get(key).orElseThrow().getSandboxId());

        // Old-gen late launch completes returning "shared-B" -> MUST NOT delete live "shared-B"
        releaseLateLaunch.countDown();
        SandboxEndpoint retriedEp = lateOldGenCall.get(5, TimeUnit.SECONDS);
        assertEquals("shared-B", retriedEp.sandboxId());
        assertEquals("shared-B", store.get(key).orElseThrow().getSandboxId());
        assertTrue(StatefulRaceLauncher.DELETED_IDS.isEmpty(),
                "Old-gen late custom launcher return must never mis-delete live generation sandbox B");

        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void ttlEvictionReclaimsGetEndpointOnlyGenerationsAndFencesSlowCreateInterleaving() throws Exception {
        // Part 1: 100 getEndpoint-only keys -> TTL eviction must reclaim ALL 100 KeyGenerations
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        HttpClient noopHttp = mockHttp(req -> mockResp(200, "{}"));
        SandboxGatewayConfig noTtlCfg = gatewayConfig(noopHttp, Map.of());
        for (int i = 0; i < 100; i++) {
            gateway.getEndpoint(noTtlCfg, "ttl-only-key-" + i).get(5, TimeUnit.SECONDS);
        }
        assertEquals(100, gateway.trackedGenerationCount());

        SandboxGatewayConfig expireAllCfg = ttlGatewayConfig(noopHttp, Map.of(), -1);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0d + 10.0d, expireAllCfg).get(5, TimeUnit.SECONDS);
        assertEquals(0, gateway.trackedGenerationCount(),
                "TTL eviction must invalidate and reclaim all expired getEndpoint-only KeyGenerations");
        for (int i = 0; i < 100; i++) {
            assertTrue(store.get("ttl-only-key-" + i).isEmpty());
        }

        // Part 2: Slow POST racing with TTL eviction -> old POST rejected, cannot overwrite gen 2 record
        String raceKey = "ttl-vs-slow-post";
        CountDownLatch slowPostEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowPost = new CountDownLatch(1);
        MockJiuwenBox raceBox = new MockJiuwenBox("sb-ttl-gen")
                .gatePost(1, "sb-ttl-stale", slowPostEntered, releaseSlowPost);

        SandboxGatewayConfig raceCfg = gatewayConfig(raceBox.client(), Map.of());
        CompletableFuture<GatewayResponse> oldSlowReq = gateway.handleRequest(raceCfg, shellReq(raceKey));
        assertTrue(slowPostEntered.await(5, TimeUnit.SECONDS));

        // TTL evicts raceKey while gen 1 POST is blocked
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(raceBox.client(), Map.of(), -1);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0d + 10.0d, ttlCfg).get(5, TimeUnit.SECONDS);
        assertTrue(store.get(raceKey).isEmpty());

        // Gen 2 creates & publishes sb-ttl-gen2 cleanly
        execShellOk(gateway, raceCfg, raceKey);
        assertEquals("sb-ttl-gen2", store.get(raceKey).orElseThrow().getSandboxId());

        // Unblock gen 1 slow POST -> rejected by TTL-invalidated GenerationScope, compensated, gen 2 untouched
        releaseSlowPost.countDown();
        assertShellCmdFailed(oldSlowReq.get(5, TimeUnit.SECONDS));
        assertEquals("sb-ttl-gen2", store.get(raceKey).orElseThrow().getSandboxId(),
                "Slow POST from TTL-evicted generation must not overwrite new generation record");
        assertTrue(raceBox.deletedIds.contains("sb-ttl-stale"),
                "Rejected slow POST after TTL eviction must compensate its dynamic sandbox");
        assertFalse(raceBox.deletedIds.contains("sb-ttl-gen2"));

        assertReleaseOk(gateway, raceKey, "delete");
        assertEquals(0, gateway.trackedGenerationCount());

        // Part 3: Async TTL delete completion must not re-scan and evict a new generation's same-ID provider
        String pinTtlKey = "ttl-in-flight-delete-same-pin";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        MockJiuwenBox pinTtlBox = new MockJiuwenBox("unused-")
                .gateDelete("pin-ttl-shared", deleteEntered, releaseDelete);
        SandboxGatewayConfig pinCfg = gatewayConfig(pinTtlBox.client(), Map.of("sandbox_id", "pin-ttl-shared"));
        execShellOk(gateway, pinCfg, pinTtlKey);

        SandboxGatewayConfig pinTtlCfg = ttlGatewayConfig(
                pinTtlBox.client(), Map.of("sandbox_id", "pin-ttl-shared"), -1);
        CompletableFuture<Void> evictFuture =
                gateway.evictIdle(System.currentTimeMillis() / 1000.0d + 10.0d, pinTtlCfg);
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS));

        // While TTL HTTP DELETE is in flight, Gen 2 establishes a new live provider for the same pin ID
        execShellOk(gateway, pinCfg, pinTtlKey);
        Object gen2Provider = gateway.getOrCreateProvider(pinCfg, pinTtlKey, "shell").get(5, TimeUnit.SECONDS);

        // Complete old TTL DELETE -> must NOT evict or invalidate Gen 2's live provider
        releaseDelete.countDown();
        evictFuture.get(5, TimeUnit.SECONDS);
        assertSame(gen2Provider, gateway.getOrCreateProvider(pinCfg, pinTtlKey, "shell").get(5, TimeUnit.SECONDS),
                "TTL delete completion must not evict a newer generation's live provider sharing the same ID");
        execShellOk(gateway, pinCfg, pinTtlKey);
        assertReleaseOk(gateway, pinTtlKey, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void evictIdleClearsSharedCacheBeforeAsyncDeleteSoConcurrentColdRequestCreatesFreshSandbox() throws Exception {
        String key = "ttl-evict-shared-cache-window";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("ttl-dyn-")
                .gateDelete("ttl-dyn-1", deleteEntered, releaseDelete);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));

        // 1. Prime dynamic sandbox ttl-dyn-1 under sharedScopeKey
        execShellOk(gateway, cfg, key);
        assertEquals("ttl-dyn-1", store.get(key).orElseThrow().getSandboxId());
        assertEquals(1, box.postSeq.get());

        // 2. Trigger evictIdle and block async HTTP DELETE ttl-dyn-1 in flight
        box.executedIds.clear();
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of("policy_mode", "strict"), -1);
        CompletableFuture<Void> evictFuture =
                gateway.evictIdle(System.currentTimeMillis() / 1000.0d + 10.0d, ttlCfg);
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS));

        // 3. While DELETE ttl-dyn-1 is still in flight, same key + same config MUST NOT reuse dying ttl-dyn-1
        execShellOk(gateway, cfg, key);
        assertEquals("ttl-dyn-2", store.get(key).orElseThrow().getSandboxId(),
                "Concurrent cold request during async TTL delete must create a fresh sandbox, not reuse dying ID");
        assertEquals(2, box.postSeq.get());
        assertFalse(box.executedIds.contains("ttl-dyn-1"),
                "Post-eviction execution must never target the dying ttl-dyn-1 sandbox");
        assertTrue(box.executedIds.contains("ttl-dyn-2"));

        // 4. Finish async DELETE ttl-dyn-1 -> must NOT clobber ttl-dyn-2's shared keep cache
        releaseDelete.countDown();
        evictFuture.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("ttl-dyn-1"), box.deletedIds);

        assertReleaseOk(gateway, key, "keep");
        execShellOk(gateway, cfg, key);
        assertEquals("ttl-dyn-2", store.get(key).orElseThrow().getSandboxId(),
                "Completing old ttl-dyn-1 delete must not invalidate new ttl-dyn-2 shared cache");
        assertEquals(2, box.postSeq.get());

        // 5. Final delete cleans up cleanly
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of("ttl-dyn-1", "ttl-dyn-2"), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void inFlightOrdinaryAndStreamingExecutionAreIsolatedAcrossReleaseAndReclaimGenerations() throws Exception {
        String key = "inflight-stream-iso";
        CountDownLatch execEntered = new CountDownLatch(1);
        CountDownLatch releaseExec = new CountDownLatch(1);
        AtomicInteger postSeq = new AtomicInteger();

        HttpClient http = mockHttp(req -> {
            String path = req.uri().getPath();
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(path)) {
                return mockResp(201, "{\"id\":\"iso-" + postSeq.incrementAndGet() + "\"}");
            }
            if ("POST".equals(req.method()) && path.endsWith("/exec")) {
                if (path.contains("/iso-1/") && execEntered.getCount() == 1) {
                    execEntered.countDown();
                    assertTrue(releaseExec.await(5, TimeUnit.SECONDS));
                }
                return mockResp(200, "{\"stdout\":\"line1\\n\",\"stderr\":\"\",\"exit_code\":0}");
            }
            return mockResp(204, "");
        });

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(http, Map.of());

        // Start in-flight ordinary request + obtain stream publisher on gen 1
        CompletableFuture<GatewayResponse> inFlightReq = gateway.handleRequest(cfg, shellReq(key));
        assertTrue(execEntered.await(5, TimeUnit.SECONDS));
        Flow.Publisher<?> streamPublisher = gateway.handleStreamRequest(cfg, streamShellReq(key))
                .get(5, TimeUnit.SECONDS);

        // Release gen 1 and start gen 2 while gen 1 ordinary request is still in flight
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS).code());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS).code());
        assertEquals("iso-2", store.get(key).orElseThrow().getSandboxId());

        // Subscribe to stale gen 1 stream publisher -> must NOT pollute gen 2's store record
        CountDownLatch streamDone = new CountDownLatch(1);
        subscribeAll(streamPublisher, streamDone);
        assertTrue(streamDone.await(5, TimeUnit.SECONDS));

        // Finish gen 1 ordinary request -> gen 2 store record stays iso-2
        releaseExec.countDown();
        assertEquals(StatusCode.SUCCESS.getCode(), inFlightReq.get(5, TimeUnit.SECONDS).code());
        assertEquals("iso-2", store.get(key).orElseThrow().getSandboxId());

        // Release gen 2 -> trackedGenerationCount must drop cleanly to 0
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS).code());
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void checkStatusInFlightAcrossReleaseDoesNotResurrectReleasedRecord() throws Exception {
        String key = "sc16-status-vs-release";
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRegistry.registerLauncher("status_race", StatusRaceLauncher.class);

        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch releaseCheck = new CountDownLatch(1);
        StatusRaceLauncher.configure(checkEntered, releaseCheck);

        store.set(key, new SandboxRecord(
                "old-paused-id", BASE_URL, SandboxStatus.PAUSED, "status_race", "jiuwenbox", "h"));
        SandboxGatewayConfig cfg = launcherConfig("status_race", "jiuwenbox");

        CompletableFuture<SandboxEndpoint> inFlightCheck = gateway.getEndpoint(cfg, key);
        assertTrue(checkEntered.await(5, TimeUnit.SECONDS));

        // Release deletes old-paused-id and advances generation while checkStatus is still in flight
        assertReleaseOk(gateway, key, "delete");
        assertTrue(store.get(key).isEmpty());

        // Late RUNNING from checkStatus MUST NOT resurrect old-paused-id; retries into fresh generation
        releaseCheck.countDown();
        SandboxEndpoint resolved = inFlightCheck.get(5, TimeUnit.SECONDS);
        assertEquals("fresh-id-1", resolved.sandboxId());
        assertEquals("fresh-id-1", store.get(key).orElseThrow().getSandboxId());
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void pausedReleaseRejectsCrossingProviderPostAndCompensatesOrphan() throws Exception {
        String key = "pause-vs-slow-post";
        CountDownLatch postEntered = new CountDownLatch(1);
        CountDownLatch releasePost = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("unused-")
                .gatePost(1, "sb-cross-pause", postEntered, releasePost);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        CompletableFuture<GatewayResponse> slowCold = gateway.handleRequest(cfg, shellReq(key));
        assertTrue(postEntered.await(5, TimeUnit.SECONDS));

        // Pause release detaches providers and advances generation while cold POST is blocked
        assertReleaseOk(gateway, key, "pause");
        assertEquals(SandboxStatus.PAUSED, store.get(key).orElseThrow().getStatus());

        releasePost.countDown();
        assertShellCmdFailed(slowCold.get(5, TimeUnit.SECONDS),
                "Slow POST crossing pause release must be rejected by generation fence");
        assertEquals(List.of("sb-cross-pause"), box.deletedIds,
                "Rejected dynamic sandbox crossing pause release must be compensated via DELETE");
        assertEquals(SandboxStatus.PAUSED, store.get(key).orElseThrow().getStatus());
        assertEquals(null, store.get(key).orElseThrow().getSandboxId());
    }

    @Test
    void managedFirstUsePrioritizesLiveEndpointOverLauncherPinAndPreservesSameGenAuth() throws Exception {
        // Part 1: Custom Launcher returns LIVE-1 while extra_params.sandbox_id=pin-A -> LIVE-1 wins for exec & delete
        String liveKey = "p1-2-custom-launcher-live";
        MockJiuwenBox liveBox = new MockJiuwenBox("unused-");
        SandboxRegistry.registerLauncher("stateful_race", StatefulRaceLauncher.class);
        StatefulRaceLauncher.reset();
        StatefulRaceLauncher.configureSingleBlockedWithFixedId(null, null, "LIVE-1");

        InMemorySandboxStore liveStore = new InMemorySandboxStore();
        SandboxGateway liveGateway = new SandboxGateway(null, liveStore);
        SandboxGatewayConfig liveCfg = SandboxGatewayConfig.builder()
                .launcherConfig(SandboxLauncherConfig.builder()
                        .launcherType("stateful_race")
                        .sandboxType("jiuwenbox")
                        .extraParams(new LinkedHashMap<>(Map.of("sandbox_id", "pin-A")))
                        .build())
                .timeoutSeconds(30)
                .params(new LinkedHashMap<>(Map.of("_ojw_http_client", liveBox.client())))
                .build();

        assertEquals("LIVE-1", liveGateway.getEndpoint(liveCfg, liveKey).get(5, TimeUnit.SECONDS).sandboxId());
        execShellOk(liveGateway, liveCfg, liveKey);
        assertEquals(List.of("LIVE-1"), liveBox.executedIds,
                "Custom Launcher returned LIVE-1 must not be overridden by extra_params.sandbox_id=pin-A");
        assertEquals("LIVE-1", liveStore.get(liveKey).orElseThrow().getSandboxId());
        assertReleaseOk(liveGateway, liveKey, "delete");
        assertEquals(List.of("LIVE-1"), liveBox.deletedIds,
                "Release must delete LIVE-1 and never mis-delete pin-A");
        assertEquals(0, liveGateway.trackedGenerationCount());

        // Part 2: PreDeploymentLauncher (null endpoint id) + launcher pin-A -> 404 promotes dyn-1 -> release resets pin
        String key = "sc29-managed-pin-precedence";
        MockJiuwenBox box = new MockJiuwenBox("dyn-");

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("sandbox_id", "pin-A"));
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        // 1. Pre-deploy first use (no endpoint id): launcher pin-A is used with 0 POST
        execShellOk(gateway, cfg, key);
        assertEquals(0, box.postSeq.get());
        assertEquals("pin-A", store.get(key).orElseThrow().getSandboxId());
        assertEquals("pin-A", box.executedIds.get(box.executedIds.size() - 1));

        // 2. 404 recreate promotes authoritative dyn-1; another opType (code) adopts dyn-1, NOT pin-A
        box.fail404Once.add("pin-A");
        execShellOk(gateway, cfg, key);
        assertEquals("dyn-1", store.get(key).orElseThrow().getSandboxId());
        GatewayResponse codeResp = gateway.handleRequest(cfg, codeReq(key)).get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), codeResp.code());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCodeResult) codeResp.data()).getCode());
        assertEquals("dyn-1", box.executedIds.get(box.executedIds.size() - 1),
                "Same-generation authoritative ID must override launcher pin");
        assertEquals(1, box.postSeq.get());

        // 3. Release advances generation; new generation re-applies pin-A with 0 additional POST
        assertReleaseOk(gateway, key, "delete");
        execShellOk(gateway, cfg, key);
        assertEquals("pin-A", store.get(key).orElseThrow().getSandboxId());
        assertEquals(1, box.postSeq.get());
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void slowPreDeployCrossReleaseZeroDeleteFailedColdCreateAndStreamErrorCancelCleanup() throws Exception {
        // Part 1: Slow pre_deploy launch returning after release triggers ZERO physical launcher.delete
        String preDeployKey = "sc11-predeploy-cross-release";
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRegistry.registerLauncher("pre_deploy", SlowPreDeployLauncher.class);

        CountDownLatch launchEntered = new CountDownLatch(1);
        CountDownLatch releaseLaunch = new CountDownLatch(1);
        SlowPreDeployLauncher.blockFirstLaunch(launchEntered, releaseLaunch);

        HttpClient noopHttp = mockHttp(req -> mockResp(200, "{}"));
        SandboxGatewayConfig preDeployCfg = gatewayConfig(noopHttp, Map.of());

        CompletableFuture<SandboxEndpoint> slowPreDeploy = gateway.getEndpoint(preDeployCfg, preDeployKey);
        assertTrue(launchEntered.await(5, TimeUnit.SECONDS));
        store.set(preDeployKey, new SandboxRecord(null, BASE_URL, SandboxStatus.RUNNING,
                "pre_deploy", "jiuwenbox", "h"));
        assertReleaseOk(gateway, preDeployKey, "delete");
        SlowPreDeployLauncher.DELETE_CALLS.set(0);

        releaseLaunch.countDown();
        SandboxEndpoint retried = slowPreDeploy.get(5, TimeUnit.SECONDS);
        assertEquals(BASE_URL, retried.baseUrl());
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get(),
                "pre_deploy cross-release late launch must never issue physical delete");
        assertReleaseOk(gateway, preDeployKey, "delete");
        assertEquals(0, gateway.trackedGenerationCount());

        // Part 2: Failed cold create reclaims KeyGeneration cleanly
        SandboxGateway.registerBuiltinLaunchers();
        SandboxRegistry.registerLauncher("failing_cold", FailingColdLauncher.class);
        SandboxGatewayConfig failCfg = launcherConfig("failing_cold", "jiuwenbox");
        assertThrows(Exception.class, () -> gateway.getEndpoint(failCfg, "fail-cold-key").get(5, TimeUnit.SECONDS));
        assertEquals(0, gateway.trackedGenerationCount(),
                "Failed cold create must reclaim its KeyGeneration without leak");

        // Part 3: Stream cancel, stream HTTP error, and in-flight stream 404 recreate rejected across release
        String streamKey = "stream-cancel-error-404";
        CountDownLatch recreatePostEntered = new CountDownLatch(1);
        CountDownLatch releaseRecreatePost = new CountDownLatch(1);
        MockJiuwenBox streamBox = new MockJiuwenBox("sb-stream-")
                .gatePost(2, "sb-stream-orphan", recreatePostEntered, releaseRecreatePost);

        SandboxGatewayConfig streamCfg = gatewayConfig(streamBox.client(), Map.of());
        streamCfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        // Prime sb-stream-1
        execShellOk(gateway, streamCfg, streamKey);

        // 3a. Immediate subscriber cancel
        Flow.Publisher<?> cancelPub = gateway.handleStreamRequest(streamCfg, streamShellReq(streamKey))
                .get(5, TimeUnit.SECONDS);
        CountDownLatch subscribedCancel = new CountDownLatch(1);
        subscribeAndCancel(cancelPub, subscribedCancel);
        assertTrue(subscribedCancel.await(5, TimeUnit.SECONDS));

        // 3b. Stream error (HTTP 500)
        streamBox.fail500Once.set(true);
        Flow.Publisher<?> errPub = gateway.handleStreamRequest(streamCfg, streamShellReq(streamKey))
                .get(5, TimeUnit.SECONDS);
        CountDownLatch errDone = new CountDownLatch(1);
        subscribeAll(errPub, errDone);
        assertTrue(errDone.await(5, TimeUnit.SECONDS));

        // 3c. In-flight stream 404 recreate blocked in POST while releaseSandbox runs -> rejected & compensated
        streamBox.fail404Once.add("sb-stream-1");
        Flow.Publisher<?> recreatePub = gateway.handleStreamRequest(streamCfg, streamShellReq(streamKey))
                .get(5, TimeUnit.SECONDS);
        CountDownLatch recreateStreamDone = new CountDownLatch(1);
        subscribeAll(recreatePub, recreateStreamDone);
        assertTrue(recreatePostEntered.await(5, TimeUnit.SECONDS));

        assertReleaseOk(gateway, streamKey, "delete");
        releaseRecreatePost.countDown();
        assertTrue(recreateStreamDone.await(5, TimeUnit.SECONDS));

        assertTrue(streamBox.deletedIds.contains("sb-stream-orphan"),
                "Late stream 404 recreate rejected across release must compensate orphan sandbox");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void lateCheckStatusRunningAndKilledDoNotOverwriteOrEvictSameGenRecreatedSandbox() throws Exception {
        SandboxRegistry.registerLauncher("p1_status_late", LateStatusRaceLauncher.class);

        for (SandboxStatus lateStatus : List.of(SandboxStatus.RUNNING, SandboxStatus.KILLED)) {
            String key = "p1-1-late-" + lateStatus.name().toLowerCase();
            CountDownLatch firstCheckEntered = new CountDownLatch(1);
            CountDownLatch releaseFirstCheck = new CountDownLatch(1);
            LateStatusRaceLauncher.configure(firstCheckEntered, releaseFirstCheck, lateStatus);

            MockJiuwenBox box = new MockJiuwenBox("B");
            box.fail404Always.add("A");

            InMemorySandboxStore store = new InMemorySandboxStore();
            store.set(key, new SandboxRecord("A", BASE_URL, SandboxStatus.PAUSED,
                    "p1_status_late", "jiuwenbox", "h"));
            SandboxGateway gateway = new SandboxGateway(null, store);
            SandboxGatewayConfig cfg = SandboxGatewayConfig.builder()
                    .launcherConfig(SandboxLauncherConfig.builder()
                            .launcherType("p1_status_late")
                            .sandboxType("jiuwenbox")
                            .build())
                    .timeoutSeconds(30)
                    .params(new LinkedHashMap<>(Map.of(
                            "_ojw_http_client", box.client(),
                            "_ojw_recreate_retry_delay_ms", 0L)))
                    .build();

            // Request 1 enters checkStatus(A) and blocks (will later return lateStatus)
            CompletableFuture<SandboxEndpoint> lateCall = gateway.getEndpoint(cfg, key);
            assertTrue(firstCheckEntered.await(5, TimeUnit.SECONDS));

            // Request 2 gets RUNNING immediately, hits 404 on A, recreates B1 in the SAME generation
            execShellOk(gateway, cfg, key);
            assertEquals("B1", store.get(key).orElseThrow().getSandboxId());
            assertEquals(SandboxStatus.RUNNING, store.get(key).orElseThrow().getStatus());

            // Release late checkStatus(A) -> MUST NOT overwrite B1 with A nor evict/re-launch B1
            releaseFirstCheck.countDown();
            SandboxEndpoint lateEndpoint = lateCall.get(5, TimeUnit.SECONDS);
            assertEquals("B1", lateEndpoint.sandboxId(),
                    "Late " + lateStatus + " checkStatus(A) must adopt recreated B1");
            assertEquals("B1", store.get(key).orElseThrow().getSandboxId(),
                    "Late " + lateStatus + " checkStatus(A) must leave Store pointing to B1");
            assertEquals(0, LateStatusRaceLauncher.LAUNCH_CALLS.get(),
                    "Late " + lateStatus + " checkStatus(A) must not trigger a spurious re-launch");

            assertReleaseOk(gateway, key, "delete");
            assertEquals(0, gateway.trackedGenerationCount());
        }
    }

    @Test
    void releaseStoreReadFailureStillCompletesQueuedWaitersAndAllowsRecovery() throws Exception {
        SandboxRegistry.registerLauncher("p1_release_block", BlockingDeleteLauncher.class);

        // Part 1: Successful delete with next store.get failing -> zero extra store.get, waiter completes cleanly
        String keyOk = "p1-3-release-ok";
        CountDownLatch delEntered = new CountDownLatch(1);
        CountDownLatch releaseDel = new CountDownLatch(1);
        BlockingDeleteLauncher.configure(delEntered, releaseDel, false);

        FaultStore flakyStore = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = launcherConfig("p1_release_block", "aio");

        assertEquals("blk-1", gateway.getEndpoint(cfg, keyOk).get(5, TimeUnit.SECONDS).sandboxId());
        CompletableFuture<GatewayResponse> releaseFuture = gateway.releaseSandbox(keyOk, "delete");
        assertTrue(delEntered.await(5, TimeUnit.SECONDS));

        CompletableFuture<SandboxEndpoint> queuedWaiter = gateway.getEndpoint(cfg, keyOk);
        assertFalse(queuedWaiter.isDone());
        flakyStore.failNextGet.set(true);
        releaseDel.countDown();

        GatewayResponse relResp = releaseFuture.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), relResp.code(),
                "Successful delete finish must not depend on an extra store.get");
        // Queued waiter either hits the one-shot store.get error or recovers cleanly, NEVER hangs!
        CompletableFuture<String> waiterOutcome = queuedWaiter
                .thenApply(SandboxEndpoint::sandboxId)
                .exceptionally(ex -> "failed-not-hung");
        assertTrue(waiterOutcome.get(5, TimeUnit.SECONDS) != null);
        // Subsequent call always succeeds
        assertTrue(gateway.getEndpoint(cfg, keyOk).get(5, TimeUnit.SECONDS).sandboxId().startsWith("blk-"));

        // Part 2: Failed delete where restore store.get throws -> release returns error AND queued waiter terminates
        String keyFail = "p1-3-release-fail";
        CountDownLatch delEntered2 = new CountDownLatch(1);
        CountDownLatch releaseDel2 = new CountDownLatch(1);
        BlockingDeleteLauncher.configure(delEntered2, releaseDel2, true);
        assertTrue(gateway.getEndpoint(cfg, keyFail).get(5, TimeUnit.SECONDS).sandboxId().startsWith("blk-"));

        CompletableFuture<GatewayResponse> failRelFuture = gateway.releaseSandbox(keyFail, "delete");
        assertTrue(delEntered2.await(5, TimeUnit.SECONDS));
        CompletableFuture<SandboxEndpoint> queuedWaiter2 = gateway.getEndpoint(cfg, keyFail);
        assertFalse(queuedWaiter2.isDone());
        flakyStore.failNextGet.set(true);
        releaseDel2.countDown();

        GatewayResponse failRelResp = failRelFuture.get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failRelResp.code());
        assertTrue(queuedWaiter2.get(5, TimeUnit.SECONDS).sandboxId().startsWith("blk-"),
                "Queued waiter must complete even when finishRelease store restore fails");
    }

    @Test
    void publishPreWriteStoreGetFailureCompensatesAndFailedUnknownImmediateReleaseDeletesPhysically() throws Exception {
        String key = "p1-4-store-fault-immediate-release";
        FaultStore flakyStore = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("sb-p14-")
                .onPost(() -> flakyStore.insidePublishGetWindow.set(true));

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        // 1. Pre-write store.get throws during publish -> sb-p14-1 MUST be compensated via DELETE
        flakyStore.failPublishGet.set(true);
        GatewayResponse preGetResp = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(preGetResp);
        assertEquals(null, flakyStore.rawSandboxId(key));
        assertEquals(List.of("sb-p14-1"), box.deletedIds,
                "Publish pre-write store.get failure must compensate dynamic sandbox sb-p14-1");
        assertReleaseOk(gateway, key, "delete");
        box.deletedIds.clear();

        // 2. Post-write store.set throws (sb-p14-2 persisted -> FAILED_UNKNOWN) -> IMMEDIATE release MUST DELETE
        flakyStore.failPostWriteSet.set(true);
        GatewayResponse postSetResp = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(postSetResp);
        assertEquals("sb-p14-2", flakyStore.rawSandboxId(key));
        assertTrue(box.deletedIds.isEmpty(), "FAILED_UNKNOWN must not blind-delete persisted sb-p14-2");

        // Immediately release WITHOUT any intervening business request -> MUST physically DELETE sb-p14-2!
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of("sb-p14-2"), box.deletedIds,
                "Immediate releaseSandbox after FAILED_UNKNOWN must physically delete persisted sb-p14-2");
        assertEquals(0, gateway.trackedGenerationCount());
        box.deletedIds.clear();

        // 3. Post-write store.set throws AND read-back store.get also throws -> immediate release still DELETEs
        flakyStore.armPostWriteDoubleFault();
        GatewayResponse doubleFaultResp = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(doubleFaultResp);
        assertTrue(box.deletedIds.isEmpty(), "Double-fault FAILED_UNKNOWN must not blind-delete sb-p14-3");

        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of("sb-p14-3"), box.deletedIds,
                "Immediate releaseSandbox after double-fault FAILED_UNKNOWN must physically delete sb-p14-3");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void failedColdLaunchDoesNotReclaimConcurrentInFlightLaunchAndInitialStoreGetFailureDoesNotLeak() throws Exception {
        // Part 1 (P1-5): Concurrent cold launches on same AIO key; launch #1 fails while launch #2 is in flight
        SandboxRegistry.registerLauncher("p1_fail_then_live", FailThenLiveLauncher.class);
        CountDownLatch secondLaunchEntered = new CountDownLatch(1);
        CountDownLatch releaseSecondLaunch = new CountDownLatch(1);
        FailThenLiveLauncher.configure(secondLaunchEntered, releaseSecondLaunch);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig aioCfg = launcherConfig("p1_fail_then_live", "aio");

        String key = "p1-5-concurrent-cold";
        CompletableFuture<SandboxEndpoint> call1 = gateway.getEndpoint(aioCfg, key);
        CompletableFuture<SandboxEndpoint> call2 = gateway.getEndpoint(aioCfg, key);
        assertTrue(secondLaunchEntered.await(5, TimeUnit.SECONDS));

        // Call 1 fails while Call 2 is still in flight
        assertThrows(Exception.class, () -> call1.get(5, TimeUnit.SECONDS));

        // Unblock Call 2 -> must commit LIVE-2 directly without a 3rd launch!
        releaseSecondLaunch.countDown();
        SandboxEndpoint ep2 = call2.get(5, TimeUnit.SECONDS);
        assertEquals("LIVE-2", ep2.sandboxId(),
                "Failed launch #1 must not invalidate in-flight launch #2's scope");
        assertEquals("LIVE-2", store.get(key).orElseThrow().getSandboxId());
        assertEquals(2, FailThenLiveLauncher.LAUNCH_CALLS.get(),
                "Exactly 2 launches must occur (no spurious 3rd launch leaking LIVE-2)");
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());

        // Part 2 (P2-11): Initial store.get failure on 10 distinct keys must leave 0 tracked generations
        FaultStore throwingGetStore = new FaultStore();
        throwingGetStore.failAllGets.set(true);
        SandboxGateway leakCheckGateway = new SandboxGateway(null, throwingGetStore);
        for (int i = 0; i < 10; i++) {
            final int idx = i;
            assertThrows(IllegalStateException.class,
                    () -> leakCheckGateway.getEndpoint(aioCfg, "p2-11-key-" + idx));
        }
        assertEquals(0, leakCheckGateway.trackedGenerationCount(),
                "Initial store.get failure must not leak empty KeyGeneration entries");
    }

    @Test
    void evictIdleSkipsExtraStoreReadsWhenNothingExpiredAndNeverCallsCustomProviderGettersUnderStoreLock()
            throws Exception {
        SandboxRegistry.registerProvider("blocking_lifecycle", "shell", BlockingGetterLifecycleProvider.class);
        BlockingGetterLifecycleProvider.reset();

        FaultStore countingStore = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, countingStore);
        SandboxGatewayConfig aioCfg = preDeployConfig("aio");
        aioCfg.getLauncherConfig().setIdleTtlSeconds(3600);

        // Populate 20 AIO records (null physical sandboxId) + 1 unrelated custom lifecycle provider
        for (int i = 0; i < 20; i++) {
            gateway.getEndpoint(aioCfg, "p1-6-aio-" + i).get(5, TimeUnit.SECONDS);
        }
        SandboxGatewayConfig customCfg = preDeployConfig("blocking_lifecycle");
        gateway.getOrCreateProvider(customCfg, "p1-6-custom", "shell").get(5, TimeUnit.SECONDS);

        // 1. Cold AIO acquisition when nothing is expired -> only 2 store.get (initial miss + commit), 0 full-table scan
        countingStore.getCalls.set(0);
        BlockingGetterLifecycleProvider.GET_ID_CALLS.set(0);
        gateway.getEndpoint(aioCfg, "p1-6-aio-new").get(5, TimeUnit.SECONDS);
        assertTrue(countingStore.getCalls.get() <= 2,
                "Non-expiring evictIdle must not scan existing generations via store.get, actual="
                        + countingStore.getCalls.get());
        assertEquals(0, BlockingGetterLifecycleProvider.GET_ID_CALLS.get(),
                "Non-expiring evictIdle must not call unrelated custom provider getSandboxId()");

        // 2. Expire only the 21 blank-ID AIO records (keep p1-6-custom fresh) -> 0 calls to unrelated custom getter
        double nowSec = System.currentTimeMillis() / 1000.0d;
        for (int i = 0; i < 20; i++) {
            countingStore.age("p1-6-aio-" + i, nowSec - 120.0d);
        }
        countingStore.age("p1-6-aio-new", nowSec - 120.0d);
        countingStore.age("p1-6-custom", nowSec);
        SandboxGatewayConfig expireCfg = preDeployConfig("aio");
        expireCfg.getLauncherConfig().setIdleTtlSeconds(60);
        gateway.evictIdle(nowSec, expireCfg).get(5, TimeUnit.SECONDS);
        assertEquals(0, BlockingGetterLifecycleProvider.GET_ID_CALLS.get(),
                "Expiring blank-ID records must never invoke unrelated custom provider getSandboxId()");
        assertTrue(countingStore.rawGet("p1-6-aio-0").isEmpty());
        assertTrue(countingStore.rawGet("p1-6-custom").isPresent());

        // 3. Even when a blocking custom provider getter IS called on a non-blank ID lookup, store lock is NOT held!
        gateway.getOrCreateProvider(customCfg, "p1-6-custom-blocking", "shell").get(5, TimeUnit.SECONDS);
        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        BlockingGetterLifecycleProvider.blockNextGetId(getterEntered, releaseGetter);

        SandboxRecord nonBlankOther = new SandboxRecord("some-other-id", BASE_URL, SandboxStatus.RUNNING,
                "pre_deploy", "jiuwenbox", "h");
        CompletableFuture<Void> deleteFuture = CompletableFuture.runAsync(
                () -> gateway.deleteSandbox(nonBlankOther).join(), executor);
        assertTrue(getterEntered.await(5, TimeUnit.SECONDS));

        // Another key must acquire getEndpoint WITHOUT blocking on the store lock!
        SandboxEndpoint unrelated = gateway.getEndpoint(aioCfg, "p1-6-unrelated-fast").get(5, TimeUnit.SECONDS);
        assertEquals(BASE_URL, unrelated.baseUrl());

        releaseGetter.countDown();
        deleteFuture.get(5, TimeUnit.SECONDS);
    }

    @Test
    void pauseResumeThenEvictIdleClearsSharedCacheBeforeAsyncDelete() throws Exception {
        String key = "p2-8-pause-resume-ttl";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("pr-sb-")
                .gateDelete("pr-sb-1", deleteEntered, releaseDelete);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));

        // 1. Create pr-sb-1, pause, then resume and execute once
        execShellOk(gateway, cfg, key);
        assertEquals("pr-sb-1", store.get(key).orElseThrow().getSandboxId());
        assertReleaseOk(gateway, key, "pause");
        assertEquals(SandboxStatus.PAUSED, store.get(key).orElseThrow().getStatus());
        execShellOk(gateway, cfg, key);
        assertEquals("pr-sb-1", store.get(key).orElseThrow().getSandboxId());

        // 2. Trigger evictIdle and block async DELETE pr-sb-1 in flight
        box.executedIds.clear();
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of("policy_mode", "strict"), -1);
        CompletableFuture<Void> evictFuture =
                gateway.evictIdle(System.currentTimeMillis() / 1000.0d + 10.0d, ttlCfg);
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS));

        // 3. Concurrent cold request must NOT reuse dying pr-sb-1; must POST pr-sb-2
        execShellOk(gateway, cfg, key);
        assertEquals("pr-sb-2", store.get(key).orElseThrow().getSandboxId(),
                "pause->resume->evictIdle must clear shared cache before async DELETE");
        assertEquals(2, box.postSeq.get());
        assertFalse(box.executedIds.contains("pr-sb-1"));

        releaseDelete.countDown();
        evictFuture.get(5, TimeUnit.SECONDS);
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void losingConcurrentLegacyCallbackProviderCannotOverwriteWinnerStoreRecord() throws Exception {
        String key = "p2-9-losing-callback";
        SandboxRegistry.registerProvider("legacy_cb_race", "shell", LegacyCallbackRaceProvider.class);
        CountDownLatch firstCtorEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstCtor = new CountDownLatch(1);
        LegacyCallbackRaceProvider.configure(firstCtorEntered, releaseFirstCtor);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig("legacy_cb_race");

        CompletableFuture<Object> call1 = CompletableFuture.supplyAsync(
                () -> gateway.getOrCreateProvider(cfg, key, "shell").join(), executor);
        assertTrue(firstCtorEntered.await(5, TimeUnit.SECONDS));

        // Second constructor finishes first, reports id-2, and wins provider installation
        Object installed = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals("id-2", store.get(key).orElseThrow().getSandboxId());

        // Release losing constructor 1 (reports id-1 both inside ctor and after losing)
        releaseFirstCtor.countDown();
        Object returnedTo1 = call1.get(5, TimeUnit.SECONDS);
        assertSame(installed, returnedTo1);
        LegacyCallbackRaceProvider.fireFirstCallbackAgain("id-1-late");

        assertEquals("id-2", store.get(key).orElseThrow().getSandboxId(),
                "Losing provider's legacy callback must never overwrite winner's id-2 in Store");
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void releaseProviderMatchExceptionStillClearsPendingReleaseAndUnblocksWaiters() throws Exception {
        SandboxRegistry.registerProvider("blocking_lifecycle", "shell", BlockingGetterLifecycleProvider.class);
        SandboxRegistry.registerLauncher("r1_seq", StaticSequenceLauncher.class);
        StaticSequenceLauncher.reset();

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig customCfg = preDeployConfig("blocking_lifecycle");
        SandboxGatewayConfig endpointCfg = launcherConfig("r1_seq", "aio");

        String keyX = "r1-key-x-throwing-provider";
        String keyY = "r1-key-y-endpoint-only";
        String keyZ = "r1-key-z-unrelated";

        // Install custom lifecycle provider on X, and getEndpoint-only physical ID T1 on Y
        gateway.getOrCreateProvider(customCfg, keyX, "shell").get(5, TimeUnit.SECONDS);
        assertEquals("T1", gateway.getEndpoint(endpointCfg, keyY).get(5, TimeUnit.SECONDS).sandboxId());

        // Gate X's getSandboxId() so releaseSandbox(Y) blocks outside Store lock, then throws once
        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        BlockingGetterLifecycleProvider.blockAndThrowNextGetId(
                getterEntered, releaseGetter, new IllegalStateException("simulated getter failure"));

        CompletableFuture<GatewayResponse> releaseFuture = CompletableFuture.supplyAsync(
                () -> gateway.releaseSandbox(keyY, "delete").join(), executor);
        assertTrue(getterEntered.await(5, TimeUnit.SECONDS));

        // Queue a Y acquisition behind pendingReleases(Y) while unrelated key Z progresses independently
        CompletableFuture<SandboxEndpoint> queuedY = gateway.getEndpoint(endpointCfg, keyY);
        assertFalse(queuedY.isDone(), "Y acquisition should queue behind active pendingRelease");
        assertEquals("T2", gateway.getEndpoint(endpointCfg, keyZ).get(5, TimeUnit.SECONDS).sandboxId(),
                "Unrelated key Z must progress independently while Y's release is blocked");

        // Release gate -> getter throws once -> release must fail cleanly and wake queued Y
        releaseGetter.countDown();
        GatewayResponse releaseResp = releaseFuture.get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), releaseResp.code());
        assertEquals(Boolean.FALSE, releaseResp.data());
        assertTrue(releaseResp.message().contains("simulated getter failure"));

        assertEquals("T1", queuedY.get(5, TimeUnit.SECONDS).sandboxId(),
                "Queued acquisition on Y must complete after provider-match failure");
        assertEquals("T1", gateway.getEndpoint(endpointCfg, keyY).get(5, TimeUnit.SECONDS).sandboxId(),
                "Subsequent acquisition on Y must not hang after provider-match failure");

        // Getter has recovered -> Y can now be released, re-acquired, and released again
        assertEquals(Boolean.TRUE, assertReleaseOk(gateway, keyY, "delete").data());
        assertTrue(store.get(keyY).isEmpty());
        assertEquals(List.of("T1"), StaticSequenceLauncher.DELETED_IDS);

        assertEquals("T3", gateway.getEndpoint(endpointCfg, keyY).get(5, TimeUnit.SECONDS).sandboxId());
        assertReleaseOk(gateway, keyY, "delete");
        assertReleaseOk(gateway, keyZ, "delete");
        assertReleaseOk(gateway, keyX, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void failedReleaseRestoreInvalidatesOldScopeSoLateCallbackAndSyncCannotOverwriteNewId() throws Exception {
        SandboxRegistry.registerLauncher("r2_live", R2LiveLauncher.class);
        SandboxRegistry.registerProvider("r2_cb_sync", "shell", R2CallbackSyncProvider.class);
        R2LiveLauncher.reset();
        R2CallbackSyncProvider.reset();

        FaultStore flakyStore = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = launcherConfig("r2_live", "r2_cb_sync");

        String key = "r2-double-fault-fence";

        // 1. Cold launch -> LIVE-1, provider saves SANDBOX_ID_CALLBACK_PARAM
        assertEquals("LIVE-1", execShellOk(gateway, cfg, key).data());
        assertEquals("LIVE-1", flakyStore.rawSandboxId(key));
        assertEquals(1, R2CallbackSyncProvider.SAVED_CALLBACKS.size());
        Consumer<String> oldCallback = R2CallbackSyncProvider.SAVED_CALLBACKS.get(0);

        // 2. Start an in-flight request on old provider (LIVE-1) that will finish after LIVE-2 is created
        CountDownLatch holdEntered = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        R2CallbackSyncProvider.armHold(holdEntered, releaseHold);
        GatewayInvokeRequest holdReq = GatewayInvokeRequest.builder()
                .opType("shell")
                .method("executeCmd")
                .params(Map.of("command", "hold-old"))
                .isolationKey(key)
                .build();
        CompletableFuture<GatewayResponse> oldInFlight = gateway.handleRequest(cfg, holdReq);
        assertTrue(holdEntered.await(5, TimeUnit.SECONDS));

        // 3. Double fault: delete(LIVE-1) fails AND finishRelease restore store.get fails once
        R2LiveLauncher.armFailNextDelete(() -> flakyStore.failNextGet.set(true));
        GatewayResponse failedRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(Boolean.FALSE, failedRelease.data());
        assertTrue(flakyStore.rawGet(key).isEmpty());

        // 4. Store recovers -> new cold launch creates LIVE-2
        assertEquals("LIVE-2", execShellOk(gateway, cfg, key).data());
        assertEquals("LIVE-2", flakyStore.rawSandboxId(key));

        // 5. Fire BOTH old callback("LIVE-1") AND old in-flight request sync -> Store MUST stay LIVE-2
        oldCallback.accept("LIVE-1");
        releaseHold.countDown();
        assertEquals("LIVE-1", oldInFlight.get(5, TimeUnit.SECONDS).data());
        assertEquals("LIVE-2", flakyStore.rawSandboxId(key),
                "Old callback and old request sync must not overwrite LIVE-2 after failed release restore");

        // 6. Next execution targets LIVE-2 and releasing deletes LIVE-2
        assertEquals("LIVE-2", execShellOk(gateway, cfg, key).data());

        R2LiveLauncher.DELETED_IDS.clear();
        assertEquals(Boolean.TRUE, assertReleaseOk(gateway, key, "delete").data());
        assertEquals(List.of("LIVE-2"), R2LiveLauncher.DELETED_IDS,
                "Releasing the new generation must delete LIVE-2");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void evictIdleStoreLookupFailureStillDeletesExpiredSandboxAndRecreatesFreshOne() throws Exception {
        String key1 = "r3-evict-k1";
        String key2 = "r3-evict-k2";
        FaultStore flakyStore = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r3-sb-");

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        // 1. Key 1 creates r3-sb-1 (B1)
        execShellOk(gateway, cfg, key1);
        assertEquals("r3-sb-1", flakyStore.rawSandboxId(key1));

        // 2. Age k1 past TTL and arm one-shot store.get failure right after evictExpired removes k1
        double nowSec = System.currentTimeMillis() / 1000.0d;
        flakyStore.age(key1, nowSec - 120.0d);
        flakyStore.armEvictGetFailure("*");

        // 3. Key 2 cold launch triggers evictIdle -> B1 must still be physically DELETEd
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);
        execShellOk(gateway, ttlCfg, key2);
        assertTrue(flakyStore.rawGet(key1).isEmpty());
        assertEquals(List.of("r3-sb-1"), box.deletedIds,
                "evictIdle must still physically delete B1 when post-evictExpired store.get fails");

        // 4. Key 1 next request must NOT keep running on deleted B1; must create fresh B2 (r3-sb-3)
        box.executedIds.clear();
        execShellOk(gateway, cfg, key1);
        assertEquals("r3-sb-3", flakyStore.rawSandboxId(key1),
                "k1 must recreate a fresh sandbox instead of reusing evicted B1");
        assertEquals(List.of("r3-sb-3"), box.executedIds);

        // 5. Releasing k1 and k2 succeeds and deletes their physical sandboxes cleanly
        assertEquals(Boolean.TRUE, assertReleaseOk(gateway, key1, "delete").data());
        assertEquals(Boolean.TRUE, assertReleaseOk(gateway, key2, "delete").data());
        assertEquals(List.of("r3-sb-1", "r3-sb-3", "r3-sb-2"), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void failedUnknownRetainsCreatorProviderAndDeletesEvenWhenPreWriteStoreSetFailed() throws Exception {
        SandboxRegistry.registerProvider("jiuwenbox", "r4fs", R4TrackingCustomFsProvider.class);
        R4TrackingCustomFsProvider.reset();

        CountDownLatch orphan3Deleted = new CountDownLatch(1);
        FaultStore flakyStore = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r4-sb-").watchDelete("r4-sb-3", orphan3Deleted);

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        // Part A: Custom fs installed FIRST, then shell creates r4-sb-1 and hits post-write FAILED_UNKNOWN
        String keyA = "r4-creator-affinity";
        gateway.getOrCreateProvider(cfg, keyA, "r4fs").get(5, TimeUnit.SECONDS);
        flakyStore.armPostWriteDoubleFault();
        GatewayResponse respA = gateway.handleRequest(cfg, shellReq(keyA)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(respA);
        assertEquals("r4-sb-1", flakyStore.rawSandboxId(keyA));
        assertTrue(box.deletedIds.isEmpty());

        assertReleaseOk(gateway, keyA, "delete");
        assertTrue(R4TrackingCustomFsProvider.DELETE_TARGETS.isEmpty(),
                "Custom fs installed before shell must NOT receive shell's r4-sb-1 delete");
        assertEquals(List.of("r4-sb-1"), box.deletedIds,
                "Actual creator shell must physically delete r4-sb-1 once");
        box.deletedIds.clear();

        // Part B: Pre-write store.set fails + read-back fails -> Store has blank ID, immediate release STILL DELETEs
        String keyB = "r4-prewrite-double-fault-release";
        gateway.getOrCreateProvider(cfg, keyB, "r4fs").get(5, TimeUnit.SECONDS);
        flakyStore.armPreWriteDoubleFault();
        GatewayResponse respB = gateway.handleRequest(cfg, shellReq(keyB)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(respB);
        assertEquals(null, flakyStore.rawSandboxId(keyB));
        assertTrue(box.deletedIds.isEmpty());

        assertEquals(Boolean.TRUE, assertReleaseOk(gateway, keyB, "delete").data());
        assertTrue(R4TrackingCustomFsProvider.DELETE_TARGETS.isEmpty());
        assertEquals(List.of("r4-sb-2"), box.deletedIds,
                "Immediate release after pre-write double-fault must physically delete r4-sb-2 via shell");
        box.deletedIds.clear();

        // Part C: Pre-write double-fault followed by retry commits r4-sb-4 and cleans up proven-uncommitted r4-sb-3
        String keyC = "r4-prewrite-double-fault-retry";
        flakyStore.armPreWriteDoubleFault();
        GatewayResponse respC1 = gateway.handleRequest(cfg, shellReq(keyC)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(respC1);
        assertEquals(null, flakyStore.rawSandboxId(keyC));

        execShellOk(gateway, cfg, keyC);
        assertEquals("r4-sb-4", flakyStore.rawSandboxId(keyC));
        assertTrue(orphan3Deleted.await(5, TimeUnit.SECONDS),
                "Confirmed uncommitted orphan r4-sb-3 must be cleaned up when retry commits r4-sb-4");

        assertReleaseOk(gateway, keyC, "delete");
        assertTrue(box.deletedIds.contains("r4-sb-3"));
        assertTrue(box.deletedIds.contains("r4-sb-4"));
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void constructorAndLosingManagedPublishAreRejectedSoWinnerStaysConsistent() throws Exception {
        String key = "r6-ctor-publish-race";
        SandboxRegistry.registerProvider("r6_managed_ctor", "shell", R6ManagedCtorPublishProvider.class);
        CountDownLatch firstCtorEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstCtor = new CountDownLatch(1);
        R6ManagedCtorPublishProvider.configure(firstCtorEntered, releaseFirstCtor);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig("r6_managed_ctor");

        CompletableFuture<Object> call1 = CompletableFuture.supplyAsync(
                () -> gateway.getOrCreateProvider(cfg, key, "shell").join(), executor);
        assertTrue(firstCtorEntered.await(5, TimeUnit.SECONDS));
        SandboxLifecycleProvider.ProviderGenerationContext preInstallContext =
                R6ManagedCtorPublishProvider.FIRST_INSTANCE.get().ctx;
        assertFalse(preInstallContext.coordinator().isGenerationActive(preInstallContext),
                "A constructor-time provider must not be active before installation");

        // C2 finishes construction first (ctor publish rejected) and wins installation
        Object installed = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.REJECTED,
                R6ManagedCtorPublishProvider.SECOND_CTOR_OUTCOME.get(),
                "Constructor-time publish before installation must be REJECTED");
        assertEquals(key, store.get(key).orElseThrow().getSandboxId(),
                "Rejected constructor-time publish must not overwrite initial launcher record");

        // Installed winner C2 can now publish normally
        R6ManagedCtorPublishProvider winner = (R6ManagedCtorPublishProvider) installed;
        assertTrue(winner.ctx.coordinator().isGenerationActive(winner.ctx),
                "The installed winner must have a completely active generation");
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, winner.publishAfterInstall("C2-live"));
        assertEquals("C2-live", store.get(key).orElseThrow().getSandboxId());

        // Release losing C1 -> its constructor publish AND any subsequent publish must both be REJECTED
        releaseFirstCtor.countDown();
        Object returnedTo1 = call1.get(5, TimeUnit.SECONDS);
        assertSame(installed, returnedTo1);
        assertFalse(preInstallContext.coordinator().isGenerationActive(preInstallContext),
                "A discarded losing provider must fail the complete activity check");
        assertEquals(SandboxLifecycleProvider.PublishOutcome.REJECTED,
                R6ManagedCtorPublishProvider.FIRST_CTOR_OUTCOME.get(),
                "Losing candidate constructor publish must be REJECTED");
        assertEquals(SandboxLifecycleProvider.PublishOutcome.REJECTED,
                R6ManagedCtorPublishProvider.FIRST_INSTANCE.get().publishAfterInstall("C1-late"),
                "Losing candidate post-construction publish must be REJECTED");

        assertEquals("C2-live", store.get(key).orElseThrow().getSandboxId(),
                "Store must stay consistent with winning provider C2");
        assertEquals(List.of("C2-live"), R6ManagedCtorPublishProvider.COMMITTED_IDS);
        assertReleaseOk(gateway, key, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void evictIdleLookupFailureOnUnexpiredKeyPreservesSingleFlightAndReleaseDeleteCapability() throws Exception {
        String keyE = "r3ab-expired-e";
        String keyE2 = "r3ab-expired-e2";
        String keyX = "r3ab-live-x";
        String keyZ = "r3ab-trigger-z";
        String keyZ2 = "r3ab-trigger-z2";

        CountDownLatch post1Entered = new CountDownLatch(1);
        CountDownLatch releasePost1 = new CountDownLatch(1);
        FaultStore flakyStore = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r3ab-sb-")
                .gatePost(1, null, post1Entered, releasePost1);

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);

        // Part A (R3-A): E expired, X has gated in-flight cold create B1, Z triggers TTL and store.get(X) fails once
        gateway.getEndpoint(cfg, keyE).get(5, TimeUnit.SECONDS);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        flakyStore.age(keyE, nowSec - 120.0d);

        CompletableFuture<GatewayResponse> reqX1 = gateway.handleRequest(cfg, shellReq(keyX));
        assertTrue(post1Entered.await(5, TimeUnit.SECONDS));

        flakyStore.armEvictGetFailure(keyX);
        execShellOk(gateway, ttlCfg, keyZ);
        assertTrue(flakyStore.rawGet(keyE).isEmpty());
        assertTrue(flakyStore.rawGet(keyX).isPresent(), "Unexpired X must still exist in Store");

        // Second concurrent request on X must verify Store and join X's existing single-flight B1 (no 2nd POST)
        CountDownLatch reconcileSeen = new CountDownLatch(1);
        flakyStore.watchNextGet(keyX, reconcileSeen);
        CompletableFuture<GatewayResponse> reqX2 = gateway.handleRequest(cfg, shellReq(keyX));
        assertTrue(reconcileSeen.await(5, TimeUnit.SECONDS));

        releasePost1.countDown();
        GatewayResponse r1 = reqX1.get(5, TimeUnit.SECONDS);
        GatewayResponse r2 = reqX2.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), r1.code());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) r1.data()).getCode());
        assertEquals(StatusCode.SUCCESS.getCode(), r2.code());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) r2.data()).getCode());
        assertEquals(2, box.postSeq.get(), "Only 1 POST for X (B1) and 1 POST for Z must occur");
        assertEquals("r3ab-sb-1", flakyStore.rawSandboxId(keyX));
        assertEquals(2, box.executedIds.stream().filter("r3ab-sb-1"::equals).count(),
                "Both concurrent requests on X must execute on the single created B1");

        // Part B (R3-B): E2 expires, store.get(X) fails once again, immediate release(X) must still DELETE B1
        gateway.getEndpoint(cfg, keyE2).get(5, TimeUnit.SECONDS);
        flakyStore.age(keyE2, nowSec - 120.0d);
        flakyStore.armEvictGetFailure(keyX);
        execShellOk(gateway, ttlCfg, keyZ2);
        assertEquals("r3ab-sb-1", flakyStore.rawSandboxId(keyX));

        box.deletedIds.clear();
        assertEquals(Boolean.TRUE, assertReleaseOk(gateway, keyX, "delete").data());
        assertEquals(List.of("r3ab-sb-1"), box.deletedIds,
                "Immediate release(X) after uncertain TTL lookup must still physically DELETE B1");

        assertReleaseOk(gateway, keyZ, "delete");
        assertReleaseOk(gateway, keyZ2, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void retryPublishDoesNotDeleteKeepRetainedSandboxAfterDoubleFault() throws Exception {
        String key = "r4a-keep-double-fault";
        String dynKey = "r4a-dynamic-orphan";
        CountDownLatch dynamicOrphanDeleted = new CountDownLatch(1);
        FaultStore flakyStore = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r4a-sb-").watchDelete("r4a-sb-3", dynamicOrphanDeleted);

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig strictCfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));
        SandboxGatewayConfig relaxedCfg = gatewayConfig(box.client(), Map.of("policy_mode", "relaxed"));

        // 1. Create B1 with strict policy and keep it
        execShellOk(gateway, strictCfg, key);
        assertEquals("r4a-sb-1", flakyStore.rawSandboxId(key));
        assertReleaseOk(gateway, key, "keep");

        // 2. Re-request with strict -> hits kept B1 (0 new POST), inject pre-write + read-back double fault
        flakyStore.armPreWriteDoubleFault();
        GatewayResponse faultResp = gateway.handleRequest(strictCfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(faultResp);
        assertEquals(1, box.postSeq.get(), "Keep reuse must not issue a new POST");
        assertEquals(null, flakyStore.rawSandboxId(key));

        // 3. Switch to relaxed -> creates and executes B2; MUST NOT auto-delete kept B1
        execShellOk(gateway, relaxedCfg, key);
        assertEquals("r4a-sb-2", flakyStore.rawSandboxId(key));
        assertTrue(box.deletedIds.isEmpty(), "Retry publishing B2 must NEVER auto-delete keep-retained B1");

        // 4. Keep B2 and switch back to strict -> MUST still execute kept B1 without creating B3
        assertReleaseOk(gateway, key, "keep");
        box.executedIds.clear();
        execShellOk(gateway, strictCfg, key);
        assertEquals(2, box.postSeq.get(), "Switching back to strict must reuse kept B1 with 0 extra POST");
        assertEquals(List.of("r4a-sb-1"), box.executedIds);
        assertTrue(box.deletedIds.isEmpty(), "Kept B1 must remain undeleted throughout");

        // 5. Contrast: true newly-created dynamic orphan B3 IS compensated exactly once on retry publishing B4
        flakyStore.armPreWriteDoubleFault();
        GatewayResponse dynFault = gateway.handleRequest(strictCfg, shellReq(dynKey)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(dynFault);

        execShellOk(gateway, strictCfg, dynKey);
        assertEquals("r4a-sb-4", flakyStore.rawSandboxId(dynKey));
        assertTrue(dynamicOrphanDeleted.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("r4a-sb-3"), box.deletedIds, "True newly-created orphan B3 must be deleted once");

        assertReleaseOk(gateway, key, "delete");
        assertReleaseOk(gateway, dynKey, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void failedUnknownDeletesOrphansAcross404RecreateConsecutiveFaultsTtlAndPublicDelete() throws Exception {
        FaultStore flakyStore = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r4b-sb-");

        SandboxGateway gateway = new SandboxGateway(null, flakyStore);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        // Part 1 (R4-B · 404 recreate): B1 -> 404 -> create B2 fails pre-write + read-back; release MUST delete B2
        String key404 = "r4b-404-recreate";
        execShellOk(gateway, cfg, key404);
        assertEquals("r4b-sb-1", flakyStore.rawSandboxId(key404));

        box.fail404Once.add("r4b-sb-1");
        flakyStore.armPreWriteDoubleFault();
        GatewayResponse resp404 = gateway.handleRequest(cfg, shellReq(key404)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(resp404);
        assertEquals("r4b-sb-1", flakyStore.rawSandboxId(key404));
        assertTrue(box.deletedIds.isEmpty());

        assertReleaseOk(gateway, key404, "delete");
        assertTrue(box.deletedIds.contains("r4b-sb-2"),
                "Release after 404 recreate double-fault must physically delete uncommitted B2");
        box.deletedIds.clear();

        // Part 2 (R4-B · consecutive double-faults): B3 and B4 both fail pre-write + read-back; release deletes BOTH
        String keySeq = "r4b-consecutive-faults";
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                setRetainedCleanupForFixture(gateway, keySeq, false);
            }
            flakyStore.armPreWriteDoubleFault();
            GatewayResponse fault = gateway.handleRequest(cfg, shellReq(keySeq)).get(5, TimeUnit.SECONDS);
            flakyStore.clearFaults();
            assertShellCmdFailed(fault);
        }
        prependRetainedClaimForFixture(gateway, keySeq, retainedProviderForFixture(gateway, keySeq), "r4b-sb-3");
        assertEquals(null, flakyStore.rawSandboxId(keySeq));
        assertEquals(List.of(), box.deletedIds);

        assertReleaseOk(gateway, keySeq, "delete");
        assertEquals(List.of("r4b-sb-3", "r4b-sb-4"), box.deletedIds,
                "Release after consecutive double-faults must delete both B3 and B4");
        box.deletedIds.clear();

        // Part 3 (R4-B · TTL interleaving): B5 pre-write double-fault -> blank record expires & store.get fails once
        String keyTtl = "r4b-ttl-interleave";
        String keyTrigger = "r4b-ttl-trigger";
        flakyStore.armPreWriteDoubleFault();
        GatewayResponse ttlFault = gateway.handleRequest(cfg, shellReq(keyTtl)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(ttlFault);
        assertEquals(null, flakyStore.rawSandboxId(keyTtl));

        double nowSec = System.currentTimeMillis() / 1000.0d;
        flakyStore.age(keyTtl, nowSec - 120.0d);
        flakyStore.armEvictGetFailure(keyTtl);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);
        execShellOk(gateway, ttlCfg, keyTrigger);
        assertTrue(flakyStore.rawGet(keyTtl).isEmpty());

        // Releasing evicted key reconciles uncertain generation, physically DELETEs B5, and reclaims generation
        GatewayResponse relTtl = gateway.releaseSandbox(keyTtl, "delete").get(5, TimeUnit.SECONDS);
        assertEquals(Boolean.FALSE, relTtl.data());
        assertEquals(List.of("r4b-sb-5"), box.deletedIds,
                "Reconciling uncertain TTL eviction must physically delete orphaned B5");
        assertReleaseOk(gateway, keyTrigger, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
        box.deletedIds.clear();

        // Part 4 (Public deleteSandbox cleanup): FAILED_UNKNOWN followed by direct deleteSandbox clears generation
        String keyPub = "r4b-public-delete-reclaim";
        flakyStore.armPostWriteDoubleFault();
        GatewayResponse pubFault = gateway.handleRequest(cfg, shellReq(keyPub)).get(5, TimeUnit.SECONDS);
        flakyStore.clearFaults();
        assertShellCmdFailed(pubFault);
        SandboxRecord pubRecord = flakyStore.rawHdel(keyPub).orElseThrow();
        assertEquals("r4b-sb-7", pubRecord.getSandboxId());

        gateway.deleteSandbox(pubRecord).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("r4b-sb-7"), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount(),
                "Public deleteSandbox must clear matching retainedDelete and reclaim idle generation");
    }

    @Test
    void primaryDeleteSuccessWithOrphanFailureDoesNotRestorePrimaryAndRetriesOnlyOrphan() throws Exception {
        String key = "c1-primary-success-orphan-failure";
        String adoptedId = "c1-A";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("c1-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        store.failPostWriteSet.set(true);
        GatewayResponse failedCreate = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(failedCreate);
        String orphanId = store.rawSandboxId(key);
        assertEquals("c1-O1", orphanId);
        assertTrue(box.deletedIds.isEmpty(), "FAILED_UNKNOWN must not blind-delete the orphan");

        store.rawSet(key, runningRecord(adoptedId, "jiuwenbox"));
        setRetainedCleanupForFixture(gateway, key, false);
        Object adoptedProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, (SandboxLifecycleProvider) adoptedProvider,
                orphanId, BASE_URL, true, true);
        assertEquals(1, box.postSeq.get());

        CountDownLatch orphanDeleted = new CountDownLatch(1);
        box.watchDelete(orphanId, orphanDeleted);
        box.failDeleteOnce.add(orphanId);

        GatewayResponse failedRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(Boolean.FALSE, failedRelease.data());
        assertEquals(List.of(adoptedId, orphanId), box.deletedIds);
        assertEquals(List.of(adoptedId), box.successfulDeletes);
        assertTrue(store.rawGet(key).isEmpty(),
                "A successful primary DELETE followed by an orphan failure must leave Store empty");

        Object replacement = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertNotSame(adoptedProvider, replacement,
                "The provider for the physically deleted primary must not be restored");

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS).code());
        assertTrue(orphanDeleted.await(5, TimeUnit.SECONDS), "The retained orphan must remain retryable");
        assertEquals(1, box.deletedIds.stream().filter(adoptedId::equals).count(),
                "The physically deleted primary must not be retained for another DELETE");
        assertEquals(2, box.deletedIds.stream().filter(orphanId::equals).count());
        assertEquals(List.of(adoptedId, orphanId), box.successfulDeletes);
    }

    @Test
    void primaryDeleteSuccessRemovesPreviouslyRetainedPrimaryAndRetriesOnlyOrphan() throws Exception {
        String key = "c1-r1-retained-primary-and-orphan";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("c1-r1-");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        store.armPostWriteDoubleFault();
        GatewayResponse primaryFault = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(primaryFault);
        String primaryId = store.rawSandboxId(key);
        assertEquals("c1-r1-1", primaryId);
        assertTrue(box.deletedIds.isEmpty());

        store.rawSet(key, runningRecord(null, "jiuwenbox"));
        setRetainedCleanupForFixture(gateway, key, false);
        store.armPreWriteDoubleFault();
        GatewayResponse orphanFault = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(orphanFault);
        String orphanId = "c1-r1-2";
        assertEquals(2, box.postSeq.get());
        assertEquals(null, store.rawSandboxId(key));
        assertEquals(List.of(), box.deletedIds);
        prependRetainedClaimForFixture(gateway, key, retainedProviderForFixture(gateway, key), primaryId);

        store.rawSet(key, runningRecord(primaryId, "jiuwenbox"));
        setRetainedCleanupForFixture(gateway, key, false);
        Object primaryProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, (SandboxLifecycleProvider) primaryProvider,
                orphanId, BASE_URL, true, true);
        assertEquals(2, box.postSeq.get(), "Adopting the current primary must not create another sandbox");
        box.failDeleteOnce.add(orphanId);

        GatewayResponse failedRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(Boolean.FALSE, failedRelease.data());
        assertEquals(List.of(primaryId, orphanId), box.deletedIds);
        assertEquals(List.of(primaryId), box.successfulDeletes);
        assertTrue(store.rawGet(key).isEmpty(), "The successfully deleted primary must not be restored");

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        assertEquals(List.of(primaryId, orphanId, orphanId), box.deletedIds,
                "The missing-record retry must delete only the failed orphan, not the retained primary");
        assertEquals(List.of(primaryId, orphanId), box.successfulDeletes);
        assertEquals(1, box.deletedIds.stream().filter(primaryId::equals).count());
        assertTrue(store.rawGet(key).isEmpty());
        assertEquals(0, gateway.trackedGenerationCount());

        Object replacement = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertNotSame(primaryProvider, replacement, "The deleted primary's provider must not be restored");
        assertNotEquals(primaryId, store.rawSandboxId(key), "The deleted primary's Store record must not be restored");
        assertEquals(2, box.postSeq.get());
    }

    @Test
    void primaryDeleteSuccessWithFirstOrphanFailureRetriesFailedAndShortCircuitedOrphans() throws Exception {
        String key = "c1-two-orphan-short-circuit";
        String adoptedId = "c1-two-A";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("c1-two-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                setRetainedCleanupForFixture(gateway, key, false);
            }
            store.armPreWriteDoubleFault();
            GatewayResponse failedCreate = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
            store.clearFaults();
            assertShellCmdFailed(failedCreate);
        }
        String firstOrphanId = "c1-two-O1";
        String secondOrphanId = "c1-two-O2";
        prependRetainedClaimForFixture(gateway, key, retainedProviderForFixture(gateway, key), firstOrphanId);
        assertEquals(List.of(), box.deletedIds);

        store.rawSet(key, runningRecord(adoptedId, "jiuwenbox"));
        setRetainedCleanupForFixture(gateway, key, false);
        Object adoptedProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, (SandboxLifecycleProvider) adoptedProvider,
                firstOrphanId, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, (SandboxLifecycleProvider) adoptedProvider,
                secondOrphanId, BASE_URL, true, true);
        box.failDeleteOnce.add(firstOrphanId);

        GatewayResponse failedRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(Boolean.FALSE, failedRelease.data());
        assertEquals(List.of(adoptedId, firstOrphanId), box.deletedIds,
                "The first orphan failure must short-circuit the second orphan DELETE");
        assertEquals(List.of(adoptedId), box.successfulDeletes);
        assertTrue(store.rawGet(key).isEmpty());

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code(),
                "The existing missing-record response semantics must be preserved");
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        assertEquals(List.of(adoptedId, firstOrphanId, firstOrphanId, secondOrphanId), box.deletedIds,
                "Missing-record retry must delete both the failed and previously unattempted orphans");
        assertEquals(List.of(adoptedId, firstOrphanId, secondOrphanId), box.successfulDeletes);
        assertEquals(1, box.deletedIds.stream().filter(adoptedId::equals).count());
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void ttlDeleteFailureOfConfirmedDynamicOrphanMustRemainRetryableOnRelease() throws Exception {
        String key = "f1-ttl-orphan-delete-retry";
        String orphanId = "f1-ttl-O1";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("f1-ttl-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        createRetainedDynamicOrphan(gateway, cfg, store, key);
        assertTrue(box.deletedIds.isEmpty(), "FAILED_UNKNOWN must retain the dynamic orphan");

        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        box.failDeleteOnce.add(orphanId);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);
        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        assertEquals(List.of(orphanId), box.deletedIds);
        assertTrue(box.successfulDeletes.isEmpty(), "The injected TTL DELETE failure must be observed");
        assertTrue(store.rawGet(key).isEmpty());

        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retry.code());
        assertEquals(Boolean.FALSE, retry.data());
        assertEquals(List.of(orphanId, orphanId), box.deletedIds,
                "Release after a failed TTL DELETE must retry the retained dynamic orphan");
        assertEquals(List.of(orphanId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void uncertainTtlPrimaryDeleteSuccessDoesNotDeleteSameRetainedIdAgain() throws Exception {
        String key = "f2-uncertain-retained-primary";
        String retainedId = "f2-retained-1";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("f2-retained-");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        createRetainedDynamicOrphan(gateway, cfg, store, key);
        assertEquals(1, box.postSeq.get());
        assertTrue(box.deletedIds.isEmpty());

        // The retained dynamic B1 is also the expired primary record. The first post-eviction
        // Store lookup fails, so a successful primary DELETE must not make B1 retryable as an orphan.
        store.rawSet(key, runningRecord(retainedId, "jiuwenbox"));
        gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(1, box.postSeq.get(), "Adopting the expired B1 primary must not create B2");
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        store.armEvictGetFailure(key);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);

        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        int generationsAfterFirstEviction = gateway.trackedGenerationCount();
        assertEquals(List.of(retainedId), box.deletedIds);
        assertEquals(List.of(retainedId), box.successfulDeletes);
        assertTrue(store.rawGet(key).isEmpty());
        assertEquals(1, generationsAfterFirstEviction,
                "The failed Store lookup must leave one uncertain generation for reconciliation");

        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        int generationsAfterSecondEviction = gateway.trackedGenerationCount();
        assertEquals(0, generationsAfterSecondEviction,
                "Reconciliation must reclaim the fully resolved generation");
        assertEquals(List.of(retainedId), box.deletedIds,
                "A successful primary DELETE of retained B1 must not be attempted again as an orphan DELETE");
        assertEquals(List.of(retainedId), box.successfulDeletes);
    }

    @Test
    void uncertainTtlPrimaryDeleteSuccessSettlesAllCapturedKeysOnly() throws Exception {
        String firstKey = "ur2-first";
        String secondKey = "ur2-second";
        String controlKey = "ur2-control";
        String observerKey = "ur2-observer";
        String sharedId = "ur2-shared";
        String controlId = "ur2-other";
        String observerId = "ur2-observer-id";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("ur2-unused-");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        createRetainedDynamicOrphanWithId(gateway, cfg, store, box, firstKey, sharedId, 1);
        createRetainedDynamicOrphanWithId(gateway, cfg, store, box, secondKey, sharedId, 2);
        createRetainedDynamicOrphanWithId(gateway, cfg, store, box, controlKey, controlId, 3);
        store.rawSet(firstKey, runningRecord(sharedId, "jiuwenbox"));
        gateway.getOrCreateProvider(cfg, firstKey, "shell").get(5, TimeUnit.SECONDS);
        store.rawSet(observerKey, runningRecord(observerId, "jiuwenbox"));
        Object observerProvider = gateway.getOrCreateProvider(cfg, observerKey, "shell").get(5, TimeUnit.SECONDS);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        for (String key : List.of(firstKey, secondKey, controlKey)) {
            store.age(key, nowSec - 120.0d);
        }
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);

        store.failAllGets.set(true);
        CompletableFuture<Void> firstEviction;
        try {
            firstEviction = gateway.evictIdle(nowSec, ttlCfg);
        } finally {
            store.failAllGets.set(false);
        }
        firstEviction.get(5, TimeUnit.SECONDS);

        assertEquals(List.of(sharedId), box.deletedIds);
        assertEquals(List.of(sharedId), box.successfulDeletes);
        assertSame(observerProvider,
                gateway.getOrCreateProvider(cfg, observerKey, "shell").get(5, TimeUnit.SECONDS),
                "Settling captured retained entries must not detach an active provider");

        GatewayResponse controlRelease = gateway.releaseSandbox(controlKey, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), controlRelease.code());
        assertEquals(Boolean.FALSE, controlRelease.data());
        assertEquals(List.of(sharedId, controlId), box.deletedIds,
                "The non-matching retained entry must survive and remain independently compensable");

        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(sharedId, controlId), box.deletedIds,
                "One physical success must settle the captured objects under both matching keys");
        assertEquals(List.of(sharedId, controlId), box.successfulDeletes);
        assertEquals(1, gateway.trackedGenerationCount());
        assertReleaseOk(gateway, observerKey, "delete");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void uncertainTtlPrimaryDeleteSuccessPreservesLaterSameTupleObject() throws Exception {
        String key = "ur3-identity";
        String retainedId = "ur3-shared";
        String laterLiveId = "ur3-later-live";
        UncertainRetainedPrimaryFixture fixture = prepareUncertainRetainedPrimary(key, retainedId, false);
        CompletableFuture<Void> oldDelete = new CompletableFuture<>();
        fixture.retainedProvider().setNextDeleteFuture(oldDelete);

        CompletableFuture<Void> eviction = fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig());
        assertEquals(List.of(retainedId), fixture.retainedProvider().deletedIds);
        assertFalse(eviction.isDone(), "The old physical DELETE must still be in flight");

        fixture.store().rawSet(key, runningRecord("ur3-later-seed", C2_PROVIDER_TYPE));
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                fixture.activeProvider().publishReplacement(laterLiveId));
        fixture.store().armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                fixture.activeProvider().publishDynamicReplacement(retainedId));
        fixture.store().clearFaults();
        setRetainedCleanupForFixture(fixture.gateway(), key, false);
        C2ManagedProvider newerProvider = (C2ManagedProvider)
                fixture.gateway().getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.activeProvider(), retainedId, BASE_URL, true, true);

        oldDelete.complete(null);
        eviction.get(5, TimeUnit.SECONDS);
        setRetainedCleanupForFixture(fixture.gateway(), key, false);

        assertSame(newerProvider,
                fixture.gateway().getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS),
                "The old DELETE completion must not detach the newer provider");
        assertFalse(newerProvider.context.generationScope().isInvalidated(),
                "The old DELETE completion must not invalidate the newer generation");
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.activeProvider(), retainedId, BASE_URL, true, true);
        assertEquals(List.of(), fixture.activeProvider().deletedIds,
                "The later same-tuple object must survive the old DELETE completion");
        assertReleaseOk(fixture.gateway(), key, "delete");
        assertEquals(List.of(retainedId), fixture.activeProvider().deletedIds,
                "The later object must remain independently compensable by release");
        assertEquals(List.of(laterLiveId), newerProvider.deletedIds);
        assertEquals(List.of(retainedId), fixture.retainedProvider().deletedIds,
                "The old captured object must be physically deleted only once");
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    @Test
    void stalePublicDeleteCompletionPreservesLaterSameTupleDynamicObject() throws Exception {
        String key = "b1-public-identity";
        String retainedId = "b1-shared";
        String laterLiveId = "b1-later-live";
        UncertainRetainedPrimaryFixture fixture = prepareUncertainRetainedPrimary(key, retainedId, false);
        CompletableFuture<Void> oldDelete = new CompletableFuture<>();
        fixture.retainedProvider().setNextDeleteFuture(oldDelete);

        CompletableFuture<Void> publicDelete = fixture.gateway().deleteSandbox(
                runningRecord(retainedId, C2_PROVIDER_TYPE));
        assertEquals(List.of(retainedId), fixture.retainedProvider().deletedIds);
        assertFalse(publicDelete.isDone(), "The old public provider DELETE must still be in flight");

        // A committed later object settles P1's old ledger entry. P2 is then independently
        // created and retained as dynamic through a different provider after P1 was captured.
        fixture.store().rawSet(key, runningRecord("b1-later-seed", C2_PROVIDER_TYPE));
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                fixture.activeProvider().publishReplacement(laterLiveId));
        fixture.store().armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                fixture.activeProvider().publishDynamicReplacement(retainedId));
        fixture.store().clearFaults();
        setRetainedCleanupForFixture(fixture.gateway(), key, false);
        C2ManagedProvider newerProvider = (C2ManagedProvider)
                fixture.gateway().getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.activeProvider(), retainedId, BASE_URL, true, true);

        oldDelete.complete(null);
        publicDelete.get(5, TimeUnit.SECONDS);
        setRetainedCleanupForFixture(fixture.gateway(), key, false);

        assertSame(newerProvider,
                fixture.gateway().getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS),
                "The old public DELETE must not detach the newer provider");
        assertFalse(newerProvider.context.generationScope().isInvalidated(),
                "The old public DELETE must not invalidate the newer generation");
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.activeProvider(), retainedId, BASE_URL, true, true);
        assertEquals(List.of(), fixture.activeProvider().deletedIds,
                "Old P1 completion must not physically delete later P2");
        assertReleaseOk(fixture.gateway(), key, "delete");
        assertEquals(List.of(retainedId), fixture.activeProvider().deletedIds,
                "Later dynamic P2 must remain independently compensable after old P1 completion");
        assertEquals(List.of(retainedId), fixture.activeProvider().successfulDeletes);
        assertEquals(List.of(laterLiveId), newerProvider.deletedIds);
        assertEquals(List.of(retainedId), fixture.retainedProvider().deletedIds,
                "Old P1 must be physically deleted only once");
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    @Test
    void providerMatchedPublicDeleteSettlesCapturedIdentitiesBeforeEvictionExactlyOnce() throws Exception {
        String stableKey = "b1-provider-matched-stable";
        String laterKey = "b1-provider-matched-later";
        String nonProviderKey = "b1-final-only-captured-key";
        String sharedId = "b1-provider-matched-shared";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders stable = preparePublicDeleteMatchedKey(gateway, cfg, store, stableKey, sharedId);
        RetainedActiveProviders later = preparePublicDeleteMatchedKey(gateway, cfg, store, laterKey, sharedId);

        store.rawSet(nonProviderKey, runningRecord(nonProviderKey + "-seed", C2_PROVIDER_TYPE));
        C2ManagedProvider nonProviderCaptured = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, nonProviderKey, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                nonProviderCaptured.publishDynamicReplacement(sharedId));
        store.clearFaults();
        assertEquals(nonProviderKey + "-seed", store.rawHdel(nonProviderKey).orElseThrow().getSandboxId(),
                "The final-only key must be reclaimable after its captured identity is settled");

        CompletableFuture<Void> physicalDelete = new CompletableFuture<>();
        stable.capturedProvider().setNextDeleteFuture(physicalDelete);
        CompletableFuture<Void> publicDelete = gateway.deleteSandbox(runningRecord(sharedId, C2_PROVIDER_TYPE));
        assertEquals(List.of(sharedId), stable.capturedProvider().deletedIds);
        assertTrue(later.capturedProvider().deletedIds.isEmpty());
        assertTrue(nonProviderCaptured.deletedIds.isEmpty());
        assertFalse(publicDelete.isDone(), "The single public physical DELETE must still be in flight");

        // Replace the later key's captured non-dynamic C1 with a distinct dynamic C2 while
        // C1 is in the public snapshot. Reinstall an exact-tuple provider so completion must
        // use the provider-matched phase, not merely the final all-captured-keys phase.
        store.rawSet(laterKey, runningRecord(laterKey + "-temporary", C2_PROVIDER_TYPE));
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                later.activeProvider().publishDynamicReplacement(sharedId));
        store.clearFaults();
        store.rawSet(laterKey, runningRecord(sharedId, C2_PROVIDER_TYPE));
        C2ManagedProvider laterMatchedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, laterKey, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                gateway, laterKey, later.activeProvider(), sharedId, BASE_URL, true, true);

        List<List<String>> stableLedgerAtEviction = new ArrayList<>();
        List<List<String>> laterLedgerAtEviction = new ArrayList<>();
        stable.activeProvider().context.generationScope().setEvictionCleanup(
                () -> stableLedgerAtEviction.add(retainedSandboxIds(gateway, stableKey)));
        laterMatchedProvider.context.generationScope().setEvictionCleanup(
                () -> laterLedgerAtEviction.add(retainedSandboxIds(gateway, laterKey)));
        int getKeysBeforeCompletion = store.getKeys.size();

        physicalDelete.complete(null);
        publicDelete.get(5, TimeUnit.SECONDS);

        assertAll(
                () -> assertEquals(List.of(List.of()), stableLedgerAtEviction,
                        "The provider-matched captured identity must be settled before evictGeneration"),
                () -> assertEquals(List.of(List.of(sharedId)), laterLedgerAtEviction,
                        "Tuple cleanup in the provider-matched phase would remove the later C2 before eviction"),
                () -> assertTrue(stable.activeProvider().context.generationScope().isInvalidated(),
                        "The stable exact-tuple provider must genuinely reach the matched eviction branch"),
                () -> assertTrue(laterMatchedProvider.context.generationScope().isInvalidated(),
                        "The later exact-tuple provider must genuinely reach the matched eviction branch"),
                () -> assertEquals(
                        List.of(stableKey, stableKey, laterKey, stableKey, nonProviderKey),
                        store.getKeys.subList(getKeysBeforeCompletion, store.getKeys.size()),
                        "The exact reads prove Store-guarded reclaim; settledKeys guards ledger removal, "
                                + "while the final phase may repeat the non-destructive reclaim check"),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, stableKey)),
                () -> assertEquals(List.of(sharedId), retainedSandboxIds(gateway, laterKey)),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, nonProviderKey)),
                () -> assertEquals(2, gateway.trackedGenerationCount(),
                        "The stable Store record must block reclaim and the later C2 must block idle reclaim"));

        GatewayResponse nonProviderRetry = gateway.releaseSandbox(nonProviderKey, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), nonProviderRetry.code());
        assertEquals(Boolean.FALSE, nonProviderRetry.data());
        assertTrue(nonProviderCaptured.deletedIds.isEmpty(),
                "The final-phase captured key must be settled once without another compensation DELETE");

        assertReleaseOk(gateway, stableKey, "keep");
        assertEquals(1, gateway.trackedGenerationCount(),
                "Removing the stable Store record must release its Store-guarded generation");
        assertReleaseOk(gateway, laterKey, "delete");
        assertAll(
                () -> assertEquals(List.of(sharedId), stable.capturedProvider().deletedIds,
                        "The public operation must issue exactly one physical DELETE"),
                () -> assertEquals(List.of(sharedId), stable.capturedProvider().successfulDeletes),
                () -> assertTrue(later.capturedProvider().deletedIds.isEmpty(),
                        "The replaced C1 must not acquire another physical DELETE"),
                () -> assertEquals(List.of(sharedId), later.activeProvider().deletedIds,
                        "The later C2 must remain independently compensable exactly once"),
                () -> assertEquals(List.of(sharedId), later.activeProvider().successfulDeletes),
                () -> assertTrue(nonProviderCaptured.deletedIds.isEmpty()),
                () -> assertTrue(stable.activeProvider().deletedIds.isEmpty()),
                () -> assertTrue(laterMatchedProvider.deletedIds.isEmpty()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void delayedTtlOrphanStartupPreservesLaterSameTupleDynamicObject() throws Exception {
        String key = "b2-delayed-orphan-identity";
        String primaryId = "b2-expired-primary";
        String sharedOrphanId = "b2-shared-orphan";
        String laterLiveId = "b2-later-live";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanOneProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanOneProvider.publishDynamicReplacement(sharedOrphanId));
        store.clearFaults();
        assertEquals(primaryId, store.rawSandboxId(key));
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        setRetainedCleanupForFixture(gateway, key, false);
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                gateway, key, orphanOneProvider, sharedOrphanId, BASE_URL, true, true);
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        primaryProvider.setNextDeleteFuture(primaryDelete);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);

        CompletableFuture<Void> eviction = gateway.evictIdle(nowSec, ttlCfg);
        assertEquals(List.of(primaryId), primaryProvider.deletedIds);
        assertFalse(eviction.isDone(), "The expired-primary DELETE must precede and block O1 startup");
        assertTrue(orphanOneProvider.deletedIds.isEmpty(),
                "O1 must be captured but its DELETE must not have started");

        // While O1 is captured by the old TTL chain, create a distinct dynamic O2 with the
        // same external tuple through a later provider and a new managed double fault.
        store.rawSet(key, runningRecord(laterLiveId, C2_PROVIDER_TYPE));
        C2ManagedProvider orphanTwoProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanTwoProvider.publishDynamicReplacement(sharedOrphanId));
        store.clearFaults();
        assertEquals(laterLiveId, store.rawSandboxId(key));
        store.rawSet(key, runningRecord(laterLiveId, C2_PROVIDER_TYPE));
        setRetainedCleanupForFixture(gateway, key, false);
        C2ManagedProvider newerProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                gateway, key, orphanTwoProvider, sharedOrphanId, BASE_URL, true, true);

        primaryDelete.complete(null);
        eviction.get(5, TimeUnit.SECONDS);

        assertEquals(List.of(sharedOrphanId), orphanOneProvider.deletedIds,
                "The old TTL chain must settle captured O1 exactly once");
        assertTrue(orphanTwoProvider.deletedIds.isEmpty(),
                "O1 startup must not physically delete later O2");
        assertSame(newerProvider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS),
                "O1 startup must not detach the newer provider");
        assertFalse(newerProvider.context.generationScope().isInvalidated(),
                "O1 startup must not invalidate the newer generation");
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of(sharedOrphanId), orphanTwoProvider.deletedIds,
                "Later dynamic O2 must remain independently compensable after old O1 startup");
        assertEquals(List.of(sharedOrphanId), orphanTwoProvider.successfulDeletes);
        assertEquals(List.of(laterLiveId), newerProvider.deletedIds);
        assertEquals(List.of(primaryId), primaryProvider.successfulDeletes);
        assertEquals(List.of(sharedOrphanId), orphanOneProvider.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void uncertainTtlPrimaryDeleteFailedFutureKeepsStateForRetry() throws Exception {
        UncertainRetainedPrimaryFixture fixture =
                prepareUncertainRetainedPrimary("ur4-failed-future", "ur4-shared", true);
        IllegalStateException cause = new IllegalStateException("ur4 original delete failure");
        fixture.retainedProvider().setNextDeleteFuture(CompletableFuture.failedFuture(cause));

        CompletableFuture<Void> failedEviction = fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig());
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> failedEviction.get(5, TimeUnit.SECONDS));
        assertSame(cause, rootCause(failure));
        assertEquals(List.of("ur4-shared"), fixture.retainedProvider().deletedIds);
        assertEquals(List.of("ur4-shared"), fixture.retainedProvider().failedDeletes);
        assertTrue(fixture.retainedProvider().successfulDeletes.isEmpty());
        assertEquals(1, fixture.gateway().trackedGenerationCount());

        fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig()).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("ur4-shared", "ur4-shared"), fixture.retainedProvider().deletedIds,
                "The retained entry must survive the failed future and be retried");
        assertEquals(List.of("ur4-shared"), fixture.retainedProvider().successfulDeletes);
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    @Test
    void uncertainTtlPrimaryDeleteSynchronousThrowKeepsStateForRetry() throws Exception {
        UncertainRetainedPrimaryFixture fixture =
                prepareUncertainRetainedPrimary("ur5-sync-throw", "ur5-sync-shared", true);
        IllegalStateException cause = new IllegalStateException("ur5 synchronous delete failure");
        fixture.retainedProvider().throwOnNextDelete(cause);

        CompletableFuture<Void> failedEviction = fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig());
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> failedEviction.get(5, TimeUnit.SECONDS));
        assertSame(cause, rootCause(failure));
        assertEquals(List.of("ur5-sync-shared"), fixture.retainedProvider().deletedIds);
        assertTrue(fixture.retainedProvider().successfulDeletes.isEmpty());
        assertEquals(1, fixture.gateway().trackedGenerationCount());

        fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig()).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("ur5-sync-shared", "ur5-sync-shared"), fixture.retainedProvider().deletedIds,
                "A synchronous throw must not settle the retained entry");
        assertEquals(List.of("ur5-sync-shared"), fixture.retainedProvider().successfulDeletes);
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    @Test
    void uncertainTtlPrimaryDeleteNullFutureKeepsStateWithoutLauncherFallback() throws Exception {
        UncertainRetainedPrimaryFixture fixture =
                prepareUncertainRetainedPrimary("ur5-null-future", "ur5-null-shared", true);
        SlowPreDeployLauncher.reset();
        SandboxRegistry.registerLauncher("pre_deploy", SlowPreDeployLauncher.class);
        fixture.retainedProvider().returnNullOnNextDelete();

        CompletableFuture<Void> failedEviction = fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig());
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> failedEviction.get(5, TimeUnit.SECONDS));
        assertTrue(rootCause(failure) instanceof NullPointerException);
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get(),
                "A null provider future must not be treated as provider absence");
        assertEquals(List.of("ur5-null-shared"), fixture.retainedProvider().deletedIds);
        assertTrue(fixture.retainedProvider().successfulDeletes.isEmpty());
        assertEquals(1, fixture.gateway().trackedGenerationCount());

        fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig()).get(5, TimeUnit.SECONDS);
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get());
        assertEquals(List.of("ur5-null-shared", "ur5-null-shared"), fixture.retainedProvider().deletedIds,
                "A null future must not settle the retained entry");
        assertEquals(List.of("ur5-null-shared"), fixture.retainedProvider().successfulDeletes);
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    @Test
    void expiredRecordDeleteFailureMustKeepShortCircuitedDynamicOrphanRetryable() throws Exception {
        String key = "f1-ttl-short-circuit-orphan-retry";
        String orphanId = "f1-short-O1";
        String primaryId = "f1-short-primary";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("f1-short-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        createRetainedDynamicOrphan(gateway, cfg, store, key);
        store.rawSet(key, runningRecord(primaryId, "jiuwenbox"));
        setRetainedCleanupForFixture(gateway, key, false);
        Object primaryProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, (SandboxLifecycleProvider) primaryProvider,
                orphanId, BASE_URL, true, true);

        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        box.failDeleteOnce.add(primaryId);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);
        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        assertEquals(List.of(primaryId), box.deletedIds,
                "The expired-record failure must short-circuit the confirmed dynamic orphan");
        assertTrue(box.successfulDeletes.isEmpty());
        assertTrue(store.rawGet(key).isEmpty());

        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(primaryId, orphanId), box.deletedIds,
                "The next TTL cycle must attempt the orphan skipped by the earlier short circuit");
        assertEquals(List.of(orphanId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void successfulTtlOrphanCleanupLeavesNoResidualOrDuplicateDelete() throws Exception {
        String key = "f1-ttl-success-no-residual";
        String orphanId = "f1-success-O1";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("f1-success-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        createRetainedDynamicOrphan(gateway, cfg, store, key);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);

        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(orphanId), box.deletedIds);
        assertEquals(List.of(orphanId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(orphanId), box.deletedIds, "A successful orphan must not be restored");
        assertEquals(List.of(orphanId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void ttlCrossKeyFailureRestoresOnlyFailedAndSkippedSuffix() throws Exception {
        List<String> keys = List.of("a", "b", "c");
        List<String> orphanIds = List.of("f1-cross-O1", "f1-cross-O2", "f1-cross-O3");
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("f1-cross-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        for (String key : keys) {
            createRetainedDynamicOrphan(gateway, cfg, store, key);
        }
        double nowSec = System.currentTimeMillis() / 1000.0d;
        keys.forEach(key -> store.age(key, nowSec - 120.0d));
        box.failDeleteOnce.add(orphanIds.get(1));
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);

        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        assertEquals(orphanIds.subList(0, 2), box.deletedIds, "The third orphan must be short-circuited");
        assertEquals(orphanIds.subList(0, 1), box.successfulDeletes);
        assertEquals(2, gateway.trackedGenerationCount(), "Only failed and skipped keys must be restored");
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(orphanIds.get(0), orphanIds.get(1), orphanIds.get(1), orphanIds.get(2)),
                box.deletedIds, "The successful prefix must not be deleted again");
        assertEquals(orphanIds, box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void ttlExpiredOverlapSuccessIsNotRestoredWhenLaterExpiredDeleteFails() throws Exception {
        String firstKey = "f1-overlap-e1";
        String secondKey = "f1-overlap-e2";
        String firstId = "f1-overlap-O1";
        String secondId = "f1-overlap-E2";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("f1-overlap-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        createRetainedDynamicOrphan(gateway, cfg, store, firstKey);
        store.rawSet(firstKey, runningRecord(firstId, "jiuwenbox"));
        gateway.getOrCreateProvider(cfg, firstKey, "shell").get(5, TimeUnit.SECONDS);
        store.rawSet(secondKey, runningRecord(secondId, "jiuwenbox"));
        gateway.getOrCreateProvider(cfg, secondKey, "shell").get(5, TimeUnit.SECONDS);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(firstKey, nowSec - 120.0d);
        store.age(secondKey, nowSec - 120.0d);
        box.failDeleteOnce.add(secondId);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of(), 60);

        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        assertEquals(List.of(firstId, secondId), box.deletedIds);
        assertEquals(List.of(firstId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount(), "The overlapped E1 entry must stay removed");
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(firstId, secondId), box.deletedIds, "E1 must not be deleted again");
        assertEquals(List.of(firstId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void ttlConfirmedOverlapFailedFutureRestoresAndRetriesExactlyOnce() throws Exception {
        assertConfirmedOverlapDeleteFailureRestores(
                "ttl-t1-confirmed-failed-future", "ttl-t1-confirmed-failed-id", "failedFuture");
    }

    @Test
    void ttlConfirmedOverlapSynchronousThrowRestoresAndRetriesExactlyOnce() throws Exception {
        assertConfirmedOverlapDeleteFailureRestores(
                "ttl-t1-confirmed-sync-throw", "ttl-t1-confirmed-sync-id", "synchronousThrow");
    }

    @Test
    void ttlConfirmedOverlapNullFutureRestoresAndRetriesExactlyOnce() throws Exception {
        assertConfirmedOverlapDeleteFailureRestores(
                "ttl-t1-confirmed-null-future", "ttl-t1-confirmed-null-id", "nullFuture");
    }

    @Test
    void ttlConfirmedOverlapEarlierPrimaryFailureRestoresSkippedEntry() throws Exception {
        String firstKey = "a";
        String secondKey = "b";
        String firstId = "ttl-t1-earlier-primary-id";
        String overlapId = "ttl-t1-skipped-overlap-id";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        store.rawSet(firstKey, runningRecord(firstId, C2_PROVIDER_TYPE));
        C2ManagedProvider firstProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, firstKey, "shell").get(5, TimeUnit.SECONDS);
        RetainedActiveProviders overlap = prepareRetainedPrimaryOnGateway(
                gateway, cfg, store, secondKey, overlapId, true);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(firstKey, nowSec - 120.0d);
        store.age(secondKey, nowSec - 120.0d);
        firstProvider.failDeleteOnce.add(firstId);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);

        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        List<String> firstDeletesAfterFailure = List.copyOf(firstProvider.deletedIds);
        List<String> overlapDeletesAfterFailure = List.copyOf(overlap.capturedProvider().deletedIds);
        List<String> retainedAfterFailure = retainedSandboxIds(gateway, secondKey);
        int generationsAfterFailure = gateway.trackedGenerationCount();
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        System.out.println("TTL-T1-EARLIER firstAfterFailure=" + firstDeletesAfterFailure
                + ", overlapAfterFailure=" + overlapDeletesAfterFailure
                + ", retainedAfterFailure=" + retainedAfterFailure
                + ", firstFinal=" + firstProvider.deletedIds
                + ", overlapFinal=" + overlap.capturedProvider().deletedIds
                + ", overlapSuccess=" + overlap.capturedProvider().successfulDeletes
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertEquals(List.of(firstId), firstDeletesAfterFailure),
                () -> assertTrue(overlapDeletesAfterFailure.isEmpty(),
                        "The earlier primary failure must skip the overlapped primary DELETE"),
                () -> assertEquals(List.of(overlapId), retainedAfterFailure,
                        "The skipped confirmed overlap entry must retain retry ownership"),
                () -> assertEquals(1, generationsAfterFailure),
                () -> assertEquals(List.of(firstId), firstProvider.deletedIds,
                        "The generic earlier primary is outside retry scope and must not be deleted again"),
                () -> assertEquals(List.of(overlapId), overlap.capturedProvider().deletedIds,
                        "The skipped overlap entry must be retried exactly once"),
                () -> assertEquals(List.of(overlapId), overlap.capturedProvider().successfulDeletes),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void ttlConfirmedOverlapSuccessIsNotRestoredAfterLaterPrimaryFailure() throws Exception {
        String firstKey = "a";
        String secondKey = "b";
        String overlapId = "ttl-t1-success-overlap-id";
        String secondId = "ttl-t1-later-primary-id";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders overlap = prepareRetainedPrimaryOnGateway(
                gateway, cfg, store, firstKey, overlapId, true);
        store.rawSet(secondKey, runningRecord(secondId, C2_PROVIDER_TYPE));
        C2ManagedProvider secondProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, secondKey, "shell").get(5, TimeUnit.SECONDS);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(firstKey, nowSec - 120.0d);
        store.age(secondKey, nowSec - 120.0d);
        secondProvider.failDeleteOnce.add(secondId);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);

        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        List<String> deletesAfterFailure = List.copyOf(overlap.capturedProvider().deletedIds);
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        System.out.println("TTL-T1-SUCCESS overlapAfterFailure=" + deletesAfterFailure
                + ", overlapFinal=" + overlap.capturedProvider().deletedIds
                + ", laterFinal=" + secondProvider.deletedIds
                + ", retained=" + retainedSandboxIds(gateway, firstKey)
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertEquals(List.of(overlapId), deletesAfterFailure),
                () -> assertEquals(List.of(overlapId), overlap.capturedProvider().deletedIds,
                        "A successful overlap DELETE must not be restored by a later failure"),
                () -> assertEquals(List.of(overlapId), overlap.capturedProvider().successfulDeletes),
                () -> assertEquals(List.of(secondId), secondProvider.deletedIds),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, firstKey)),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void ttlUncertainPrimaryInFlightSecondEvictDoesNotDuplicateOrGhost() throws Exception {
        assertUncertainPrimaryInFlightDoesNotDuplicate("secondEvict");
    }

    @Test
    void ttlUncertainPrimaryInFlightEndpointReconcileDoesNotDuplicateOrGhost() throws Exception {
        assertUncertainPrimaryInFlightDoesNotDuplicate("endpointReconcile");
    }

    @Test
    void ttlUncertainPrimaryInFlightGetProviderDoesNotDuplicateOrGhost() throws Exception {
        assertUncertainPrimaryInFlightDoesNotDuplicate("getProvider");
    }

    @Test
    void ttlUncertainPrimaryInFlightReleaseDoesNotDuplicateOrGhost() throws Exception {
        assertUncertainPrimaryInFlightDoesNotDuplicate("release");
    }

    @Test
    void ttlOrphanInFlightSecondReconcileDoesNotDuplicate() throws Exception {
        String key = "ttl-t3-orphan-second-reconcile";
        String primaryId = "ttl-t3-reconcile-primary";
        String orphanId = "ttl-t3-reconcile-orphan";
        ConfirmedOrphanFixture fixture = prepareConfirmedOrphanDeleteInFlight(key, primaryId, orphanId);
        fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig()).get(5, TimeUnit.SECONDS);
        List<String> duringSecondReconcile = List.copyOf(fixture.orphanProvider().deletedIds);
        fixture.physicalDelete().complete(null);
        fixture.eviction().get(5, TimeUnit.SECONDS);
        fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig()).get(5, TimeUnit.SECONDS);
        System.out.println("TTL-T3-RECONCILE during=" + duringSecondReconcile
                + ", orphanFinal=" + fixture.orphanProvider().deletedIds
                + ", primaryFinal=" + fixture.primaryProvider().deletedIds
                + ", retained=" + retainedSandboxIds(fixture.gateway(), key)
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertEquals(List.of(orphanId), duringSecondReconcile),
                () -> assertEquals(List.of(orphanId), fixture.orphanProvider().deletedIds),
                () -> assertEquals(List.of(orphanId), fixture.orphanProvider().successfulDeletes),
                () -> assertEquals(List.of(primaryId), fixture.primaryProvider().deletedIds),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()));
    }

    @Test
    void ttlOrphanInFlightColdRecreateDoesNotDeleteNewGeneration() throws Exception {
        String key = "ttl-t3-orphan-cold-recreate";
        String primaryId = "ttl-t3-recreate-primary";
        String orphanId = "ttl-t3-recreate-orphan";
        ConfirmedOrphanFixture fixture = prepareConfirmedOrphanDeleteInFlight(key, primaryId, orphanId);
        C2ManagedProvider recreated = (C2ManagedProvider) fixture.gateway()
                .getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(key, fixture.store().rawSandboxId(key));
        List<String> duringRecreate = List.copyOf(fixture.orphanProvider().deletedIds);
        fixture.physicalDelete().complete(null);
        fixture.eviction().get(5, TimeUnit.SECONDS);
        assertSame(recreated, fixture.gateway()
                .getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS));
        assertFalse(recreated.context.generationScope().isInvalidated());
        assertReleaseOk(fixture.gateway(), key, "delete");
        System.out.println("TTL-T3-RECREATE during=" + duringRecreate
                + ", orphanFinal=" + fixture.orphanProvider().deletedIds
                + ", primaryFinal=" + fixture.primaryProvider().deletedIds
                + ", recreatedFinal=" + recreated.deletedIds
                + ", retained=" + retainedSandboxIds(fixture.gateway(), key)
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertEquals(List.of(orphanId), duringRecreate),
                () -> assertEquals(List.of(orphanId), fixture.orphanProvider().deletedIds),
                () -> assertEquals(List.of(orphanId), fixture.orphanProvider().successfulDeletes),
                () -> assertEquals(List.of(primaryId), fixture.primaryProvider().deletedIds),
                () -> assertEquals(List.of(key), recreated.deletedIds,
                        "Only the explicit new-generation release may delete the recreated sandbox"),
                () -> assertEquals(List.of(key), recreated.successfulDeletes),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()));
    }

    @Test
    void ttlOrphanInFlightReleaseDoesNotDuplicateOrCreateGhostRetry() throws Exception {
        String key = "ttl-t3-orphan-release";
        String primaryId = "ttl-t3-release-primary";
        String orphanId = "ttl-t3-release-orphan";
        ConfirmedOrphanFixture fixture = prepareConfirmedOrphanDeleteInFlight(key, primaryId, orphanId);
        GatewayResponse release = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        List<String> duringRelease = List.copyOf(fixture.orphanProvider().deletedIds);
        fixture.physicalDelete().complete(null);
        fixture.eviction().get(5, TimeUnit.SECONDS);
        GatewayResponse secondRelease = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("TTL-T3-RELEASE during=" + duringRelease
                + ", orphanFinal=" + fixture.orphanProvider().deletedIds
                + ", primaryFinal=" + fixture.primaryProvider().deletedIds
                + ", retained=" + retainedSandboxIds(fixture.gateway(), key)
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), release.code()),
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), secondRelease.code()),
                () -> assertEquals(List.of(orphanId), duringRelease),
                () -> assertEquals(List.of(orphanId), fixture.orphanProvider().deletedIds),
                () -> assertEquals(List.of(orphanId), fixture.orphanProvider().successfulDeletes),
                () -> assertEquals(List.of(primaryId), fixture.primaryProvider().deletedIds),
                () -> assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key)),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()));
    }

    @Test
    void ttlCrossKeySameTupleDynamicOrphansUseOnePhysicalDeleteAndReclaimBoth() throws Exception {
        List<String> keys = List.of("a", "b");
        String sharedId = "ttl-x3-shared-orphan";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders first = prepareDynamicOrphanOnGateway(
                gateway, cfg, store, keys.get(0), "ttl-x3-primary-a", sharedId);
        RetainedActiveProviders second = prepareDynamicOrphanOnGateway(
                gateway, cfg, store, keys.get(1), "ttl-x3-primary-b", sharedId);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        for (String key : keys) {
            store.age(key, nowSec - 120.0d);
        }
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        Object firstRetainedIdentity = soleRetainedDelete(gateway, keys.get(0));
        Object secondRetainedIdentity = soleRetainedDelete(gateway, keys.get(1));
        assertNotSame(firstRetainedIdentity, secondRetainedIdentity,
                "The two keys must own distinct RetainedDelete objects");
        assertTrue(retainedDeleteBoolean(firstRetainedIdentity, "isNewlyCreatedDynamic"));
        assertTrue(retainedDeleteBoolean(secondRetainedIdentity, "isNewlyCreatedDynamic"));
        IllegalStateException duplicateFailure = new IllegalStateException("non-idempotent duplicate DELETE rejected");
        second.capturedProvider().setNextDeleteFuture(CompletableFuture.failedFuture(duplicateFailure));

        Throwable firstFailure = null;
        try {
            gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            firstFailure = failure;
        }
        if (firstFailure != null) {
            assertSame(duplicateFailure, rootCause(firstFailure));
        }
        Throwable observedFirstFailure = firstFailure;
        List<String> eventsAfterFirstSweep = List.copyOf(C2ManagedProvider.DELETE_EVENTS);
        List<List<String>> retainedAfterFirstSweep = keys.stream()
                .map(key -> retainedSandboxIds(gateway, key)).toList();
        int generationsAfterFirstSweep = gateway.trackedGenerationCount();
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        List<String> finalEvents = List.copyOf(C2ManagedProvider.DELETE_EVENTS);
        long sharedAttempts = finalEvents.stream().filter(sharedId::equals).count();
        long sharedSuccesses = (first.capturedProvider().successfulDeletes.size()
                + second.capturedProvider().successfulDeletes.size());
        System.out.println("TTL-X3 eventsAfterFirstSweep=" + eventsAfterFirstSweep
                + ", firstFailure=" + observedFirstFailure
                + ", retainedAfterFirstSweep=" + retainedAfterFirstSweep
                + ", generationsAfterFirstSweep=" + generationsAfterFirstSweep
                + ", firstDeletes=" + first.capturedProvider().deletedIds
                + ", firstSuccess=" + first.capturedProvider().successfulDeletes
                + ", secondDeletes=" + second.capturedProvider().deletedIds
                + ", secondSuccess=" + second.capturedProvider().successfulDeletes
                + ", secondFailed=" + second.capturedProvider().failedDeletes
                + ", finalEvents=" + finalEvents
                + ", finalGenerations=" + gateway.trackedGenerationCount());
        assertAll(
                () -> assertEquals(null, observedFirstFailure,
                        "One physical tuple DELETE must settle both identities without a duplicate-driven failure"),
                () -> assertEquals(List.of("ttl-x3-primary-a", "ttl-x3-primary-b", sharedId),
                        eventsAfterFirstSweep,
                        "The sweep must issue only one physical DELETE for the shared dynamic tuple"),
                () -> assertEquals(List.of(List.of(), List.of()), retainedAfterFirstSweep),
                () -> assertEquals(0, generationsAfterFirstSweep),
                () -> assertEquals(List.of(sharedId), first.capturedProvider().deletedIds),
                () -> assertEquals(List.of(), second.capturedProvider().deletedIds,
                        "The second retained identity must be settled by the first physical DELETE"),
                () -> assertTrue(second.capturedProvider().failedDeletes.isEmpty()),
                () -> assertEquals(1L, sharedAttempts),
                () -> assertEquals(1L, sharedSuccesses),
                () -> assertEquals(List.of("ttl-x3-primary-a"), first.activeProvider().deletedIds),
                () -> assertEquals(List.of("ttl-x3-primary-b"), second.activeProvider().deletedIds),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void ttlUncertainOnlyWithoutStoreRecordDoesNotStarveBehindUnrelatedExpiredRecords() throws Exception {
        String key = "ttl-t4-uncertain-only";
        String primaryId = "ttl-t4-primary";
        String orphanId = "ttl-t4-orphan";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders providers = prepareDynamicOrphanOnGateway(
                gateway, cfg, store, key, primaryId, orphanId);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        providers.capturedProvider().failDeleteOnce.add(orphanId);
        assertEvictIdleDeleteFailure(gateway.evictIdle(nowSec, ttlCfg));
        assertFalse(generationBoolean(gateway, key, "hasStoreRecord"));
        assertTrue(generationBoolean(gateway, key, "isStoreVerificationRequired"));
        assertEquals(List.of(orphanId), retainedSandboxIds(gateway, key));

        List<List<String>> attemptsPerNoisyCycle = new ArrayList<>();
        List<String> noiseSuccessfulDeletes = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            String noiseKey = key + "-noise-" + index;
            String noiseId = "ttl-t4-noise-id-" + index;
            store.rawSet(noiseKey, runningRecord(noiseId, C2_PROVIDER_TYPE));
            C2ManagedProvider noiseProvider = (C2ManagedProvider)
                    gateway.getOrCreateProvider(cfg, noiseKey, "shell").get(5, TimeUnit.SECONDS);
            store.age(noiseKey, nowSec - 120.0d);
            gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
            attemptsPerNoisyCycle.add(List.copyOf(providers.capturedProvider().deletedIds));
            noiseSuccessfulDeletes.addAll(noiseProvider.successfulDeletes);
            assertEquals(List.of(orphanId, orphanId), providers.capturedProvider().deletedIds,
                    "The first noisy sweep retries O successfully; later sweeps add no O DELETE");
            assertEquals(List.of(), retainedSandboxIds(gateway, key));
            assertEquals(0, gateway.trackedGenerationCount(),
                    "Successful O and noise cleanup must settle and reclaim their generations");
        }

        List<List<String>> attemptsBeforeAlternate = attemptsPerNoisyCycle.stream().map(List::copyOf).toList();
        List<String> finalNoiseSuccessfulDeletes = List.copyOf(noiseSuccessfulDeletes);
        assertEquals(List.of(orphanId, orphanId), providers.capturedProvider().deletedIds);
        assertEquals(List.of(orphanId), providers.capturedProvider().failedDeletes);
        assertEquals(List.of(orphanId), providers.capturedProvider().successfulDeletes);
        C2ManagedProvider alternateProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(2, providers.capturedProvider().deletedIds.size(),
                "Alternate acquisition must not issue a third O DELETE after noisy-sweep settlement");
        assertEquals(List.of(orphanId), providers.capturedProvider().successfulDeletes);
        assertReleaseOk(gateway, key, "delete");
        System.out.println("TTL-T4 attemptsPerNoisyCycle=" + attemptsBeforeAlternate
                + ", finalOrphanDeletes=" + providers.capturedProvider().deletedIds
                + ", orphanSuccess=" + providers.capturedProvider().successfulDeletes
                + ", noiseSuccess=" + finalNoiseSuccessfulDeletes
                + ", alternatePrimaryDeletes=" + alternateProvider.deletedIds
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertEquals(List.of("ttl-t4-noise-id-0", "ttl-t4-noise-id-1", "ttl-t4-noise-id-2"),
                        finalNoiseSuccessfulDeletes),
                () -> assertEquals(List.of(key), alternateProvider.deletedIds),
                () -> assertEquals(List.of(
                                List.of(orphanId, orphanId),
                                List.of(orphanId, orphanId),
                                List.of(orphanId, orphanId)),
                        attemptsBeforeAlternate,
                        "The first noisy sweep retries O once and later sweeps must not duplicate it"),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void ttlSequentialOrphanSyncThrowAtSecondRestoresCrossKeySuffix() throws Exception {
        assertSequentialOrphanFailureRestoresCrossKeySuffix("synchronousThrow");
    }

    @Test
    void ttlSequentialOrphanNullFutureAtSecondRestoresCrossKeySuffix() throws Exception {
        assertSequentialOrphanFailureRestoresCrossKeySuffix("nullFuture");
    }

    @Test
    void staleCleanupCompletesBeforeDynamicVisibilityAndCannotDeleteReusedPin() throws Exception {
        String key = "b1-reused-pin-stale-cleanup";
        String pinA = "pin-A";
        String dynamicB = "dyn-1";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        CountDownLatch dynamicExecuted = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("dyn-")
                .gateDelete(pinA, deleteEntered, releaseDelete, 15L)
                .watchSuccessfulExecution(dynamicB, dynamicExecuted);
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("sandbox_id", pinA));
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        execShellOk(gateway, cfg, key);
        assertEquals(pinA, store.get(key).orElseThrow().getSandboxId());
        box.fail404Once.add(pinA);

        CompletableFuture<GatewayResponse> leader = gateway.handleRequest(cfg, shellReq(key));
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS),
                "The old leader must reach its gated stale DELETE of pin-A");
        CompletableFuture<GatewayResponse> waiter = gateway.handleRequest(cfg, shellReq(key));
        try {
            assertEquals(dynamicB, store.get(key).orElseThrow().getSandboxId(),
                    "Dynamic B must use the real Store-first publication path before stale cleanup");
            assertEquals(1, dynamicExecuted.getCount(),
                    "Dynamic B must not execute while stale pin-A cleanup is blocked");
        } finally {
            releaseDelete.countDown();
        }
        assertShellOk(leader.get(5, TimeUnit.SECONDS));
        assertTrue(dynamicExecuted.await(5, TimeUnit.SECONDS));
        assertShellOk(waiter.get(5, TimeUnit.SECONDS));
        assertEquals(dynamicB, store.get(key).orElseThrow().getSandboxId());

        assertReleaseOk(gateway, key, "delete");
        execShellOk(gateway, cfg, key);
        assertEquals(pinA, store.get(key).orElseThrow().getSandboxId(),
                "The new generation must adopt and execute the launcher pin again");

        List<String> orderedEvents = List.copyOf(box.events);
        int staleDeleteCompleted = orderedEvents.indexOf("delete-succeeded:" + pinA);
        int dynamicExecution = orderedEvents.indexOf("exec:" + dynamicB + ":200");
        int newGenerationPinExecution = orderedEvents.lastIndexOf("exec:" + pinA + ":200");
        System.out.println("B1_GATEWAY reused-pin events=" + orderedEvents
                + " staleDeleteCompleted=" + staleDeleteCompleted
                + " dynamicExecution=" + dynamicExecution
                + " newGenerationPinExecution=" + newGenerationPinExecution);
        assertTrue(staleDeleteCompleted >= 0, "The stale pin-A DELETE must complete");
        assertTrue(dynamicExecution > staleDeleteCompleted,
                "Dynamic B must not execute before stale pin-A cleanup completes: " + orderedEvents);
        assertTrue(newGenerationPinExecution > staleDeleteCompleted,
                "The reused pin must not execute before its stale DELETE completes: " + orderedEvents);
        assertEquals(1, orderedEvents.stream().filter(("delete-succeeded:" + pinA)::equals).count(),
                "Stale pin-A must be deleted exactly once");
    }

    @Test
    void releaseGetterToDetachIsAtomicWithManagedFlight() throws Exception {
        String key = "b1-getter-detach-toctou";
        String originalId = "b1-snapshot-A";
        String lateReplacementId = "b1-late-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord(originalId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        CountDownLatch publishAttempted = new CountDownLatch(1);
        C2ManagedProvider.gateNextGetSandboxId(getterEntered, releaseGetter);
        CompletableFuture<GatewayResponse> release = CompletableFuture.supplyAsync(
                () -> gateway.releaseSandbox(key, "delete").join(), executor);
        assertTrue(getterEntered.await(5, TimeUnit.SECONDS));

        CompletableFuture<SandboxLifecycleProvider.PublishOutcome> publish = CompletableFuture.supplyAsync(() -> {
            publishAttempted.countDown();
            return provider.publishReplacement(lateReplacementId);
        }, executor);
        assertTrue(publishAttempted.await(5, TimeUnit.SECONDS));
        SandboxLifecycleProvider.PublishOutcome earlyOutcome = null;
        try {
            earlyOutcome = publish.get(1, TimeUnit.SECONDS);
        } catch (TimeoutException ignored) {
            // The scope monitor must hold this flight until the release detaches atomically.
        } finally {
            releaseGetter.countDown();
        }

        assertEquals(StatusCode.SUCCESS.getCode(), release.get(5, TimeUnit.SECONDS).code());
        assertEquals(SandboxLifecycleProvider.PublishOutcome.REJECTED, publish.get(5, TimeUnit.SECONDS));
        assertEquals(null, earlyOutcome,
                "A managed flight must not commit between the getter snapshot and release detach");
        assertEquals(List.of(originalId), provider.deletedIds,
                "Release must delete the same generation observed by its one-shot getter");
        assertTrue(store.get(key).isEmpty());
    }

    @Test
    void directReleaseWaitsForPublishedReplacementCleanupBeforeReusingPin() throws Exception {
        String key = "b1-direct-release-published-b";
        String pinA = "direct-pin-A";
        String dynamicB = "direct-dyn-1";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        CountDownLatch dynamicPublication = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("direct-dyn-")
                .gateDelete(pinA, deleteEntered, releaseDelete, 15L);
        FaultStore store = new FaultStore();
        store.setObserver = record -> {
            box.events.add("publish:" + record.getSandboxId());
            if (dynamicB.equals(record.getSandboxId())) {
                dynamicPublication.countDown();
            }
        };
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("sandbox_id", pinA));
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        execShellOk(gateway, cfg, key);
        box.fail404Once.add(pinA);
        CompletableFuture<GatewayResponse> oldLeader = gateway.handleRequest(cfg, shellReq(key));
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS),
                "The old leader must reach its gated stale DELETE of pin-A");
        assertTrue(dynamicPublication.await(5, TimeUnit.SECONDS),
                "B must commit through the real Store-first publication path before this test proceeds");
        assertEquals(dynamicB, store.rawSandboxId(key),
                "This regression specifically requires B to be published while stale A cleanup is blocked");

        CompletableFuture<GatewayResponse> directRelease = CompletableFuture.supplyAsync(
                () -> gateway.releaseSandbox(key, "delete").join(), executor);
        GatewayResponse earlyRelease = getIfCompletedBeforeCleanup(directRelease);
        boolean releaseOvertookCleanup = earlyRelease != null;
        try {
            if (releaseOvertookCleanup) {
                assertEquals(StatusCode.SUCCESS.getCode(), earlyRelease.code());
                execShellOk(gateway, cfg, key);
                assertEquals(pinA, store.rawSandboxId(key),
                        "The unsafe path must execute the reused pin before the old cleanup is released");
            }
        } finally {
            releaseDelete.countDown();
        }
        GatewayResponse released = releaseOvertookCleanup
                ? earlyRelease : directRelease.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), released.code());
        assertShellOk(oldLeader.get(5, TimeUnit.SECONDS));
        if (!releaseOvertookCleanup) {
            execShellOk(gateway, cfg, key);
        }

        List<String> orderedEvents = List.copyOf(box.events);
        int staleDeleteCompleted = orderedEvents.indexOf("delete-succeeded:" + pinA);
        int dynamicPublished = orderedEvents.indexOf("publish:" + dynamicB);
        int newGenerationPinExecution = orderedEvents.lastIndexOf("exec:" + pinA + ":200");
        System.out.println("B1_DIRECT_PUBLISHED_B events=" + orderedEvents
                + " releaseOvertookCleanup=" + releaseOvertookCleanup
                + " staleDeleteCompleted=" + staleDeleteCompleted
                + " dynamicPublished=" + dynamicPublished
                + " newGenerationPinExecution=" + newGenerationPinExecution);
        assertTrue(dynamicPublished >= 0 && dynamicPublished < staleDeleteCompleted,
                "The test must retain the published-B/blocked-old-A interleaving: " + orderedEvents);
        assertTrue(newGenerationPinExecution > staleDeleteCompleted,
                "The new generation must not execute reused pin-A before its stale DELETE completes: "
                        + orderedEvents);
        assertFalse(releaseOvertookCleanup,
                "Direct release must wait for the installed provider's current create/cleanup flight");
        assertEquals(1, orderedEvents.stream().filter(("delete-succeeded:" + pinA)::equals).count(),
                "Stale pin-A must be deleted exactly once");
    }

    @Test
    void dynamicSlowPostReleaseWinsRejectsAndCompensatesBeforeOldPinReuse() throws Exception {
        String key = "b1-direct-release-pre-publish-a";
        String pinA = "pre-publish-pin-A";
        String dynamicB = "pre-publish-dyn-B";
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch releaseCreate = new CountDownLatch(1);
        MockJiuwenBox box = new MockJiuwenBox("pre-publish-dyn-")
                .gatePost(1, dynamicB, createEntered, releaseCreate, 15L);
        FaultStore store = new FaultStore();
        store.setObserver = record -> box.events.add("publish:" + record.getSandboxId());
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("sandbox_id", pinA));
        cfg.getParams().put("_ojw_recreate_retry_delay_ms", 0L);

        execShellOk(gateway, cfg, key);
        box.fail404Once.add(pinA);
        CompletableFuture<GatewayResponse> oldLeader = gateway.handleRequest(cfg, shellReq(key));
        assertTrue(createEntered.await(5, TimeUnit.SECONDS),
                "The old provider must be inside POST B before its Store publication");
        assertEquals(pinA, store.rawSandboxId(key),
                "This regression specifically requires old A to remain published before B commits");

        CompletableFuture<GatewayResponse> directRelease = CompletableFuture.supplyAsync(
                () -> gateway.releaseSandbox(key, "delete").join(), executor);
        GatewayResponse released = directRelease.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), released.code(),
                "Dynamic POST must stay outside the scope so release can win without polling or waiting");
        execShellOk(gateway, cfg, key);
        assertEquals(pinA, store.rawSandboxId(key));
        try {
            releaseCreate.countDown();
            assertShellCmdFailed(oldLeader.get(5, TimeUnit.SECONDS),
                    "The late dynamic publish must be rejected by the release fence");
        } finally {
            releaseCreate.countDown();
        }

        List<String> orderedEvents = List.copyOf(box.events);
        int dynamicPublished = orderedEvents.indexOf("publish:" + dynamicB);
        int releaseDeleteCompleted = orderedEvents.indexOf("delete-succeeded:" + pinA);
        int compensationCompleted = orderedEvents.indexOf("delete-succeeded:" + dynamicB);
        int newGenerationPinExecution = orderedEvents.lastIndexOf("exec:" + pinA + ":200");
        System.out.println("B1_DYNAMIC_PRE_PUBLISH_A events=" + orderedEvents
                + " dynamicPublished=" + dynamicPublished
                + " releaseDeleteCompleted=" + releaseDeleteCompleted
                + " compensationCompleted=" + compensationCompleted
                + " newGenerationPinExecution=" + newGenerationPinExecution);
        assertEquals(-1, dynamicPublished,
                "A dynamic candidate created after release wins must never commit to the old Store generation");
        assertTrue(releaseDeleteCompleted >= 0);
        assertTrue(compensationCompleted > newGenerationPinExecution,
                "Unblocking the old POST must compensate dynamic B without deleting reused pin-A again");
        assertTrue(newGenerationPinExecution > releaseDeleteCompleted,
                "A subsequent generation must not execute reused A before release cleanup completes");
        assertEquals(1, orderedEvents.stream().filter(("delete-succeeded:" + pinA)::equals).count(),
                "The rejected dynamic flight must not run stale-A cleanup");
    }

    private static GatewayResponse getIfCompletedBeforeCleanup(
            CompletableFuture<GatewayResponse> release) throws Exception {
        try {
            return release.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException ignored) {
            return null;
        }
    }

    @Test
    void releaseWaitReplaysSameKeyCustomGetterFailureOnceAndAllowsRetry() throws Exception {
        String key = "b1-custom-getter-failure";
        SandboxRegistry.registerProvider("blocking_lifecycle", "shell", BlockingGetterLifecycleProvider.class);
        BlockingGetterLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord("custom-unrelated-id", "blocking_lifecycle"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig("blocking_lifecycle");
        gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        BlockingGetterLifecycleProvider.blockAndThrowNextGetId(
                getterEntered, releaseGetter, new IllegalStateException("same-key getter failure"));

        CompletableFuture<GatewayResponse> release = CompletableFuture.supplyAsync(
                () -> gateway.releaseSandbox(key, "delete").join(), executor);
        assertTrue(getterEntered.await(5, TimeUnit.SECONDS));
        releaseGetter.countDown();
        GatewayResponse failed = release.get(5, TimeUnit.SECONDS);

        assertNotEquals(StatusCode.SUCCESS.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertEquals("same-key getter failure", failed.message());
        assertEquals(1, BlockingGetterLifecycleProvider.GET_ID_CALLS.get(),
                "The pre-release wait must replay its captured result, not invoke a one-shot getter twice");
        assertEquals("custom-unrelated-id", store.get(key).orElseThrow().getSandboxId());

        GatewayResponse retried = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), retried.code());
        assertEquals(2, BlockingGetterLifecycleProvider.GET_ID_CALLS.get());
        assertTrue(store.get(key).isEmpty());
    }

    @Test
    void failedMissingRecordOrphanDeleteRemainsRetryableOnThirdRelease() throws Exception {
        String key = "b2-third-release-retries-orphan";
        String adoptedId = "b2-A";
        String orphanId = "b2-O1";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("b2-O");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        store.armPreWriteDoubleFault();
        GatewayResponse failedCreate = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(failedCreate);
        assertEquals(null, store.rawSandboxId(key));
        assertTrue(box.deletedIds.isEmpty(), "FAILED_UNKNOWN must retain, not blind-delete, the orphan");

        store.rawSet(key, runningRecord(orphanId, "jiuwenbox"));
        store.rawSet(key, runningRecord(adoptedId, "jiuwenbox"));
        setRetainedCleanupForFixture(gateway, key, false);
        Object adoptedProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, (SandboxLifecycleProvider) adoptedProvider,
                orphanId, BASE_URL, true, true);
        assertEquals(1, box.postSeq.get(), "Adopting primary A must not create another sandbox");
        box.failDeleteOnce.add(orphanId);

        GatewayResponse firstRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), firstRelease.code());
        assertEquals(Boolean.FALSE, firstRelease.data());
        assertEquals(List.of(adoptedId, orphanId), box.deletedIds);
        assertEquals(List.of(adoptedId), box.successfulDeletes);
        assertTrue(store.rawGet(key).isEmpty());

        box.failDeleteOnce.add(orphanId);
        GatewayResponse secondRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), secondRelease.code());
        assertEquals(Boolean.FALSE, secondRelease.data());
        assertEquals("Sandbox record not found", secondRelease.message());
        assertEquals(List.of(adoptedId, orphanId, orphanId), box.deletedIds,
                "The second missing-record release must make the second O attempt");
        assertEquals(List.of(adoptedId), box.successfulDeletes,
                "Both injected O DELETEs must fail");

        GatewayResponse thirdRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), thirdRelease.code());
        assertEquals(Boolean.FALSE, thirdRelease.data());
        assertEquals("Sandbox record not found", thirdRelease.message());
        assertEquals(List.of(adoptedId, orphanId, orphanId, orphanId), box.deletedIds,
                "The third release must retry O after the second missing-record DELETE failure");
        assertEquals(List.of(adoptedId, orphanId), box.successfulDeletes,
                "O may leave retry state only after its own successful DELETE");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void failedPostPublishBestEffortOrphanDeleteIsRetriedByLaterRelease() throws Exception {
        String key = "b2b-publish-retains-failed-orphan";
        String seedId = "b2b-seed-A";
        String orphanId = "b2b-O";
        String replacementId = "b2b-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        assertEquals(seedId, store.rawSandboxId(key));
        assertTrue(orphanProvider.deletedIds.isEmpty(),
                "The pre-write/read-back double fault must retain O without a blind DELETE");

        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        setRetainedCleanupForFixture(gateway, key, false);
        C2ManagedProvider replacementProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, orphanProvider, orphanId, BASE_URL, true, true);
        orphanProvider.failDeleteOnce.add(orphanId);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                replacementProvider.publishDynamicReplacement(replacementId));
        assertEquals(replacementId, store.rawSandboxId(key));
        assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                "Successful B publish must make the first best-effort O attempt");
        assertEquals(List.of(orphanId), orphanProvider.failedDeletes,
                "The first post-publish O DELETE must complete exceptionally");

        GatewayResponse release = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), release.code());
        assertEquals(Boolean.TRUE, release.data());
        assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds,
                "A later release must retry O after its failed post-publish best-effort DELETE");
        assertEquals(List.of(orphanId), orphanProvider.failedDeletes);
        assertEquals(List.of(orphanId), orphanProvider.successfulDeletes);
        assertEquals(List.of(replacementId), replacementProvider.deletedIds);
        assertEquals(List.of(replacementId), replacementProvider.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void restoredOrphanDuringPrimaryDeleteSurvivesSuccessfulReleaseAndRetriesOnce() throws Exception {
        String key = "a1-restored-orphan-during-primary-delete";
        String seedId = "a1-seed-A";
        String orphanId = "a1-O";
        String replacementId = "a1-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        assertEquals(seedId, store.rawSandboxId(key));
        assertTrue(orphanProvider.deletedIds.isEmpty(),
                "The double fault must retain O without a blind DELETE");

        CompletableFuture<Void> firstOrphanDelete = new CompletableFuture<>();
        orphanProvider.setNextDeleteFuture(firstOrphanDelete);
        C2ManagedProvider replacementProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                replacementProvider.publishDynamicReplacement(replacementId));
        assertEquals(replacementId, store.rawSandboxId(key));
        assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                "Publishing B must remove O from the snapshot and start its best-effort DELETE");
        assertTrue(orphanProvider.successfulDeletes.isEmpty());
        assertTrue(orphanProvider.failedDeletes.isEmpty(),
                "O's first DELETE must still be blocked when B release starts");

        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        replacementProvider.setNextDeleteFuture(primaryDelete);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone(), "B's controlled primary DELETE must keep release in flight");
        assertEquals(List.of(replacementId), replacementProvider.deletedIds,
                "The release must have captured B and started exactly one primary DELETE");

        firstOrphanDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        assertEquals(List.of(orphanId), orphanProvider.failedDeletes,
                "The O failure callback must run while B's primary DELETE is blocked");
        assertFalse(release.isDone(), "O's callback must not complete B release");
        primaryDelete.complete(null);
        GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
        assertEquals(Boolean.TRUE, releaseResponse.data());
        assertEquals(List.of(replacementId), replacementProvider.successfulDeletes,
                "B must complete successfully exactly once");

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertAll(
                () -> assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds,
                        "O's restored retry ownership must survive B success and be retried later"),
                () -> assertEquals(List.of(orphanId), orphanProvider.failedDeletes),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes,
                        "O must not leave retry ownership without exactly one successful DELETE"),
                () -> assertEquals(List.of(replacementId), replacementProvider.deletedIds,
                        "Successful B must not be deleted again"),
                () -> assertEquals(List.of(replacementId), replacementProvider.successfulDeletes),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void successfulReleaseSettlesOnlyCapturedPrimaryIdentityWithLaterSameTupleRestore() throws Exception {
        assertReleasePrimaryIdentitySettlementWithLaterRestore(false);
    }

    @Test
    void primarySuccessErrorSettlesOnlyCapturedPrimaryIdentityWithLaterSameTupleRestore() throws Exception {
        assertReleasePrimaryIdentitySettlementWithLaterRestore(true);
    }

    private static void assertReleasePrimaryIdentitySettlementWithLaterRestore(
            boolean failCapturedOrphan) throws Exception {
        String key = "a1-combined-primary-identity-" + failCapturedOrphan;
        String seedId = key + "-seed";
        String primaryId = key + "-primary";
        String intermediateId = key + "-intermediate";
        String orphanId = key + "-orphan";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider laterPrimaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                laterPrimaryProvider.publishDynamicReplacement(primaryId));
        store.clearFaults();

        CompletableFuture<Void> laterPrimaryDelete = new CompletableFuture<>();
        laterPrimaryProvider.setNextDeleteFuture(laterPrimaryDelete);
        C2ManagedProvider capturedPrimaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                capturedPrimaryProvider.publishDynamicReplacement(intermediateId));
        assertEquals(List.of(primaryId), laterPrimaryProvider.deletedIds,
                "The future later same-tuple object must be pre-cleaned and blocked before release capture");

        // This non-dynamic primary-tuple entry remains in the release snapshot. The later
        // dynamic restoration replaces it in the live ledger, so tuple-equality cleanup at
        // release settlement removes the later object while identity cleanup cannot.
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                capturedPrimaryProvider.publishReplacement(primaryId));
        store.clearFaults();

        C2ManagedProvider orphanProvider = null;
        if (failCapturedOrphan) {
            orphanProvider = (C2ManagedProvider)
                    gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
            store.armPreWriteDoubleFault();
            assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                    orphanProvider.publishDynamicReplacement(orphanId));
            store.clearFaults();
            orphanProvider.failDeleteOnce.add(orphanId);
        }
        removeRetainedClaimsForFixture(gateway, key, capturedPrimaryProvider);
        addRetainedClaimForFixture(
                gateway, key, capturedPrimaryProvider, primaryId, BASE_URL, false, false);
        laterPrimaryDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        removeRetainedClaimsForFixture(gateway, key, laterPrimaryProvider);
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        capturedPrimaryProvider.setNextDeleteFuture(primaryDelete);

        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone(), "The captured primary-tuple DELETE must keep release in flight");
        assertEquals(List.of(primaryId), capturedPrimaryProvider.deletedIds,
                "Provider selection proves that the snapshot contains the captured primary-tuple entry");

        addRetainedClaimForFixture(
                gateway, key, laterPrimaryProvider, primaryId, BASE_URL, true, true);
        assertEquals(List.of(primaryId), laterPrimaryProvider.failedDeletes,
                "A distinct dynamic same-tuple object must be restored while primary DELETE is pending");
        assertFalse(release.isDone(), "Later same-tuple restoration must precede release settlement");
        primaryDelete.complete(null);
        GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);
        if (failCapturedOrphan) {
            assertNotEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
            assertEquals(Boolean.FALSE, releaseResponse.data());
            assertEquals(List.of(orphanId), orphanProvider.failedDeletes,
                    "The captured orphan failure must select the primary-success/error branch");
        } else {
            assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
            assertEquals(Boolean.TRUE, releaseResponse.data());
        }
        assertEquals(List.of(primaryId), capturedPrimaryProvider.successfulDeletes,
                "The captured primary must complete exactly one physical DELETE");
        List<String> expectedBeforeRetry = failCapturedOrphan
                ? List.of(primaryId, orphanId) : List.of(primaryId);
        assertEquals(expectedBeforeRetry, retainedSandboxIds(gateway, key),
                "Identity settlement must retain the later primary object and any failed captured orphan");
        assertEquals(1, gateway.trackedGenerationCount());

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        assertAll(
                () -> assertEquals(List.of(primaryId, primaryId), laterPrimaryProvider.deletedIds,
                        "The later same-primary-tuple object must survive and compensate independently"),
                () -> assertEquals(List.of(primaryId), laterPrimaryProvider.failedDeletes),
                () -> assertEquals(List.of(primaryId), laterPrimaryProvider.successfulDeletes),
                () -> assertEquals(List.of(primaryId), capturedPrimaryProvider.deletedIds,
                        "The captured primary identity must not be deleted again"),
                () -> assertEquals(List.of(primaryId), capturedPrimaryProvider.successfulDeletes),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
        if (failCapturedOrphan) {
            C2ManagedProvider capturedOrphanProvider = orphanProvider;
            assertAll(
                    () -> assertEquals(List.of(orphanId, orphanId), capturedOrphanProvider.deletedIds),
                    () -> assertEquals(List.of(orphanId), capturedOrphanProvider.failedDeletes),
                    () -> assertEquals(List.of(orphanId), capturedOrphanProvider.successfulDeletes));
        }
    }

    @Test
    void blankIdReleaseSettlesCapturedOrphanAndPreservesLaterRestoredOrphan() throws Exception {
        String key = "a1-blank-id-restored-orphan";
        String seedId = "a1-blank-seed-A";
        String restoredOrphanId = "a1-blank-restored-O";
        String capturedOrphanId = "a1-blank-captured-O";
        String replacementId = "a1-blank-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SlowPreDeployLauncher.reset();
        SandboxRegistry.registerLauncher("pre_deploy", SlowPreDeployLauncher.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider restoredOrphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                restoredOrphanProvider.publishDynamicReplacement(restoredOrphanId));
        store.clearFaults();
        CompletableFuture<Void> restoredOrphanDelete = new CompletableFuture<>();
        restoredOrphanProvider.setNextDeleteFuture(restoredOrphanDelete);
        C2ManagedProvider capturedOrphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                capturedOrphanProvider.publishDynamicReplacement(replacementId));
        assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.deletedIds);

        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                capturedOrphanProvider.publishDynamicReplacement(capturedOrphanId));
        store.clearFaults();
        store.rawSet(key, runningRecord(null, C2_PROVIDER_TYPE));
        CompletableFuture<Void> capturedOrphanDelete = new CompletableFuture<>();
        capturedOrphanProvider.setNextDeleteFuture(capturedOrphanDelete);

        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone(), "The captured orphan DELETE must keep blank-ID release in flight");
        assertEquals(List.of(capturedOrphanId), capturedOrphanProvider.deletedIds);
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get(),
                "A blank ID with captured dynamic orphans must not add a primary launcher DELETE");

        restoredOrphanDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.failedDeletes,
                "The independent orphan must be restored while blank-ID release is pending");
        assertFalse(release.isDone());
        capturedOrphanDelete.complete(null);
        GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
        assertEquals(Boolean.TRUE, releaseResponse.data());
        assertEquals(List.of(capturedOrphanId), capturedOrphanProvider.successfulDeletes);

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        assertEquals(List.of(restoredOrphanId, restoredOrphanId), restoredOrphanProvider.deletedIds,
                "The later restored orphan must survive blank-ID release and retry exactly once");
        assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.successfulDeletes);
        assertEquals(List.of(capturedOrphanId), capturedOrphanProvider.deletedIds,
                "The orphan captured by blank-ID release must not be deleted again");
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get());
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void blankIdReleaseSettlesCapturedNonDynamicEntryWithoutResidual() throws Exception {
        String key = "a1-blank-id-non-pre-cleaned";
        String seedId = key + "-seed";
        String restoredOrphanId = key + "-restored";
        String capturedDynamicId = key + "-dynamic";
        String capturedNonDynamicId = key + "-non-dynamic";
        String replacementId = key + "-replacement";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SlowPreDeployLauncher.reset();
        SandboxRegistry.registerLauncher("pre_deploy", SlowPreDeployLauncher.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider restoredOrphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                restoredOrphanProvider.publishDynamicReplacement(restoredOrphanId));
        store.clearFaults();
        CompletableFuture<Void> restoredOrphanDelete = new CompletableFuture<>();
        restoredOrphanProvider.setNextDeleteFuture(restoredOrphanDelete);
        C2ManagedProvider capturedDynamicProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                capturedDynamicProvider.publishDynamicReplacement(replacementId));
        assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.deletedIds);

        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                capturedDynamicProvider.publishDynamicReplacement(capturedDynamicId));
        store.clearFaults();
        store.rawSet(key, runningRecord(replacementId, C2_PROVIDER_TYPE));
        setRetainedCleanupForFixture(gateway, key, false);
        C2ManagedProvider capturedNonDynamicProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                capturedNonDynamicProvider.publishReplacement(capturedNonDynamicId));
        store.clearFaults();

        // The dynamic entry is pre-cleaned by the orphan chain, but this non-dynamic entry
        // can only be settled through DeleteLookup.retained carried into ReleaseState.
        store.rawSet(key, runningRecord(null, C2_PROVIDER_TYPE));
        addRetainedClaimForFixture(
                gateway, key, capturedDynamicProvider, capturedDynamicId, BASE_URL, true, true);
        CompletableFuture<Void> capturedDynamicDelete = new CompletableFuture<>();
        capturedDynamicProvider.setNextDeleteFuture(capturedDynamicDelete);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone(), "The dynamic orphan must hold the blank-ID release window open");
        assertEquals(List.of(capturedDynamicId), capturedDynamicProvider.deletedIds);
        assertTrue(capturedNonDynamicProvider.deletedIds.isEmpty(),
                "The non-pre-cleaned captured entry must not gain a new primary DELETE");
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get());

        restoredOrphanDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.failedDeletes);
        assertFalse(release.isDone(), "The later object must be restored before blank-ID settlement");
        capturedDynamicDelete.complete(null);
        GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
        assertEquals(Boolean.TRUE, releaseResponse.data());
        assertEquals(List.of(capturedDynamicId), capturedDynamicProvider.successfulDeletes);
        assertEquals(List.of(restoredOrphanId), retainedSandboxIds(gateway, key),
                "Successful blank-ID release must settle the captured non-dynamic entry and retain only the later object");
        assertTrue(capturedNonDynamicProvider.deletedIds.isEmpty());
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get());

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        assertAll(
                () -> assertEquals(List.of(restoredOrphanId, restoredOrphanId), restoredOrphanProvider.deletedIds,
                        "The independently restored object must remain retryable exactly once"),
                () -> assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.failedDeletes),
                () -> assertEquals(List.of(restoredOrphanId), restoredOrphanProvider.successfulDeletes),
                () -> assertEquals(List.of(capturedDynamicId), capturedDynamicProvider.deletedIds),
                () -> assertTrue(capturedNonDynamicProvider.deletedIds.isEmpty(),
                        "Settling the later object must not hide a residual non-dynamic DELETE"),
                () -> assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get()),
                () -> assertEquals(0, gateway.trackedGenerationCount(),
                        "No captured non-dynamic ownership may remain after the later object is settled"));
    }

    @Test
    void missingRecordKeepRetainsOrCompensatesDynamicOrphanExactlyOnce() throws Exception {
        assertMissingRecordReleaseCompensatesDynamicOrphan("keep", false);
    }

    @Test
    void missingRecordPauseRetainsOrCompensatesDynamicOrphanExactlyOnce() throws Exception {
        assertMissingRecordReleaseCompensatesDynamicOrphan("pause", false);
    }

    @Test
    void missingRecordKeepNewlyRoutedDeleteFailureRestoresForExactlyOneRetry() throws Exception {
        assertMissingRecordReleaseCompensatesDynamicOrphan("keep", true);
    }

    @Test
    void missingRecordPauseNewlyRoutedDeleteFailureRestoresForExactlyOneRetry() throws Exception {
        assertMissingRecordReleaseCompensatesDynamicOrphan("pause", true);
    }

    private static void assertMissingRecordReleaseCompensatesDynamicOrphan(
            String onStop, boolean failNewlyRoutedDelete) throws Exception {
        String key = "a2-missing-record-" + onStop + "-" + failNewlyRoutedDelete;
        String seedId = key + "-seed-A";
        String orphanId = key + "-O";
        String replacementId = key + "-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        assertEquals(seedId, store.rawSandboxId(key));
        assertTrue(orphanProvider.deletedIds.isEmpty());

        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        setRetainedCleanupForFixture(gateway, key, false);
        C2ManagedProvider replacementProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, orphanProvider, orphanId, BASE_URL, true, true);
        orphanProvider.failDeleteOnce.add(orphanId);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                replacementProvider.publishDynamicReplacement(replacementId));
        assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                "The first best-effort O DELETE must be attempted");
        assertEquals(List.of(orphanId), orphanProvider.failedDeletes,
                "The injected O failure must restore retry ownership and mark the generation uncertain");
        assertTrue(orphanProvider.successfulDeletes.isEmpty());
        assertEquals(replacementId, store.rawHdel(key).orElseThrow().getSandboxId(),
                "Remove B only to construct the required missing-Store-record state");
        if (failNewlyRoutedDelete) {
            orphanProvider.failDeleteOnce.add(orphanId);
        }

        GatewayResponse missingResponse = gateway.releaseSandbox(key, onStop).get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), missingResponse.code());
        assertEquals(Boolean.FALSE, missingResponse.data());
        assertEquals("Sandbox record not found", missingResponse.message(),
                "Orphan compensation must not replace the missing-record response with its own failure");
        assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds,
                onStop + " must route the retained dynamic orphan through sequential compensation");
        assertTrue(replacementProvider.deletedIds.isEmpty(),
                "Missing-record keep/pause must not issue a primary B DELETE");
        if (failNewlyRoutedDelete) {
            assertEquals(List.of(orphanId, orphanId), orphanProvider.failedDeletes,
                    "The newly routed DELETE must fail once and restore ownership");
            assertTrue(orphanProvider.successfulDeletes.isEmpty());
            assertEquals(1, gateway.trackedGenerationCount(),
                    "The failed newly routed orphan must keep a retry generation");
        } else {
            assertEquals(List.of(orphanId), orphanProvider.failedDeletes);
            assertEquals(List.of(orphanId), orphanProvider.successfulDeletes,
                    "Immediate missing-record compensation must succeed exactly once");
            assertEquals(0, gateway.trackedGenerationCount(),
                    "Successful immediate compensation must leave no residual generation");
        }

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        List<String> expectedAttempts = failNewlyRoutedDelete
                ? List.of(orphanId, orphanId, orphanId) : List.of(orphanId, orphanId);
        assertEquals(expectedAttempts, orphanProvider.deletedIds,
                "A failed newly routed orphan must retry once; an immediate success must not repeat");
        assertEquals(List.of(orphanId), orphanProvider.successfulDeletes);
        assertTrue(replacementProvider.deletedIds.isEmpty(),
                "Reconciliation must not require a primary B DELETE");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void primaryDeleteSuccessOrphanFailurePreservesLaterSamePrimaryTupleObject() throws Exception {
        String key = "a1-primary-error-later-same-tuple";
        String seedId = "a1-primary-error-seed";
        String orphanId = "a1-primary-error-O";
        String primaryId = "a1-primary-error-B";
        String intermediateId = "a1-primary-error-intermediate";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider restoredPrimaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                restoredPrimaryProvider.publishDynamicReplacement(primaryId));
        store.clearFaults();
        CompletableFuture<Void> restoredPrimaryDelete = new CompletableFuture<>();
        restoredPrimaryProvider.setNextDeleteFuture(restoredPrimaryDelete);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                orphanProvider.publishDynamicReplacement(intermediateId));
        assertEquals(List.of(primaryId), restoredPrimaryProvider.deletedIds,
                "The independent same-primary-tuple DELETE must be in flight before release capture");

        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        setRetainedCleanupForFixture(gateway, key, false);
        C2ManagedProvider releasePrimaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, orphanProvider, orphanId, BASE_URL, true, true);
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        releasePrimaryProvider.setNextDeleteFuture(primaryDelete);
        orphanProvider.failDeleteOnce.add(orphanId);
        restoredPrimaryDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        removeRetainedClaimsForFixture(gateway, key, restoredPrimaryProvider);

        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone(), "The captured primary DELETE must still be in flight");
        assertEquals(List.of(primaryId), releasePrimaryProvider.deletedIds);

        addRetainedClaimForFixture(
                gateway, key, restoredPrimaryProvider, primaryId, BASE_URL, true, true);
        assertEquals(List.of(primaryId), restoredPrimaryProvider.failedDeletes,
                "A later same-primary-tuple object must be restored while release is pending");
        assertFalse(release.isDone());
        primaryDelete.complete(null);
        GatewayResponse failedRelease = release.get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(Boolean.FALSE, failedRelease.data());
        assertEquals(List.of(orphanId), orphanProvider.failedDeletes,
                "The captured orphan failure must select the primary-success/error branch");
        assertEquals(List.of(primaryId), releasePrimaryProvider.successfulDeletes,
                "The captured primary must complete successfully exactly once");

        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code());
        assertEquals(Boolean.FALSE, retryResponse.data());
        assertEquals("Sandbox record not found", retryResponse.message());
        assertEquals(List.of(primaryId, primaryId), restoredPrimaryProvider.deletedIds,
                "The later same-primary-tuple object must survive and be compensated independently");
        assertEquals(List.of(primaryId), restoredPrimaryProvider.successfulDeletes);
        assertEquals(List.of(primaryId), releasePrimaryProvider.deletedIds,
                "The old release primary must not be deleted again");
        assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds,
                "The failed captured orphan must also remain retryable exactly once");
        assertEquals(List.of(orphanId), orphanProvider.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void primaryDeleteFailureStillRestoresRecordAndProviderForRetry() throws Exception {
        String key = "c1-primary-failure-control";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("c1-primary-");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        execShellOk(gateway, cfg, key);
        String primaryId = store.rawSandboxId(key);
        Object provider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        box.failDeleteOnce.add(primaryId);

        GatewayResponse failedRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(Boolean.FALSE, failedRelease.data());
        assertEquals(primaryId, store.rawSandboxId(key), "Primary failure must retain Store restore behavior");
        assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS),
                "Primary failure must retain provider restore behavior");
        assertTrue(box.successfulDeletes.isEmpty());

        assertReleaseOk(gateway, key, "delete");
        assertEquals(2, box.deletedIds.stream().filter(primaryId::equals).count());
        assertEquals(List.of(primaryId), box.successfulDeletes);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void stalePublicDeleteCleanupDoesNotEvictSameScopeReplacement() throws Exception {
        String key = "c2-public-delete-race";
        String deletedId = "c2-P";
        String replacementId = "c2-Q";
        String laterId = "c2-R";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);

        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxRecord deletedRecord = runningRecord(deletedId, C2_PROVIDER_TYPE);
        store.set(key, deletedRecord);
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        C2ManagedProvider.gateGetterAfterDelete(getterEntered, releaseGetter);

        CompletableFuture<Void> publicDelete = CompletableFuture.supplyAsync(
                () -> gateway.deleteSandbox(deletedRecord).join(), executor);
        try {
            assertTrue(getterEntered.await(5, TimeUnit.SECONDS));
            CompletableFuture<SandboxLifecycleProvider.PublishOutcome> publish =
                    CompletableFuture.supplyAsync(() -> provider.publishReplacement(replacementId), executor);
            assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, publish.get(5, TimeUnit.SECONDS));
            assertEquals(replacementId, store.get(key).orElseThrow().getSandboxId());
        } finally {
            releaseGetter.countDown();
        }
        publicDelete.get(5, TimeUnit.SECONDS);

        assertEquals(List.of(deletedId), provider.deletedIds);
        assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS),
                "Stale P cleanup must not detach Q's installed provider");
        assertFalse(provider.context.generationScope().isInvalidated(),
                "Stale P cleanup must not invalidate Q's GenerationScope");
        assertTrue(provider.evictionCleanupIds.isEmpty(),
                "Stale P cleanup must not run Q's replacement cache cleanup");
        assertEquals(replacementId, execShellOk(gateway, cfg, key).data(),
                "Q must remain reusable after P cleanup completes");
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, provider.publishReplacement(laterId),
                "Q's provider and GenerationScope must remain valid for later managed publishes");
        assertEquals(laterId, store.get(key).orElseThrow().getSandboxId());
    }

    @Test
    void publicDeleteWithExactCurrentRecordStillEvictsMatchingProvider() throws Exception {
        String key = "c2-exact-current-record";
        String sandboxId = "c2-healthy-P";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord(sandboxId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        gateway.deleteSandbox(runningRecord(sandboxId, C2_PROVIDER_TYPE)).get(5, TimeUnit.SECONDS);

        assertEquals(List.of(sandboxId), provider.deletedIds);
        assertTrue(provider.context.generationScope().isInvalidated());
        assertNotSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS),
                "An exact P match must preserve the existing provider cleanup behavior");
    }

    @Test
    void publicDeleteAfterRawHdelStillEvictsMatchingProvider() throws Exception {
        String key = "c2-empty-current-record";
        String sandboxId = "c2-raw-hdel-P";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord(sandboxId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(sandboxId, store.hdel(key).orElseThrow().getSandboxId());

        gateway.deleteSandbox(runningRecord(sandboxId, C2_PROVIDER_TYPE)).get(5, TimeUnit.SECONDS);

        assertEquals(List.of(sandboxId), provider.deletedIds);
        assertTrue(provider.context.generationScope().isInvalidated(),
                "An empty Store record must preserve raw-hdel cleanup compatibility");
        assertNotSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
    }

    @Test
    void publicDeleteStoreReadFailureSkipsDestructiveProviderAndScopeCleanup() throws Exception {
        String key = "c2-cleanup-read-failure";
        String sandboxId = "c2-read-failure-P";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(sandboxId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        CountDownLatch getterEntered = new CountDownLatch(1);
        CountDownLatch releaseGetter = new CountDownLatch(1);
        C2ManagedProvider.gateGetterAfterDelete(getterEntered, releaseGetter);
        CompletableFuture<Void> publicDelete = CompletableFuture.supplyAsync(
                () -> gateway.deleteSandbox(runningRecord(sandboxId, C2_PROVIDER_TYPE)).join(), executor);
        try {
            assertTrue(getterEntered.await(5, TimeUnit.SECONDS));
            store.failNextGet.set(true);
        } finally {
            releaseGetter.countDown();
        }
        publicDelete.get(5, TimeUnit.SECONDS);

        assertEquals(List.of(sandboxId), provider.deletedIds);
        assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS),
                "A Store read failure must conservatively retain the installed provider");
        assertFalse(provider.context.generationScope().isInvalidated(),
                "A Store read failure must not invalidate the provider scope");
        assertTrue(provider.evictionCleanupIds.isEmpty());
        assertEquals(sandboxId, store.rawSandboxId(key));
        assertEquals(sandboxId, execShellOk(gateway, cfg, key).data());
    }

    @Test
    void immediateKeepAfterPostWriteFailureReusesCommittedSandbox() throws Exception {
        String key = "c3-immediate-keep-after-unknown";
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("c3-B");
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());

        store.failPostWriteSet.set(true);
        GatewayResponse failedCreate = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(failedCreate);
        String committedId = store.rawSandboxId(key);
        assertEquals("c3-B1", committedId);
        assertEquals(1, box.postSeq.get());
        assertTrue(box.deletedIds.isEmpty());

        assertReleaseOk(gateway, key, "keep");
        assertTrue(box.deletedIds.isEmpty(), "keep must not physically delete the committed sandbox");

        execShellOk(gateway, cfg, key);
        assertEquals(committedId, store.rawSandboxId(key));
        assertEquals(List.of(committedId), box.executedIds,
                "Reacquisition after immediate keep must execute on the same committed sandbox");
        assertEquals(1, box.postSeq.get(), "Reacquiring the committed sandbox must not issue a second POST");
        assertTrue(box.deletedIds.isEmpty());
    }

    @Test
    void mismatchedReadBackDoesNotInvokeManagedLocalCommit() throws Exception {
        String key = "c3-mismatched-read-back";
        String currentId = "c3-current-P";
        String candidateId = "c3-candidate-Q";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(currentId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        store.failBeforeWriteSet.set(true);
        SandboxLifecycleProvider.PublishOutcome outcome = provider.publishReplacement(candidateId);
        store.clearFaults();

        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_NOT_COMMITTED, outcome);
        assertEquals(currentId, provider.getSandboxId(),
                "A mismatched read-back must not run the candidate's local memory commit");
        assertEquals(currentId, store.rawSandboxId(key));
        assertFalse(provider.context.generationScope().isInvalidated());
        assertTrue(provider.evictionCleanupIds.isEmpty());
    }

    @Test
    void readBackFailureDoesNotInvokeManagedLocalCommit() throws Exception {
        String key = "c3-read-back-failure";
        String currentId = "c3-read-current-P";
        String candidateId = "c3-read-candidate-Q";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(currentId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        store.armPostWriteDoubleFault();
        SandboxLifecycleProvider.PublishOutcome outcome = provider.publishReplacement(candidateId);
        store.clearFaults();

        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN, outcome);
        assertEquals(currentId, provider.getSandboxId(),
                "A failed read-back must not run the candidate's local memory commit");
        assertEquals(candidateId, store.rawSandboxId(key));
        assertTrue(provider.context.generationScope().isInvalidated(),
                "FAILED_UNKNOWN must retain the existing conservative generation advance");
        assertTrue(provider.evictionCleanupIds.isEmpty());
    }

    @Test
    void constructorCallbackFlushFailureDiscardsCandidateAndDeactivatesLateCallback() throws Exception {
        String key = "c6-constructor-flush-failure";
        C6LegacyConstructorProvider.reset();
        SandboxRegistry.registerProvider(C6_PROVIDER_TYPE, "shell", C6LegacyConstructorProvider.class);

        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord("c6-initial", C6_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C6_PROVIDER_TYPE);

        store.failBeforeWriteSet.set(true);
        assertThrows(ExecutionException.class,
                () -> gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
        store.clearFaults();
        assertEquals(1, C6LegacyConstructorProvider.INSTANCES.size());
        C6LegacyConstructorProvider failedCandidate = C6LegacyConstructorProvider.INSTANCES.get(0);

        Object healthy = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(2, C6LegacyConstructorProvider.INSTANCES.size(),
                "A healthy acquisition must construct a replacement after activation failure");
        assertNotSame(failedCandidate, healthy,
                "A provider whose activation flush failed must never be returned from cache");
        assertEquals("c6-legacy-2", store.rawSandboxId(key));
        assertSame(healthy, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));

        C6LegacyConstructorProvider.fireCallback(0, "c6-stale-from-failed-candidate");
        assertEquals("c6-legacy-2", store.rawSandboxId(key),
                "The failed candidate's callback gate must be deactivated");
    }

    @Test
    void healthyConstructorCallbackProviderIsInstalledReusedAndRemainsActive() throws Exception {
        String key = "c6-healthy-constructor-callback";
        C6LegacyConstructorProvider.reset();
        SandboxRegistry.registerProvider(C6_PROVIDER_TYPE, "shell", C6LegacyConstructorProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord("c6-healthy-initial", C6_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C6_PROVIDER_TYPE);

        Object provider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        assertEquals(1, C6LegacyConstructorProvider.INSTANCES.size());
        assertEquals("c6-legacy-1", store.get(key).orElseThrow().getSandboxId());
        assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
        C6LegacyConstructorProvider.fireCallback(0, "c6-healthy-late");
        assertEquals("c6-healthy-late", store.get(key).orElseThrow().getSandboxId(),
                "The healthy provider's callback gate must remain active");
        assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
    }

    @Test
    void releasePauseUsesFrozenProviderAndRecordAndRestoresAfterStopFailure() throws Exception {
        String key = "release-pause-frozen-provider";
        String sandboxId = "pause-frozen-id";
        C2ManagedProvider.reset();
        FrozenPauseLauncher.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerLauncher("frozen_pause", FrozenPauseLauncher.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, new SandboxRecord(
                sandboxId, BASE_URL, SandboxStatus.RUNNING, "frozen_pause", C2_PROVIDER_TYPE, "race-config"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = launcherConfig("frozen_pause", C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        provider.changeIdAfterNextGet("later-getter-id");
        provider.failStopOnce.add(sandboxId);

        GatewayResponse failed = gateway.releaseSandbox(key, "pause").get(5, TimeUnit.SECONDS);

        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(List.of(sandboxId), provider.stoppedIds,
                "STOP must use the provider and record ID frozen before detach");
        assertEquals(List.of(), FrozenPauseLauncher.PAUSED_IDS,
                "Release pause must never fall back to the launcher after detaching its provider");
        assertEquals(sandboxId, store.get(key).orElseThrow().getSandboxId());
        assertEquals(SandboxStatus.RUNNING, store.get(key).orElseThrow().getStatus());
        assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS),
                "Failed STOP must restore the original active provider and clear pending release");

        provider.setSandboxId(sandboxId);
        GatewayResponse succeeded = gateway.releaseSandbox(key, "pause").get(5, TimeUnit.SECONDS);

        assertEquals(StatusCode.SUCCESS.getCode(), succeeded.code());
        assertEquals(List.of(sandboxId, sandboxId), provider.stoppedIds);
        assertEquals(List.of(), FrozenPauseLauncher.PAUSED_IDS);
        assertEquals(List.of(), provider.deletedIds, "Pause must not settle or run retained DELETEs");
        assertEquals(SandboxStatus.PAUSED, store.get(key).orElseThrow().getStatus());
    }

    @Test
    void releasePauseWithoutCapturedProviderDoesNotGloballyResolve() throws Exception {
        String victimKey = "release-pause-no-provider-victim";
        String decoyKey = "release-pause-no-provider-decoy";
        String sandboxId = "shared-pause-id";
        C2ManagedProvider.reset();
        FrozenPauseLauncher.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerLauncher("frozen_pause", FrozenPauseLauncher.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(victimKey, new SandboxRecord(
                sandboxId, BASE_URL, SandboxStatus.RUNNING, "frozen_pause", C2_PROVIDER_TYPE, "race-config"));
        store.set(decoyKey, new SandboxRecord(
                sandboxId, BASE_URL, SandboxStatus.RUNNING, "pre_deploy", C2_PROVIDER_TYPE, "race-config"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig decoyConfig = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider decoyProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(decoyConfig, decoyKey, "shell").get(5, TimeUnit.SECONDS);

        GatewayResponse response = gateway.releaseSandbox(victimKey, "pause").get(5, TimeUnit.SECONDS);

        assertEquals(StatusCode.SUCCESS.getCode(), response.code());
        assertEquals(List.of(), decoyProvider.stoppedIds,
                "A victim without a captured provider must not STOP a same-ID provider from another key");
        assertEquals(List.of(sandboxId), FrozenPauseLauncher.PAUSED_IDS,
                "The victim record's own launcher must pause the detached ID");
        assertSame(decoyProvider,
                gateway.getOrCreateProvider(decoyConfig, decoyKey, "shell").get(5, TimeUnit.SECONDS),
                "The decoy provider must remain installed and valid");
        assertEquals(SandboxStatus.RUNNING, store.get(decoyKey).orElseThrow().getStatus());
        assertEquals(SandboxStatus.PAUSED, store.get(victimKey).orElseThrow().getStatus());
    }

    @Test
    void managedCreateWithSandboxIdPublishesAndUsesResponseId() throws Exception {
        String key = "managed-create-with-requested-id";
        String requestedId = "requested-create-id";
        String responseId = "server-response-id";
        MockJiuwenBox box = new MockJiuwenBox("unused-response-");
        box.gatePost(1, responseId, new CountDownLatch(0), new CountDownLatch(0));
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, new SandboxRecord(
                null, BASE_URL, SandboxStatus.RUNNING, "pre_deploy", "jiuwenbox", "race-config"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of(
                "sandbox_id", requestedId,
                "create_with_sandbox_id", true));

        GatewayResponse executed = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);

        assertShellOk(executed);
        assertEquals(1, box.postSeq.get(), "Cold managed acquisition must issue exactly one create POST");
        assertEquals(1, box.createBodies.size());
        assertTrue(box.createBodies.get(0).contains("\"sandbox_id\":\"" + requestedId + "\""));
        assertEquals(responseId, store.get(key).orElseThrow().getSandboxId(),
                "Store must publish the response ID, not the requested create target");
        assertEquals(List.of(responseId), box.executedIds);
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of(responseId), box.deletedIds);
    }

    @Test
    void managedReadinessPrecedesUploadAndPublishWithoutBlockingOtherKey() throws Exception {
        String key = "managed-readiness-gate";
        String otherKey = key + "-other";
        String firstId = key + "-1";
        String otherId = key + "-2";
        String apiToken = "gateway-rebuilt-api-token";
        Path preserveFile = tempDir.resolve("readiness.txt");
        Files.writeString(preserveFile, "ready", StandardCharsets.UTF_8);
        MockJiuwenBox box = new MockJiuwenBox(key + "-");
        box.phases.put(firstId, SandboxPhase.PROVISIONING);
        CountDownLatch describeEntered = new CountDownLatch(1);
        CountDownLatch allowDescribe = new CountDownLatch(1);
        box.gateDescribe(firstId, describeEntered, allowDescribe);
        FaultStore store = new FaultStore();
        store.setObserver = record -> {
            if (record.getSandboxId() != null) {
                box.events.add("publish:" + record.getSandboxId());
            }
        };
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of(
                "preserve_files_upload", List.of(Map.of(
                        "host_path", preserveFile.toString(),
                        "sandbox_path", "/p/readiness.txt",
                        "kind", "file"))));
        java.util.Map<String, Object> authParams = new java.util.LinkedHashMap<>(cfg.getParams());
        authParams.put("_ojw_auth_headers",
                java.util.Map.of("Authorization", "Bearer " + apiToken));
        cfg.setParams(authParams);

        CompletableFuture<GatewayResponse> first = gateway.handleRequest(cfg, shellReq(key));
        try {
            assertTrue(describeEntered.await(5, TimeUnit.SECONDS));
            assertEquals(null, store.get(key).orElseThrow().getSandboxId(),
                    "A provisioning candidate must not be published before readiness");
            assertEquals(List.of(), box.uploadedIds,
                    "Upload must wait for the create candidate to become ready");

            GatewayResponse other = gateway.handleRequest(cfg, shellReq(otherKey)).get(5, TimeUnit.SECONDS);
            assertShellOk(other);
            assertEquals(otherId, store.get(otherKey).orElseThrow().getSandboxId(),
                    "A different key must progress while the first readiness poll is blocked");

            box.phases.put(firstId, SandboxPhase.READY);
            allowDescribe.countDown();
            assertShellOk(first.get(5, TimeUnit.SECONDS));
            List<String> orderedEvents = List.copyOf(box.events);
            int uploadIndex = orderedEvents.indexOf("upload:" + firstId);
            int publishIndex = orderedEvents.indexOf("publish:" + firstId);
            int execIndex = orderedEvents.indexOf("exec:" + firstId + ":200");
            assertTrue(uploadIndex >= 0 && publishIndex > uploadIndex && execIndex > publishIndex,
                    "Expected upload->publish->EXEC ordering, got " + orderedEvents);

            assertReleaseOk(gateway, key, "delete");
            assertReleaseOk(gateway, otherKey, "delete");
            assertFalse(box.authorizationHeaders.isEmpty());
            assertTrue(box.authorizationHeaders.stream().allMatch(("Bearer " + apiToken)::equals),
                    "Gateway-rebuilt provider config must preserve apiToken on every HTTP request");
        } finally {
            allowDescribe.countDown();
        }
    }

    @Test
    void releaseFirstPendingPauseRejectsStoppedRecovery() throws Exception {
        assertReleaseFirstRejectsRecovery(SandboxPhase.STOPPED);
    }

    @Test
    void releaseFirstPendingPauseRejectsErrorRecovery() throws Exception {
        assertReleaseFirstRejectsRecovery(SandboxPhase.ERROR);
    }

    @Test
    void recoveryFirstStoppedOrdersStartBeforePauseAndDelete() {
        assertAll(
                () -> assertRecoveryFirstOrdering(SandboxPhase.STOPPED, "pause"),
                () -> assertRecoveryFirstOrdering(SandboxPhase.STOPPED, "delete"));
    }

    @Test
    void recoveryFirstErrorOrdersRestartBeforePauseAndDelete() {
        assertAll(
                () -> assertRecoveryFirstOrdering(SandboxPhase.ERROR, "pause"),
                () -> assertRecoveryFirstOrdering(SandboxPhase.ERROR, "delete"));
    }

    private void assertReleaseFirstRejectsRecovery(SandboxPhase oldPhase) throws Exception {
        String key = "release-first-" + oldPhase.value();
        MockJiuwenBox box = new MockJiuwenBox(key + "-");
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        execShellOk(gateway, cfg, key);
        JiuwenBoxShellProvider oldProvider = (JiuwenBoxShellProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        String sandboxId = store.get(key).orElseThrow().getSandboxId();
        box.phases.put(sandboxId, oldPhase);
        CountDownLatch stopEntered = new CountDownLatch(1);
        CountDownLatch allowStop = new CountDownLatch(1);
        box.gateAction("stop", sandboxId, stopEntered, allowStop);
        String recoveryAction = oldPhase == SandboxPhase.STOPPED ? "start" : "restart";

        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "pause");
        try {
            assertTrue(stopEntered.await(5, TimeUnit.SECONDS));
            int describesBeforeRecovery = box.describedIds.size();
            ExecuteCmdResult recovery = oldProvider.executeCmd(
                    "echo stale", null, 5, Map.of(), Map.of()).get(5, TimeUnit.SECONDS);
            int recoveryActions = box.actionTargets(recoveryAction).size();
            allowStop.countDown();
            GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);

            assertEquals(0, recoveryActions,
                    "Pending release must reject stale " + recoveryAction + " before its HTTP request");
            assertTrue(box.describedIds.size() > describesBeforeRecovery,
                    "The old provider must observe the pre-recovery " + oldPhase.value() + " state");
            assertNotEquals(StatusCode.SUCCESS.getCode(), recovery.getCode());
            assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
            assertEquals(SandboxStatus.PAUSED, store.get(key).orElseThrow().getStatus());
            assertEquals(List.of(), box.deletedIds);
        } finally {
            allowStop.countDown();
        }
    }

    private void assertRecoveryFirstOrdering(SandboxPhase oldPhase, String onStop) throws Exception {
        String key = "recovery-first-" + oldPhase.value() + "-" + onStop;
        MockJiuwenBox box = new MockJiuwenBox(key + "-");
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of());
        execShellOk(gateway, cfg, key);
        JiuwenBoxShellProvider oldProvider = (JiuwenBoxShellProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        String sandboxId = store.get(key).orElseThrow().getSandboxId();
        box.phases.put(sandboxId, oldPhase);
        String recoveryAction = oldPhase == SandboxPhase.STOPPED ? "start" : "restart";
        String releaseAction = "pause".equals(onStop) ? "stop" : "delete";
        CountDownLatch recoveryActionEntered = new CountDownLatch(1);
        CountDownLatch allowRecoveryAction = new CountDownLatch(1);
        CountDownLatch releaseActionEntered = new CountDownLatch(1);
        CountDownLatch allowReleaseAction = new CountDownLatch(1);
        CountDownLatch recoveryDescribeEntered = new CountDownLatch(1);
        CountDownLatch allowRecoveryDescribe = new CountDownLatch(1);
        box.gateAction(recoveryAction, sandboxId, recoveryActionEntered, allowRecoveryAction);
        if ("pause".equals(onStop)) {
            box.gateAction("stop", sandboxId, releaseActionEntered, allowReleaseAction);
        } else {
            box.gateDelete(sandboxId, releaseActionEntered, allowReleaseAction);
        }

        CompletableFuture<ExecuteCmdResult> recovery = oldProvider.executeCmd(
                "echo recovery", null, 5, Map.of(), Map.of());
        try {
            assertTrue(recoveryActionEntered.await(5, TimeUnit.SECONDS));
            box.gateDescribe(sandboxId, recoveryDescribeEntered, allowRecoveryDescribe);
            CompletableFuture<GatewayResponse> release = CompletableFuture
                    .supplyAsync(() -> gateway.releaseSandbox(key, onStop), executor)
                    .thenCompose(releaseFuture -> releaseFuture);
            GatewayResponse otherKeyResponse = gateway.handleRequest(cfg, shellReq(key + "-other"))
                    .get(5, TimeUnit.SECONDS);
            boolean releaseCrossedRecovery = releaseActionEntered.await(200, TimeUnit.MILLISECONDS);

            allowRecoveryAction.countDown();
            assertTrue(releaseActionEntered.await(5, TimeUnit.SECONDS),
                    "Release must reach its final action after recovery returns");
            allowRecoveryDescribe.countDown();
            ExecuteCmdResult recoveryResult = recovery.get(5, TimeUnit.SECONDS);
            allowReleaseAction.countDown();
            GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);

            assertFalse(releaseCrossedRecovery,
                    "Release " + releaseAction + " must not start while old " + recoveryAction + " is blocked");
            assertEquals(StatusCode.SUCCESS.getCode(), otherKeyResponse.code(),
                    "A different isolation key must proceed without global serialization");
            assertNotEquals(StatusCode.SUCCESS.getCode(), recoveryResult.getCode(),
                    "Old readiness polling must exit inactive without recreation");
            assertEquals(1, box.actionTargets(recoveryAction).size());
            assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code());
            assertTrue(box.events.indexOf(releaseAction + ":" + sandboxId)
                    > box.events.indexOf(recoveryAction + ":" + sandboxId));
            if ("pause".equals(onStop)) {
                assertEquals(List.of(), box.deletedIds,
                        "Stale polling after pause must not issue a compensation DELETE");
                assertEquals(SandboxStatus.PAUSED, store.get(key).orElseThrow().getStatus());
            } else {
                assertEquals(List.of(sandboxId), box.deletedIds,
                        "Only the release-captured DELETE may target the old sandbox");
                assertTrue(store.get(key).isEmpty());
            }
        } finally {
            allowRecoveryAction.countDown();
            allowRecoveryDescribe.countDown();
            allowReleaseAction.countDown();
        }
    }

    @Test
    void p1FailedPrimaryOwnershipSurvivesSuccessfulManagedPublishUntilExactlyOneCompensation() throws Exception {
        String key = "verify-p1-failed-primary-publish";
        String primaryId = "verify-p1-A";
        String replacementId = "verify-p1-B";
        FailedPrimaryRetentionFixture fixture = prepareFailedPrimaryRetention(key, primaryId);
        fixture.store().rawSet(key, runningRecord(null, C2_PROVIDER_TYPE));
        C2ManagedProvider replacementProvider = (C2ManagedProvider)
                fixture.gateway().getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);

        SandboxLifecycleProvider.PublishOutcome publish = replacementProvider.publishDynamicReplacement(replacementId);
        List<String> retainedAfterPublish = retainedSandboxIds(fixture.gateway(), key);
        List<String> successfulAfterPublish = List.copyOf(fixture.retainedProvider().successfulDeletes);
        GatewayResponse finalRelease = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P1_FAILED_PRIMARY_PUBLISH publish=" + publish
                + " retainedAfterPublish=" + retainedAfterPublish
                + " successfulAfterPublish=" + successfulAfterPublish
                + " primaryDeletes=" + fixture.retainedProvider().deletedIds
                + " primarySuccessfulDeletes=" + fixture.retainedProvider().successfulDeletes
                + " primaryFailedDeletes=" + fixture.retainedProvider().failedDeletes
                + " replacementDeletes=" + replacementProvider.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, publish),
                () -> assertTrue(retainedAfterPublish.contains(primaryId)
                                || successfulAfterPublish.contains(primaryId),
                        "A failed primary DELETE must remain retry-owned or be compensated by the successful publish"),
                () -> assertEquals(List.of(primaryId, primaryId), fixture.retainedProvider().deletedIds,
                        "The failed primary must receive exactly one later compensation attempt"),
                () -> assertEquals(List.of(primaryId), fixture.retainedProvider().failedDeletes),
                () -> assertEquals(List.of(primaryId), fixture.retainedProvider().successfulDeletes),
                () -> assertEquals(List.of(replacementId), replacementProvider.deletedIds),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()));
    }

    @Test
    void p1PinnedNonDynamicEntryIsPreservedAndNeedsNoRetryAfterSuccessfulManagedPublish() throws Exception {
        String key = "verify-p1-pin-publish";
        String seedId = "verify-p1-seed";
        String pinnedId = "verify-p1-pin";
        String replacementId = "verify-p1-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider pinnedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                pinnedProvider.publishReplacement(pinnedId));
        store.clearFaults();
        assertEquals(List.of(false), retainedDynamicFlags(gateway, key),
                "The pin control must enter the ledger as non-dynamic");

        store.rawSet(key, runningRecord(null, C2_PROVIDER_TYPE));
        C2ManagedProvider replacementProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.PublishOutcome publish = replacementProvider.publishDynamicReplacement(replacementId);
        List<String> retainedAfterPublish = retainedSandboxIds(gateway, key);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P1_PIN_PUBLISH publish=" + publish
                + " retainedAfterPublish=" + retainedAfterPublish
                + " pinDeletes=" + pinnedProvider.deletedIds
                + " replacementDeletes=" + replacementProvider.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, publish),
                () -> assertEquals(List.of(), retainedAfterPublish,
                        "A preserved pin has no failed-delete retry ownership after replacement"),
                () -> assertTrue(pinnedProvider.deletedIds.isEmpty(),
                        "A non-dynamic pin must not be mistaken for a failed primary and deleted"),
                () -> assertEquals(List.of(replacementId), replacementProvider.deletedIds),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void p2PublishExcludesPreviousPrimaryObjectButPreservesLaterSameTupleRestoration() throws Exception {
        String key = "verify-p2-previous-record-same-tuple";
        String seedId = "verify-p2-seed";
        String sharedId = "verify-p2-shared";
        String intermediateId = "verify-p2-intermediate";
        String replacementId = "verify-p2-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);

        C2ManagedProvider restoredProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                restoredProvider.publishDynamicReplacement(sharedId));
        store.clearFaults();
        CompletableFuture<Void> firstSharedDelete = new CompletableFuture<>();
        restoredProvider.setNextDeleteFuture(firstSharedDelete);
        C2ManagedProvider excludedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                excludedProvider.publishDynamicReplacement(intermediateId));
        assertEquals(List.of(sharedId), restoredProvider.deletedIds,
                "The future restored object must have an in-flight first DELETE");

        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                excludedProvider.publishDynamicReplacement(sharedId));
        store.clearFaults();
        store.rawSet(key, runningRecord(sharedId, C2_PROVIDER_TYPE));
        C2ManagedProvider replacementProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.PublishOutcome publish = replacementProvider.publishDynamicReplacement(replacementId);
        List<String> retainedAfterPublish = retainedSandboxIds(gateway, key);
        firstSharedDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        List<String> retainedAfterRestore = retainedSandboxIds(gateway, key);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P2_PREVIOUS_RECORD_SAME_TUPLE publish=" + publish
                + " retainedAfterPublish=" + retainedAfterPublish
                + " retainedAfterRestore=" + retainedAfterRestore
                + " restoredDeletes=" + restoredProvider.deletedIds
                + " restoredFailedDeletes=" + restoredProvider.failedDeletes
                + " restoredSuccessfulDeletes=" + restoredProvider.successfulDeletes
                + " excludedDeletes=" + excludedProvider.deletedIds
                + " replacementDeletes=" + replacementProvider.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, publish),
                () -> assertEquals(List.of(), retainedAfterPublish,
                        "The dynamic entry matching previousRecordSandboxId is adopted, not orphan-deleted"),
                () -> assertEquals(List.of(sharedId), retainedAfterRestore,
                        "A later distinct same-tuple restoration must retain independent retry ownership"),
                () -> assertTrue(excludedProvider.deletedIds.isEmpty(),
                        "The object excluded as previousRecordSandboxId must not be physically deleted"),
                () -> assertEquals(List.of(sharedId, sharedId), restoredProvider.deletedIds,
                        "The later restored object must receive exactly one successful retry"),
                () -> assertEquals(List.of(sharedId), restoredProvider.failedDeletes),
                () -> assertEquals(List.of(sharedId), restoredProvider.successfulDeletes),
                () -> assertEquals(List.of(replacementId), replacementProvider.deletedIds),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void p3KilledCustomLauncherReplacementCompensatesRetainedDynamicOrphanExactlyOnce() throws Exception {
        String key = "verify-p3-killed-custom-launcher";
        String oldPrimaryId = "verify-p3-old-primary";
        String orphanId = "verify-p3-orphan";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerLauncher("p1_status_late", LateStatusRaceLauncher.class);
        LateStatusRaceLauncher.configure(null, null, SandboxStatus.KILLED);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(oldPrimaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig seedCfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(seedCfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        store.rawSet(key, new SandboxRecord(oldPrimaryId, BASE_URL, SandboxStatus.PAUSED,
                "p1_status_late", C2_PROVIDER_TYPE, "race-config"));
        SandboxGatewayConfig killedCfg = launcherConfig("p1_status_late", C2_PROVIDER_TYPE);

        SandboxEndpoint replacement = gateway.getEndpoint(killedCfg, key).get(5, TimeUnit.SECONDS);
        String firstReplacementId = replacement.sandboxId();
        List<String> deletesAfterReplacement = List.copyOf(orphanProvider.deletedIds);
        SandboxEndpoint cachedReplacement = gateway.getEndpoint(killedCfg, key).get(5, TimeUnit.SECONDS);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P3_KILLED_REPLACEMENT replacement=" + firstReplacementId
                + " deletesAfterReplacement=" + deletesAfterReplacement
                + " orphanDeletes=" + orphanProvider.deletedIds
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " retainedAtEnd=" + retainedSandboxIds(gateway, key)
                + " launchCalls=" + LateStatusRaceLauncher.LAUNCH_CALLS.get()
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals("relaunch-1", firstReplacementId),
                () -> assertEquals(firstReplacementId, cachedReplacement.sandboxId()),
                () -> assertEquals(List.of(orphanId), deletesAfterReplacement,
                        "Stopped/KILLED replacement must hand the retained orphan to compensation"),
                () -> assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                        "Cached replacement and final release must not duplicate the orphan DELETE"),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(1, LateStatusRaceLauncher.LAUNCH_CALLS.get()),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void designStoppedReplacementCompensatesClaimSeededAfterStorePresentReconciliation() throws Exception {
        String key = "design-stopped-late-claim";
        String oldPrimaryId = "design-stopped-old-primary";
        String orphanId = "design-stopped-late-orphan";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerLauncher("p1_status_late", LateStatusRaceLauncher.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(oldPrimaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig seedCfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(seedCfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.rawSet(key, new SandboxRecord(oldPrimaryId, BASE_URL, SandboxStatus.PAUSED,
                "p1_status_late", C2_PROVIDER_TYPE, "race-config"));
        SandboxGatewayConfig killedCfg = launcherConfig("p1_status_late", C2_PROVIDER_TYPE);
        CountDownLatch statusEntered = new CountDownLatch(1);
        CountDownLatch releaseStatus = new CountDownLatch(1);
        LateStatusRaceLauncher.configure(statusEntered, releaseStatus, SandboxStatus.KILLED);

        CompletableFuture<SandboxEndpoint> replacementFuture = gateway.getEndpoint(killedCfg, key);
        assertTrue(statusEntered.await(5, TimeUnit.SECONDS));
        assertTrue(orphanProvider.deletedIds.isEmpty(),
                "Store-present reconciliation has completed without any cleanup claim");
        addRetainedClaimForFixture(gateway, key, orphanProvider, orphanId, BASE_URL, true, true);
        assertTrue(orphanProvider.deletedIds.isEmpty(),
                "The late claim must remain pending until the stopped transition");
        releaseStatus.countDown();

        SandboxEndpoint replacement = replacementFuture.get(5, TimeUnit.SECONDS);
        List<String> deletesAfterReplacement = List.copyOf(orphanProvider.deletedIds);
        SandboxEndpoint cachedReplacement = gateway.getEndpoint(killedCfg, key).get(5, TimeUnit.SECONDS);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertAll(
                () -> assertEquals("relaunch-1", replacement.sandboxId()),
                () -> assertEquals("relaunch-1", cachedReplacement.sandboxId()),
                () -> assertEquals(List.of(orphanId), deletesAfterReplacement,
                        "The stopped transition must capture and compensate the late claim"),
                () -> assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                        "Cached replacement and final release must not duplicate the late-claim DELETE"),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(1, LateStatusRaceLauncher.LAUNCH_CALLS.get()),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, key)),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void p4PrimaryDeleteAndStoreGetRestoreFailureCompleteWaiterWithoutLosingRetryOwnership() throws Exception {
        assertPrimaryDeleteRestoreFailureWaiterAndOwnership("get");
    }

    @Test
    void p4PrimaryDeleteAndStoreSetRestoreFailureCompleteWaiterWithoutLosingRetryOwnership() throws Exception {
        assertPrimaryDeleteRestoreFailureWaiterAndOwnership("set");
    }

    @Test
    void p5BlankPrimaryOrphanFailureRestoresRecordProviderAndRetryOwnership() throws Exception {
        String key = "verify-p5-blank-primary-orphan-failure";
        String orphanId = "verify-p5-orphan";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(null, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider blankPrimaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, orphanProvider, orphanId, BASE_URL, true, true);
        orphanProvider.failDeleteOnce.add(orphanId);
        GatewayResponse firstRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        String recordAfterFailure = store.rawGet(key)
                .map(record -> "present:" + record.getSandboxId()).orElse("missing");
        Object installedAfterFailure = installedProvider(gateway, key, "shell");
        List<String> retainedAfterFailure = retainedSandboxIds(gateway, key);
        GatewayResponse secondRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P5_BLANK_PRIMARY_ORPHAN_FAILURE firstRelease=" + firstRelease.code()
                + " recordAfterFailure=" + recordAfterFailure
                + " providerRestored=" + (installedAfterFailure == blankPrimaryProvider)
                + " retainedAfterFailure=" + retainedAfterFailure
                + " orphanDeletes=" + orphanProvider.deletedIds
                + " orphanFailedDeletes=" + orphanProvider.failedDeletes
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " blankPrimaryDeletes=" + blankPrimaryProvider.deletedIds
                + " secondRelease=" + secondRelease.code()
                + " secondReleaseMessage=" + secondRelease.message());

        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), firstRelease.code()),
                () -> assertEquals("present:null", recordAfterFailure,
                        "A blank primary was not physically deleted, so orphan failure must restore its record"),
                () -> assertSame(blankPrimaryProvider, installedAfterFailure,
                        "The blank primary provider must be restored with its record"),
                () -> assertEquals(List.of(orphanId), retainedAfterFailure,
                        "The failed dynamic orphan must remain retry-owned"),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), secondRelease.code(),
                        "Retrying the restored blank primary and orphan must succeed"),
                () -> assertEquals(Boolean.TRUE, secondRelease.data()),
                () -> assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds),
                () -> assertEquals(List.of(orphanId), orphanProvider.failedDeletes),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertTrue(blankPrimaryProvider.deletedIds.isEmpty(),
                        "A blank ID has no physical primary DELETE"),
                () -> assertTrue(store.rawGet(key).isEmpty(),
                        "The successful retry must finally remove the restored blank record"),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void p6KeepPreservesPrimaryAndPinWithoutDroppingDynamicOrphanRetryOwnership() throws Exception {
        String key = "verify-p6-keep-retained-orphan";
        String seedId = "verify-p6-seed";
        String pinnedId = "verify-p6-pin";
        String orphanId = "verify-p6-orphan";
        String primaryId = "verify-p6-primary";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider pinnedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                pinnedProvider.publishReplacement(pinnedId));
        store.clearFaults();
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        GatewayResponse keep = gateway.releaseSandbox(key, "keep").get(5, TimeUnit.SECONDS);
        List<String> retainedAfterKeep = retainedSandboxIds(gateway, key);
        List<String> orphanSuccessAfterKeep = List.copyOf(orphanProvider.successfulDeletes);
        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P6_KEEP_RETAINED_ORPHAN keep=" + keep.code()
                + " retainedAfterKeep=" + retainedAfterKeep
                + " orphanSuccessAfterKeep=" + orphanSuccessAfterKeep
                + " orphanDeletes=" + orphanProvider.deletedIds
                + " pinDeletes=" + pinnedProvider.deletedIds
                + " primaryDeletes=" + primaryProvider.deletedIds
                + " retry=" + retry.code()
                + " retryMessage=" + retry.message());

        assertAll(
                () -> assertEquals(StatusCode.SUCCESS.getCode(), keep.code()),
                () -> assertTrue(retainedAfterKeep.contains(orphanId) || orphanSuccessAfterKeep.contains(orphanId),
                        "keep must not silently clear the dynamic orphan's retry ownership"),
                () -> assertTrue(pinnedProvider.deletedIds.isEmpty(),
                        "keep must not delete the non-dynamic pin"),
                () -> assertTrue(primaryProvider.deletedIds.isEmpty(),
                        "keep must not delete the current primary"),
                () -> assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                        "The retained orphan must be compensated exactly once, either at keep or later retry"),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), retry.code()),
                () -> assertEquals("Sandbox record not found", retry.message()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void p6EvictDeletesExpiredPrimaryButNotPinOrFailedPrimaryRetryOwnership() throws Exception {
        String key = "verify-p6-evict-non-dynamic-disposition";
        String failedPrimaryId = "verify-p6-failed-primary";
        String pinnedId = "verify-p6-evict-pin";
        String expiredPrimaryId = "verify-p6-expired-primary";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2o", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(expiredPrimaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider expiredProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider pinnedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        C2ManagedProvider retainedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2o").get(5, TimeUnit.SECONDS);
        retainedProvider.failDeleteOnce.add(failedPrimaryId);
        assertThrows(ExecutionException.class,
                () -> retainedProvider.deleteSandbox(failedPrimaryId).get(5, TimeUnit.SECONDS));
        addRetainedClaimForFixture(gateway, key, pinnedProvider, pinnedId, BASE_URL, false, false);
        addRetainedClaimForFixture(gateway, key, retainedProvider, failedPrimaryId, BASE_URL, false, true);
        FailedPrimaryRetentionFixture fixture = new FailedPrimaryRetentionFixture(
                store, gateway, cfg, retainedProvider, failedPrimaryId);
        assertEquals(List.of(false, false), retainedDynamicFlags(fixture.gateway(), key),
                "The fixture must contain two non-dynamic entries with different cleanup dispositions");

        double nowSec = System.currentTimeMillis() / 1000.0d;
        fixture.store().age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        fixture.gateway().evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        List<String> retainedAfterEvict = retainedSandboxIds(fixture.gateway(), key);
        List<String> failedPrimarySuccessAfterEvict =
                List.copyOf(fixture.retainedProvider().successfulDeletes);
        GatewayResponse retry = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P6_EVICT_NON_DYNAMIC_DISPOSITION retainedAfterEvict=" + retainedAfterEvict
                + " failedPrimarySuccessAfterEvict=" + failedPrimarySuccessAfterEvict
                + " failedPrimaryDeletes=" + fixture.retainedProvider().deletedIds
                + " failedPrimarySuccessfulDeletes=" + fixture.retainedProvider().successfulDeletes
                + " pinDeletes=" + pinnedProvider.deletedIds
                + " expiredPrimaryDeletes=" + expiredProvider.deletedIds
                + " retry=" + retry.code()
                + " retryMessage=" + retry.message());

        assertAll(
                () -> assertTrue(retainedAfterEvict.contains(failedPrimaryId)
                                || failedPrimarySuccessAfterEvict.contains(failedPrimaryId),
                        "TTL eviction must preserve or compensate genuine failed-primary ownership"),
                () -> assertTrue(pinnedProvider.deletedIds.isEmpty(),
                        "TTL eviction of another primary must not delete a preserved non-dynamic pin"),
                () -> assertEquals(List.of(expiredPrimaryId), expiredProvider.deletedIds,
                        "The expired current primary must still be deleted exactly once"),
                () -> assertEquals(List.of(failedPrimaryId, failedPrimaryId),
                        fixture.retainedProvider().deletedIds,
                        "The failed primary must be compensated once at eviction or later retry"),
                () -> assertEquals(List.of(failedPrimaryId), fixture.retainedProvider().successfulDeletes),
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), retry.code()),
                () -> assertEquals("Sandbox record not found", retry.message()),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()));
    }

    @Test
    void x1SameIdDifferentBaseUrlRetainsIndependentOwnershipThroughPublishAndRelease() throws Exception {
        String key = "verify-x1-same-id-different-url";
        String seedId = "verify-x1-seed";
        String sharedId = "verify-x1-shared";
        String urlOne = BASE_URL + "/retained-one";
        String urlTwo = BASE_URL + "/primary-two";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, new SandboxRecord(
                seedId, urlOne, SandboxStatus.RUNNING, "pre_deploy", C2_PROVIDER_TYPE, "race-config"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(sharedId));
        store.clearFaults();

        store.rawSet(key, new SandboxRecord(
                seedId, urlTwo, SandboxStatus.RUNNING, "pre_deploy", C2_PROVIDER_TYPE, "race-config"));
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.PublishOutcome publish = primaryProvider.publishDynamicReplacement(sharedId);
        List<String> retainedAfterPublish = retainedSandboxIds(gateway, key);
        List<String> orphanSuccessAfterPublish = List.copyOf(orphanProvider.successfulDeletes);
        List<String> primaryDeletesAfterPublish = List.copyOf(primaryProvider.deletedIds);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("X1_SAME_ID_DIFFERENT_URL publish=" + publish
                + " retainedAfterPublish=" + retainedAfterPublish
                + " orphanSuccessAfterPublish=" + orphanSuccessAfterPublish
                + " primaryDeletesAfterPublish=" + primaryDeletesAfterPublish
                + " orphanUrl=" + orphanProvider.getSandboxBaseUrl()
                + " primaryUrl=" + primaryProvider.getSandboxBaseUrl()
                + " orphanDeletes=" + orphanProvider.deletedIds
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " primaryDeletes=" + primaryProvider.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED, publish),
                () -> assertEquals(urlOne, orphanProvider.getSandboxBaseUrl()),
                () -> assertEquals(urlTwo, primaryProvider.getSandboxBaseUrl()),
                () -> assertTrue(retainedAfterPublish.contains(sharedId)
                                || orphanSuccessAfterPublish.contains(sharedId),
                        "ID-only exclusion must not discard the distinct (same ID, U1) ownership"),
                () -> assertEquals(List.of(), primaryDeletesAfterPublish,
                        "Publishing the U2 primary must not delete that primary"),
                () -> assertEquals(List.of(sharedId), orphanProvider.deletedIds,
                        "The U1 object must receive independent compensation exactly once"),
                () -> assertEquals(List.of(sharedId), orphanProvider.successfulDeletes),
                () -> assertEquals(List.of(sharedId), primaryProvider.deletedIds,
                        "Successful release must delete only the U2 primary once"),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void x2aAdoptingOldPrimaryWithoutPublishingCandidateStillCompensatesDynamicOrphan() throws Exception {
        String key = "verify-x2a-adopt-old-primary";
        String primaryId = "verify-x2a-P";
        String orphanId = "verify-x2a-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        Boolean verificationAfterFault = storeVerificationRequired(gateway, key);

        C2ManagedProvider adoptedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxEndpoint adoptedEndpoint = gateway.getEndpoint(cfg, key).get(5, TimeUnit.SECONDS);
        Object cachedProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        String storeIdAfterAdoptions = store.rawSandboxId(key);
        List<String> deletesAfterAdoptions = List.copyOf(orphanProvider.deletedIds);
        List<String> retainedAfterAdoptions = retainedSandboxIds(gateway, key);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("X2A_ADOPT_OLD_PRIMARY verificationAfterFault=" + verificationAfterFault
                + " adoptedProviderId=" + adoptedProvider.getSandboxId()
                + " adoptedEndpointId=" + adoptedEndpoint.sandboxId()
                + " storeIdAfterAdoptions=" + storeIdAfterAdoptions
                + " deletesAfterAdoptions=" + deletesAfterAdoptions
                + " retainedAfterAdoptions=" + retainedAfterAdoptions
                + " orphanDeletesAfterRelease=" + orphanProvider.deletedIds
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " adoptedPrimaryDeletes=" + adoptedProvider.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(primaryId, adoptedProvider.getSandboxId(),
                        "The fixture must only adopt P, never publish B"),
                () -> assertEquals(primaryId, adoptedEndpoint.sandboxId()),
                () -> assertSame(adoptedProvider, cachedProvider),
                () -> assertEquals(primaryId, storeIdAfterAdoptions),
                () -> assertEquals(List.of(orphanId), deletesAfterAdoptions,
                        "Normal P-only reacquisition must compensate the retained dynamic B exactly once"),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                        "Final release must not duplicate a B compensated during reacquisition"),
                () -> assertEquals(List.of(primaryId), adoptedProvider.deletedIds),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void x2bStorePresentReconciliationDoesNotSkipRestoredDynamicOrphan() throws Exception {
        String key = "verify-x2b-store-present-restored-orphan";
        String seedId = "verify-x2b-seed";
        String orphanId = "verify-x2b-O";
        String primaryId = "verify-x2b-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        CompletableFuture<Void> firstOrphanDelete = new CompletableFuture<>();
        orphanProvider.setNextDeleteFuture(firstOrphanDelete);
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                primaryProvider.publishDynamicReplacement(primaryId));
        firstOrphanDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        Boolean verificationAfterRestore = storeVerificationRequired(gateway, key);
        String storeIdAfterRestore = store.rawSandboxId(key);

        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0d, ttlCfg).get(5, TimeUnit.SECONDS);
        List<String> deletesAfterEvict = List.copyOf(orphanProvider.deletedIds);
        Boolean verificationAfterEvict = storeVerificationRequired(gateway, key);
        Object acquiredProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxEndpoint acquiredEndpoint = gateway.getEndpoint(cfg, key).get(5, TimeUnit.SECONDS);
        String storeIdAfterNormalRoutes = store.rawSandboxId(key);
        List<String> deletesAfterNormalRoutes = List.copyOf(orphanProvider.deletedIds);
        List<String> retainedAfterNormalRoutes = retainedSandboxIds(gateway, key);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("X2B_STORE_PRESENT_RESTORE verificationAfterRestore=" + verificationAfterRestore
                + " storeIdAfterRestore=" + storeIdAfterRestore
                + " deletesAfterEvict=" + deletesAfterEvict
                + " verificationAfterEvict=" + verificationAfterEvict
                + " acquiredEndpointId=" + acquiredEndpoint.sandboxId()
                + " storeIdAfterNormalRoutes=" + storeIdAfterNormalRoutes
                + " deletesAfterNormalRoutes=" + deletesAfterNormalRoutes
                + " retainedAfterNormalRoutes=" + retainedAfterNormalRoutes
                + " orphanDeletesAfterRelease=" + orphanProvider.deletedIds
                + " orphanFailedDeletes=" + orphanProvider.failedDeletes
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " primaryDeletes=" + primaryProvider.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(Boolean.TRUE, verificationAfterRestore,
                        "The failed best-effort DELETE must restore verification for this fixture"),
                () -> assertEquals(primaryId, storeIdAfterRestore),
                () -> assertSame(primaryProvider, acquiredProvider,
                        "Store-present reconciliation must retain the valid B provider"),
                () -> assertEquals(primaryId, acquiredEndpoint.sandboxId()),
                () -> assertEquals(primaryId, storeIdAfterNormalRoutes),
                () -> assertEquals(List.of(orphanId, orphanId), deletesAfterNormalRoutes,
                        "evictIdle/getOrCreateProvider/getEndpoint must retry O even though Store contains B"),
                () -> assertEquals(List.of(orphanId), orphanProvider.failedDeletes),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds,
                        "Final release must not duplicate an orphan already retried by a normal route"),
                () -> assertEquals(List.of(primaryId), primaryProvider.deletedIds),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void c6bRestoreDoubleFailureDoesNotHideDynamicOrphanFromNormalRetryRoutes() throws Exception {
        String key = "verify-c6b-dynamic-after-restore-double-failure";
        String seedId = "verify-c6b-seed";
        String orphanId = "verify-c6b-O";
        String primaryId = "verify-c6b-A";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);

        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        primaryProvider.setNextDeleteFuture(primaryDelete);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertEquals(List.of(primaryId), primaryProvider.deletedIds);
        CompletableFuture<Object> waiter = gateway.getOrCreateProvider(cfg, key, "shell");
        assertFalse(waiter.isDone());
        store.failNextGet.set(true);
        primaryDelete.completeExceptionally(new IllegalStateException("simulated primary delete failure"));
        GatewayResponse failedRelease = release.get(5, TimeUnit.SECONDS);
        store.clearFaults();
        C2ManagedProvider waiterProvider = (C2ManagedProvider) waiter.get(5, TimeUnit.SECONDS);
        Boolean verificationAfterFailure = storeVerificationRequired(gateway, key);
        List<String> retainedAfterFailure = retainedSandboxIds(gateway, key);
        List<Boolean> flagsAfterFailure = retainedDynamicFlags(gateway, key);
        SandboxEndpoint normalEndpoint = gateway.getEndpoint(cfg, key).get(5, TimeUnit.SECONDS);
        Object normalProvider = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        gateway.evictIdle(System.currentTimeMillis() / 1000.0d, ttlCfg).get(5, TimeUnit.SECONDS);
        List<String> orphanDeletesAfterNormalRoutes = List.copyOf(orphanProvider.deletedIds);
        Boolean verificationAfterNormalRoutes = storeVerificationRequired(gateway, key);
        GatewayResponse secondRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("C6B_DYNAMIC_RESTORE_DOUBLE_FAILURE failedRelease=" + failedRelease.code()
                + " verificationAfterFailure=" + verificationAfterFailure
                + " retainedAfterFailure=" + retainedAfterFailure
                + " flagsAfterFailure=" + flagsAfterFailure
                + " normalEndpointId=" + normalEndpoint.sandboxId()
                + " orphanDeletesAfterNormalRoutes=" + orphanDeletesAfterNormalRoutes
                + " verificationAfterNormalRoutes=" + verificationAfterNormalRoutes
                + " orphanDeletesAfterSecondRelease=" + orphanProvider.deletedIds
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " nonDynamicPrimaryDeletes=" + primaryProvider.deletedIds
                + " secondRelease=" + secondRelease.code());

        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code()),
                () -> assertTrue(waiter.isDone(), "The queued waiter must complete despite the restore failure"),
                () -> assertSame(waiterProvider, normalProvider),
                () -> assertEquals(List.of(orphanId), orphanDeletesAfterNormalRoutes,
                        "verification=false must not hide the dynamic orphan from every normal retry route"),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                        "The second release must not duplicate an orphan compensated by a normal route"),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), secondRelease.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void c10aSuccessfulKeepReusesPrimaryWithoutDeletingItPinOrDroppingDynamicOrphan() throws Exception {
        String key = "verify-c10a-keep-reuse";
        String pinnedId = "verify-c10a-N";
        String orphanId = "verify-c10a-O";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2o", C2ManagedProvider.class);
        MockJiuwenBox box = new MockJiuwenBox("verify-c10a-B");
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));
        SandboxGatewayConfig c2Cfg = preDeployConfig(C2_PROVIDER_TYPE);
        execShellOk(gateway, cfg, key);
        String primaryId = store.rawSandboxId(key);

        C2ManagedProvider pinnedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(c2Cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                pinnedProvider.publishReplacement(pinnedId));
        store.clearFaults();
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(c2Cfg, key, "c2o").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();
        assertEquals(primaryId, store.rawSandboxId(key));

        GatewayResponse keep = gateway.releaseSandbox(key, "keep").get(5, TimeUnit.SECONDS);
        List<String> retainedAfterKeep = retainedSandboxIds(gateway, key);
        List<String> orphanSuccessAfterKeep = List.copyOf(orphanProvider.successfulDeletes);
        execShellOk(gateway, cfg, key);
        String reusedId = store.rawSandboxId(key);
        int postsAfterReuse = box.postSeq.get();
        List<String> primaryDeletesAfterReuse = List.copyOf(box.deletedIds);
        GatewayResponse finalRelease = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("C10A_KEEP_REUSE keep=" + keep.code()
                + " primaryId=" + primaryId
                + " reusedId=" + reusedId
                + " postsAfterReuse=" + postsAfterReuse
                + " retainedAfterKeep=" + retainedAfterKeep
                + " orphanSuccessAfterKeep=" + orphanSuccessAfterKeep
                + " orphanDeletes=" + orphanProvider.deletedIds
                + " orphanSuccessfulDeletes=" + orphanProvider.successfulDeletes
                + " pinDeletes=" + pinnedProvider.deletedIds
                + " boxDeletesAfterReuse=" + primaryDeletesAfterReuse
                + " boxDeletesAtEnd=" + box.deletedIds
                + " finalRelease=" + finalRelease.code());

        assertAll(
                () -> assertEquals(StatusCode.SUCCESS.getCode(), keep.code()),
                () -> assertEquals(primaryId, reusedId, "Successful keep must reuse the existing B"),
                () -> assertEquals(1, postsAfterReuse,
                        "Reusing kept B must not issue another create POST"),
                () -> assertTrue(retainedAfterKeep.contains(orphanId)
                                || orphanSuccessAfterKeep.contains(orphanId),
                        "Successful keep must not silently drop O's retry ownership"),
                () -> assertTrue(pinnedProvider.deletedIds.isEmpty(),
                        "Non-dynamic N must never be auto-deleted"),
                () -> assertFalse(primaryDeletesAfterReuse.contains(primaryId),
                        "B must not be deleted by keep or reuse"),
                () -> assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                        "O must be compensated once at keep/reuse or final release"),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(List.of(primaryId), box.deletedIds,
                        "Only the explicit final release may delete B"),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), finalRelease.code()));
    }

    @Test
    void designExplicitRetrySurvivesOtherPrimarySuccessAndCompensatesOnce() throws Exception {
        String key = "design-explicit-retry-other-primary";
        String primaryId = "design-X";
        String nextPrimaryId = "design-X2";
        String orphanId = "design-Y";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, false, true);
        CompletableFuture<Void> orphanDelete = new CompletableFuture<>();
        provider.setNextDeleteFuture(orphanDelete);

        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                provider.publishDynamicReplacement(nextPrimaryId));
        assertEquals(List.of(orphanId), provider.deletedIds);
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of(nextPrimaryId), provider.successfulDeletes);
        orphanDelete.completeExceptionally(new IllegalStateException("explicit retry failure"));

        assertEquals(List.of(orphanId), retainedSandboxIds(gateway, key));
        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), retry.code()),
                () -> assertEquals("Sandbox record not found", retry.message()),
                () -> assertEquals(List.of(orphanId, nextPrimaryId, orphanId), provider.deletedIds),
                () -> assertEquals(List.of(orphanId), provider.failedDeletes),
                () -> assertEquals(List.of(nextPrimaryId, orphanId), provider.successfulDeletes),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void designLaterIdentityMergesIntoActiveFlightForEveryOutcome() throws Exception {
        for (String outcome : List.of("success", "failedFuture", "synchronousThrow", "nullFuture")) {
            String key = "design-flight-merge-" + outcome;
            String primaryId = key + "-P";
            String orphanId = key + "-O";
            C2ManagedProvider.reset();
            SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
            FaultStore store = new FaultStore();
            store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
            SandboxGateway gateway = new SandboxGateway(null, store);
            SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
            C2ManagedProvider provider = (C2ManagedProvider)
                    gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
            Object first = addRetainedClaimForFixture(
                    gateway, key, provider, orphanId, BASE_URL, true, true);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            provider.gateNextDeleteOutcome(entered, release);
            CompletableFuture<Void> failedPhysical = new CompletableFuture<>();
            IllegalStateException cause = new IllegalStateException("merged " + outcome);
            switch (outcome) {
                case "failedFuture" -> provider.setNextDeleteFuture(failedPhysical);
                case "synchronousThrow" -> provider.throwOnNextDelete(cause);
                case "nullFuture" -> provider.returnNullOnNextDelete();
                default -> {
                    // The default completed future is the success outcome.
                }
            }

            CompletableFuture<Object> firstRoute = CompletableFuture.supplyAsync(
                    () -> gateway.getOrCreateProvider(cfg, key, "shell").join(), executor);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Object second = addRetainedClaimForFixture(
                    gateway, key, provider, orphanId, BASE_URL, true, true);
            assertNotSame(first, second);
            assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
            assertEquals(List.of(orphanId), provider.deletedIds,
                    "A later identity must merge without a second physical call");
            assertEquals(List.of(), retainedSandboxIds(gateway, key));
            release.countDown();
            if ("failedFuture".equals(outcome)) {
                failedPhysical.completeExceptionally(cause);
            }
            assertSame(provider, firstRoute.get(5, TimeUnit.SECONDS));

            if ("success".equals(outcome)) {
                assertEquals(List.of(), retainedSandboxIds(gateway, key));
                assertEquals(List.of(orphanId), provider.successfulDeletes);
            } else {
                assertEquals(List.of(orphanId, orphanId), sortedRetainedIds(gateway, key),
                        "Failed/sync/null outcomes must restore both merged identities");
                assertSame(provider, gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
                assertEquals(List.of(orphanId, orphanId), provider.deletedIds,
                        "Both restored identities must share exactly one retry");
                assertEquals(List.of(), retainedSandboxIds(gateway, key));
            }
            assertReleaseOk(gateway, key, "delete");
            assertEquals(0, gateway.trackedGenerationCount());
        }
    }

    @Test
    void designFailureAfterReclaimRestoresOnlyRetryAndStaleSuccessFencesScope() throws Exception {
        String key = "design-post-reclaim-failure";
        String orphanId = "design-post-reclaim-O";
        ConfirmedOrphanFixture fixture = prepareConfirmedOrphanDeleteInFlight(
                key, "design-post-reclaim-P", orphanId);
        fixture.physicalDelete().completeExceptionally(new IllegalStateException("post-reclaim failure"));
        assertThrows(ExecutionException.class, () -> fixture.eviction().get(5, TimeUnit.SECONDS));
        assertAll(
                () -> assertEquals(1, fixture.gateway().trackedGenerationCount()),
                () -> assertEquals(List.of(orphanId), retainedSandboxIds(fixture.gateway(), key)),
                () -> assertTrue(fixture.store().rawGet(key).isEmpty()),
                () -> assertEquals(null, installedProvider(fixture.gateway(), key, "shell")));

        C2ManagedProvider recreated = (C2ManagedProvider) fixture.gateway()
                .getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(key, fixture.store().rawSandboxId(key));
        assertEquals(List.of(orphanId, orphanId), fixture.orphanProvider().deletedIds);
        assertReleaseOk(fixture.gateway(), key, "delete");
        assertEquals(List.of(key), recreated.deletedIds);
        assertEquals(0, fixture.gateway().trackedGenerationCount());

        ConfirmedOrphanFixture success = prepareConfirmedOrphanDeleteInFlight(
                "design-stale-scope-success", "design-stale-scope-P", "design-stale-scope-O");
        C2ManagedProvider fresh = (C2ManagedProvider) success.gateway()
                .getOrCreateProvider(success.config(), "design-stale-scope-success", "shell")
                .get(5, TimeUnit.SECONDS);
        success.physicalDelete().complete(null);
        success.eviction().get(5, TimeUnit.SECONDS);
        assertFalse(fresh.context.generationScope().isInvalidated(),
                "Stale-scope success must not invalidate a fresh generation");
        assertSame(fresh, success.gateway().getOrCreateProvider(
                success.config(), "design-stale-scope-success", "shell").get(5, TimeUnit.SECONDS));
        assertReleaseOk(success.gateway(), "design-stale-scope-success", "delete");
    }

    @Test
    void designSameKeyDistinctSameTupleObjectsShareOneDeleteAndBothSettle() throws Exception {
        String key = "design-same-key-identity";
        String orphanId = "design-same-key-O";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord("design-same-key-P", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        Object first = addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, true, true);
        Object second = addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, true, true);

        assertNotSame(first, second);
        assertEquals(List.of(orphanId, orphanId), retainedSandboxIds(gateway, key));
        assertReleaseOk(gateway, key, "delete");
        assertAll(
                () -> assertEquals(1L, provider.deletedIds.stream().filter(orphanId::equals).count()),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, key)),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    @Test
    void designGroupedSuffixFirstSynchronousFailureRestoresWholeBatch() throws Exception {
        assertGroupedSuffixOwnership("first", "synchronousThrow");
    }

    @Test
    void designGroupedSuffixMiddleFailedFutureRestoresFailedGroupAndSingleton() throws Exception {
        assertGroupedSuffixOwnership("middle", "failedFuture");
    }

    @Test
    void designGroupedSuffixMiddleNullFutureRestoresFailedGroupAndSingleton() throws Exception {
        assertGroupedSuffixOwnership("middle", "nullFuture");
    }

    @Test
    void designExpiredPrimariesSharingTupleHaveOneCallAndOutcomeCorrectOwnership() throws Exception {
        for (String outcome : List.of("success", "failedFuture")) {
            List<String> keys = List.of("a", "b");
            String sharedId = "design-expired-shared-" + outcome;
            C2ManagedProvider.reset();
            SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
            FaultStore store = new FaultStore();
            SandboxGateway gateway = new SandboxGateway(null, store);
            SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
            RetainedActiveProviders first = prepareRetainedPrimaryOnGateway(
                    gateway, cfg, store, keys.get(0), sharedId, true);
            RetainedActiveProviders second = prepareRetainedPrimaryOnGateway(
                    gateway, cfg, store, keys.get(1), sharedId, true);
            double nowSec = System.currentTimeMillis() / 1000.0d;
            store.age(keys.get(0), nowSec - 120.0d);
            store.age(keys.get(1), nowSec - 120.0d);
            SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
            ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
            IllegalStateException cause = new IllegalStateException("shared primary failure");
            if ("failedFuture".equals(outcome)) {
                first.capturedProvider().setNextDeleteFuture(CompletableFuture.failedFuture(cause));
            }

            if ("failedFuture".equals(outcome)) {
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS));
                assertSame(cause, rootCause(failure));
                assertEquals(List.of(sharedId), retainedSandboxIds(gateway, keys.get(0)));
                assertEquals(List.of(sharedId), retainedSandboxIds(gateway, keys.get(1)));
                assertEquals(2, gateway.trackedGenerationCount());
                gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
                assertEquals(List.of(sharedId, sharedId), first.capturedProvider().deletedIds);
            } else {
                gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
                assertEquals(List.of(sharedId), first.capturedProvider().deletedIds);
            }
            assertTrue(second.capturedProvider().deletedIds.isEmpty());
            assertEquals(List.of(), retainedSandboxIds(gateway, keys.get(0)));
            assertEquals(List.of(), retainedSandboxIds(gateway, keys.get(1)));
            assertEquals(0, gateway.trackedGenerationCount());
        }
    }

    @Test
    void designDirectEndpointStorePresentCompensatesOrphanAndKeepsProvider() throws Exception {
        assertStorePresentCleanupRoute("endpoint");
    }

    @Test
    void designProviderOnlyStorePresentCompensatesOrphanAndKeepsProvider() throws Exception {
        assertStorePresentCleanupRoute("provider");
    }

    @Test
    void designTtlOnlyStorePresentCompensatesOrphanAndKeepsProvider() throws Exception {
        assertStorePresentCleanupRoute("ttl");
    }

    @Test
    void designPublishDispositionTableUsesProvenanceIdentityAndFullTuples() throws Exception {
        String key = "design-publish-dispositions";
        String previousId = "design-previous";
        String newId = "design-new";
        String orphanId = "design-orphan";
        String failedPrimaryId = "design-failed-primary";
        String otherUrl = BASE_URL + "/other";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(previousId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, provider, "design-pin", BASE_URL, false, false);
        addRetainedClaimForFixture(gateway, key, provider, previousId, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, provider, newId, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, provider, failedPrimaryId, BASE_URL, false, true);
        addRetainedClaimForFixture(gateway, key, provider, newId, otherUrl, true, true);

        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                provider.publishDynamicReplacement(newId));
        assertAll(
                () -> assertEquals(List.of(orphanId, failedPrimaryId, newId), provider.deletedIds),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, key)),
                () -> assertEquals(1L, provider.deletedIds.stream().filter(newId::equals).count(),
                        "Only the cross-baseUrl new-ID claim may be deleted at publish"));
        assertReleaseOk(gateway, key, "delete");
        assertEquals(2L, provider.deletedIds.stream().filter(newId::equals).count());
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void designKeepAndPauseDoNoOrphanDeleteAndRetainLaterRetry() throws Exception {
        for (String onStop : List.of("keep", "pause")) {
            String key = "design-no-orphan-chain-" + onStop;
            String orphanId = key + "-O";
            C2ManagedProvider.reset();
            SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
            FaultStore store = new FaultStore();
            store.rawSet(key, runningRecord(key + "-P", C2_PROVIDER_TYPE));
            SandboxGateway gateway = new SandboxGateway(null, store);
            SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
            C2ManagedProvider provider = (C2ManagedProvider)
                    gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
            addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, true, true);

            GatewayResponse response = gateway.releaseSandbox(key, onStop).get(5, TimeUnit.SECONDS);
            assertEquals(StatusCode.SUCCESS.getCode(), response.code());
            assertTrue(provider.deletedIds.isEmpty(), onStop + " must not run orphan DELETE");
            assertEquals(List.of(orphanId), retainedSandboxIds(gateway, key));
            if ("keep".equals(onStop)) {
                assertTrue(store.rawGet(key).isEmpty(),
                        "Keep detaches Store state without deleting the physical primary");
            } else {
                assertTrue(store.rawGet(key).isPresent());
                assertEquals(List.of(key + "-P"), provider.stoppedIds);
                assertEquals(SandboxStatus.PAUSED, store.rawGet(key).orElseThrow().getStatus());
            }
            gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
            assertEquals(List.of(orphanId), provider.deletedIds);
            assertEquals(List.of(orphanId), provider.successfulDeletes);
            assertEquals(0, gateway.trackedGenerationCount());
        }
    }

    @Test
    void designBlankPrimaryOrphanSuccessIncludesExplicitRetry() throws Exception {
        assertBlankPrimaryOutcomes(false);
    }

    @Test
    void designBlankPrimaryOrphanFailureRestoresBlankAndExplicitSuffix() throws Exception {
        assertBlankPrimaryOutcomes(true);
    }

    @Test
    void designFinalOnlyPublicDeleteClearsVerificationAndTransferredCacheCleanup() throws Exception {
        String key = "design-final-only-cache";
        String deletedId = "design-final-only-D";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(key + "-seed", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider captured = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.failPostWriteSet.set(true);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                captured.publishDynamicReplacement(deletedId));
        store.clearFaults();
        assertTrue(storeVerificationRequired(gateway, key));
        store.rawHdel(key);

        gateway.deleteSandbox(runningRecord(deletedId, C2_PROVIDER_TYPE)).get(5, TimeUnit.SECONDS);
        assertAll(
                () -> assertEquals(List.of(deletedId), captured.deletedIds),
                () -> assertEquals(List.of(deletedId), captured.evictionCleanupIds),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, key)),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
        GatewayResponse missing = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), missing.code());
        assertEquals(List.of(deletedId), captured.deletedIds, "No duplicate final-only DELETE");
    }

    @Test
    void designReclaimReadFailureHasStoreAbsentFollowUpWithoutTtlOrDuplicateDelete() throws Exception {
        String key = "design-r3-follow-up";
        String deletedId = "design-r3-follow-up-D";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(key + "-seed", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider captured = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                captured.publishDynamicReplacement(deletedId));
        store.clearFaults();
        store.rawHdel(key);
        CompletableFuture<Void> physical = new CompletableFuture<>();
        captured.setNextDeleteFuture(physical);
        CompletableFuture<Void> deletion = gateway.deleteSandbox(runningRecord(deletedId, C2_PROVIDER_TYPE));
        store.failNextGet.set(true);
        physical.complete(null);

        deletion.get(5, TimeUnit.SECONDS);
        assertEquals(1, gateway.trackedGenerationCount());
        assertTrue(captured.evictionCleanupIds.isEmpty());
        GatewayResponse followUp = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), followUp.code()),
                () -> assertEquals("Sandbox record not found", followUp.message()),
                () -> assertEquals(0, gateway.trackedGenerationCount()),
                () -> assertEquals(List.of(deletedId), captured.deletedIds),
                () -> assertEquals(List.of(deletedId), captured.successfulDeletes));
    }

    @Test
    void remediationAZeroOrphanBlankReleaseInvokesLauncherWithoutPrimarySuccess() throws Exception {
        String key = "remediation-a-zero-blank-release";
        C2ManagedProvider.reset();
        RecordingBlankLauncher.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerLauncher("remediation_blank", RecordingBlankLauncher.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, new SandboxRecord(
                null, BASE_URL, SandboxStatus.RUNNING, "remediation_blank", C2_PROVIDER_TYPE, "race-config"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = launcherConfig("remediation_blank", C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        RecordingBlankLauncher.FAIL_DELETES.set(true);

        GatewayResponse failed = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), failed.code()),
                () -> assertEquals(1, RecordingBlankLauncher.DELETED_IDS.size()),
                () -> assertEquals(null, RecordingBlankLauncher.DELETED_IDS.get(0)),
                () -> assertTrue(store.rawGet(key).isPresent(),
                        "Blank launcher failure must restore the record because primaryDeleteSucceeded stays false"),
                () -> assertSame(provider, installedProvider(gateway, key, "shell")));

        RecordingBlankLauncher.FAIL_DELETES.set(false);
        GatewayResponse succeeded = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), succeeded.code());
        assertEquals(2, RecordingBlankLauncher.DELETED_IDS.size());
        assertTrue(store.rawGet(key).isEmpty());
    }

    @Test
    void remediationAExpiredBlankTtlUsesOriginalLauncherOrderAndNoRepeat() throws Exception {
        String blankKey = "a-remediation-blank-ttl";
        String primaryKey = "b-remediation-nonblank-ttl";
        String primaryId = "remediation-ttl-B";
        RecordingBlankLauncher.reset();
        SandboxRegistry.registerLauncher("remediation_blank", RecordingBlankLauncher.class);
        FaultStore store = new FaultStore();
        store.rawSet(blankKey, new SandboxRecord(
                null, BASE_URL, SandboxStatus.RUNNING, "remediation_blank", C2_PROVIDER_TYPE, "race-config"));
        store.rawSet(primaryKey, new SandboxRecord(
                primaryId, BASE_URL, SandboxStatus.RUNNING, "remediation_blank", C2_PROVIDER_TYPE, "race-config"));
        SandboxGateway gateway = new SandboxGateway(null, store);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(blankKey, nowSec - 120.0d);
        store.age(primaryKey, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = launcherConfig("remediation_blank", C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);

        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(2, RecordingBlankLauncher.DELETED_IDS.size());
        assertEquals(null, RecordingBlankLauncher.DELETED_IDS.get(0));
        assertEquals(primaryId, RecordingBlankLauncher.DELETED_IDS.get(1));
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        assertEquals(2, RecordingBlankLauncher.DELETED_IDS.size(),
                "The next sweep must not repeat settled blank callbacks");
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void remediationBJoinedOrphanFailureHoldsReleaseAndRestoresSuffix() throws Exception {
        assertJoinedReleaseOrphanOutcome(false);
    }

    @Test
    void remediationBJoinedOrphanSuccessPreservesSequentialReleaseOrder() throws Exception {
        assertJoinedReleaseOrphanOutcome(true);
    }

    @Test
    void remediationCPauseRestoreReadFailureKeepsPrimaryNoCleanup() throws Exception {
        assertPauseDoubleFaultDisposition("read");
    }

    @Test
    void remediationCPauseRestoreWriteFailureKeepsPrimaryNoCleanup() throws Exception {
        assertPauseDoubleFaultDisposition("write");
    }

    @Test
    void remediationCPauseFailureSuccessfulRestoreAllowsExplicitDelete() throws Exception {
        String key = "remediation-c-pause-explicit-control";
        String primaryId = "remediation-c-P";
        RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
        fixture.primaryProvider().failStopOnce.add(primaryId);

        GatewayResponse paused = fixture.gateway().releaseSandbox(key, "pause").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), paused.code());
        assertEquals(primaryId, fixture.store().rawSandboxId(key));
        assertSame(fixture.primaryProvider(), installedProvider(fixture.gateway(), key, "shell"));
        assertTrue(fixture.primaryProvider().deletedIds.isEmpty());
        assertEquals(primaryId, fixture.gateway().getEndpoint(fixture.config(), key)
                .get(5, TimeUnit.SECONDS).sandboxId());
        assertTrue(fixture.primaryProvider().deletedIds.isEmpty());

        assertReleaseOk(fixture.gateway(), key, "delete");
        assertEquals(List.of(primaryId), fixture.primaryProvider().deletedIds);
        assertEquals(List.of(primaryId), fixture.primaryProvider().successfulDeletes);
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    @Test
    void remediationDPublicFailedDeleteKeepsPinForSameProviderRetry() throws Exception {
        String key = "remediation-d-public-pin-retry";
        String primaryId = "remediation-d-P";
        RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.primaryProvider(), primaryId, BASE_URL, false, false);
        IllegalStateException cause = new IllegalStateException("public primary failure");
        fixture.primaryProvider().setNextDeleteFuture(CompletableFuture.failedFuture(cause));

        CompletableFuture<Void> failed = fixture.gateway().deleteSandbox(runningRecord(primaryId, C2_PROVIDER_TYPE));
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> failed.get(5, TimeUnit.SECONDS));
        assertSame(cause, rootCause(failure));
        assertEquals(List.of(primaryId), retainedSandboxIds(fixture.gateway(), key),
                "The no-cleanup primary pin must remain visible after public DELETE failure");
        assertSame(fixture.primaryProvider(),
                fixture.gateway().getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS));

        fixture.gateway().deleteSandbox(runningRecord(primaryId, C2_PROVIDER_TYPE)).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(primaryId, primaryId), fixture.primaryProvider().deletedIds);
        assertEquals(List.of(primaryId), fixture.primaryProvider().failedDeletes);
        assertEquals(List.of(primaryId), fixture.primaryProvider().successfulDeletes);
        assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key));
    }

    @Test
    void remediationDReleaseRestoreReadDoubleFaultAddsRetryDespitePin() throws Exception {
        assertReleaseDoubleFaultRetryDespitePin("read");
    }

    @Test
    void remediationDReleaseRestoreWriteDoubleFaultAddsRetryDespitePin() throws Exception {
        assertReleaseDoubleFaultRetryDespitePin("write");
    }

    @Test
    void remediationDActualPrimarySuccessSettlesPinWithoutCreatingRetry() throws Exception {
        for (String operation : List.of("public", "release")) {
            String key = "remediation-d-primary-success-" + operation;
            String primaryId = key + "-P";
            RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
            addRetainedClaimForFixture(
                    fixture.gateway(), key, fixture.primaryProvider(), primaryId, BASE_URL, false, false);
            CompletableFuture<Void> physical = new CompletableFuture<>();
            fixture.primaryProvider().setNextDeleteFuture(physical);
            CompletableFuture<?> outcome = "public".equals(operation)
                    ? fixture.gateway().deleteSandbox(runningRecord(primaryId, C2_PROVIDER_TYPE))
                    : fixture.gateway().releaseSandbox(key, "delete");
            assertEquals(List.of(primaryId), retainedSandboxIds(fixture.gateway(), key),
                    "The actual primary pin must remain visible while its flight is pending");
            physical.complete(null);
            outcome.get(5, TimeUnit.SECONDS);
            assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key));
            assertEquals(List.of(primaryId), fixture.primaryProvider().successfulDeletes);
            assertTrue(retainedCleanupFlagsForId(fixture.gateway(), key, primaryId).isEmpty());
        }
    }

    @Test
    void remediationEKeepAdoptsCurrentHeldFlightWithoutGhostRestore() throws Exception {
        assertCurrentFlightAdoption("keep", false);
    }

    @Test
    void remediationEPauseAdoptsCurrentHeldFlightWithoutGhostRestore() throws Exception {
        assertCurrentFlightAdoption("pause", false);
    }

    @Test
    void remediationEKeepSuccessfulFlightPreservesOnlyNonCurrentOrphan() throws Exception {
        assertCurrentFlightAdoption("keep", true);
    }

    @Test
    void remediationEPauseSuccessfulFlightPreservesOnlyNonCurrentOrphan() throws Exception {
        assertCurrentFlightAdoption("pause", true);
    }

    private record RemediationFixture(
            FaultStore store,
            SandboxGateway gateway,
            SandboxGatewayConfig config,
            C2ManagedProvider primaryProvider) {
    }

    private static RemediationFixture prepareRemediationPrimary(String key, String primaryId) throws Exception {
        C2ManagedProvider.reset();
        SandboxGateway.registerBuiltinLaunchers();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        return new RemediationFixture(store, gateway, cfg, provider);
    }

    private static void assertJoinedReleaseOrphanOutcome(boolean orphanSucceeds) throws Exception {
        String key = "remediation-b-joined-" + orphanSucceeds;
        String primaryId = key + "-B";
        String orphanId = key + "-O";
        String suffixId = key + "-X";
        RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        C2ManagedProvider orphanProvider = (C2ManagedProvider) fixture.gateway()
                .getOrCreateProvider(fixture.config(), key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(fixture.gateway(), key, orphanProvider, orphanId, BASE_URL, true, true);
        addRetainedClaimForFixture(fixture.gateway(), key, orphanProvider, suffixId, BASE_URL, true, true);
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        fixture.primaryProvider().setNextDeleteFuture(primaryDelete);
        CompletableFuture<GatewayResponse> release = fixture.gateway().releaseSandbox(key, "delete");
        CompletableFuture<Void> orphanDelete = new CompletableFuture<>();
        orphanProvider.setNextDeleteFuture(orphanDelete);
        CompletableFuture<Void> publicOrphan = fixture.gateway().deleteSandbox(
                runningRecord(orphanId, C2_PROVIDER_TYPE));
        assertEquals(List.of(orphanId), orphanProvider.deletedIds);

        primaryDelete.complete(null);
        assertFalse(release.isDone(), "A real release must wait for the joined orphan outcome");
        assertEquals(List.of(), orphanProvider.successfulDeletes);
        assertFalse(orphanProvider.deletedIds.contains(suffixId),
                "Suffix X must remain unattempted while joined O is held");
        if (orphanSucceeds) {
            orphanDelete.complete(null);
        } else {
            orphanDelete.completeExceptionally(new IllegalStateException("joined orphan failure"));
        }
        publicOrphan.handle((unused, error) -> null).get(5, TimeUnit.SECONDS);
        GatewayResponse response = release.get(5, TimeUnit.SECONDS);
        if (orphanSucceeds) {
            assertEquals(StatusCode.SUCCESS.getCode(), response.code());
            assertEquals(List.of(primaryId, orphanId, suffixId), C2ManagedProvider.DELETE_EVENTS);
            assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key));
            assertEquals(0, fixture.gateway().trackedGenerationCount());
            return;
        }
        assertNotEquals(StatusCode.SUCCESS.getCode(), response.code());
        assertEquals(List.of(primaryId), fixture.primaryProvider().successfulDeletes);
        assertTrue(fixture.store().rawGet(key).isEmpty(),
                "The already-successful primary B must remain settled after joined O failure");
        assertEquals(List.of(orphanId), orphanProvider.failedDeletes);
        assertEquals(List.of(orphanId, suffixId), sortedRetainedIds(fixture.gateway(), key),
                "Flight O and chain-owned suffix X must both be restored");
        GatewayResponse retry = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retry.code());
        assertEquals("Sandbox record not found", retry.message());
        assertEquals(List.of(orphanId, suffixId), orphanProvider.successfulDeletes);
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    private static void assertPauseDoubleFaultDisposition(String restoreFailure) throws Exception {
        String key = "remediation-c-pause-restore-" + restoreFailure;
        String primaryId = key + "-P";
        String orphanId = key + "-O";
        RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        C2ManagedProvider orphanProvider = (C2ManagedProvider) fixture.gateway()
                .getOrCreateProvider(fixture.config(), key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(fixture.gateway(), key, orphanProvider, orphanId, BASE_URL, true, true);
        fixture.primaryProvider().failStopOnce.add(primaryId);
        if ("read".equals(restoreFailure)) {
            fixture.store().failNextGet.set(true);
        } else {
            fixture.store().failNextBeforeWriteSet.set(true);
        }

        GatewayResponse paused = fixture.gateway().releaseSandbox(key, "pause").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), paused.code());
        assertTrue(fixture.store().rawGet(key).isEmpty());
        assertEquals(List.of(false), retainedCleanupFlagsForId(fixture.gateway(), key, primaryId),
                "Pause recovery ownership must never acquire failedPrimary delete provenance");
        assertEquals(List.of(true), retainedCleanupFlagsForId(fixture.gateway(), key, orphanId));
        assertTrue(fixture.primaryProvider().deletedIds.isEmpty());

        fixture.gateway().getEndpoint(fixture.config(), key).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(orphanId), orphanProvider.deletedIds,
                "Independent dynamic O must still be compensated during Store-absent recovery");
        assertTrue(fixture.primaryProvider().deletedIds.isEmpty(),
                "Endpoint recovery must never auto-DELETE pause primary P");
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        fixture.gateway().evictIdle(System.currentTimeMillis() / 1000.0d, ttlCfg).get(5, TimeUnit.SECONDS);
        assertTrue(fixture.primaryProvider().deletedIds.isEmpty(),
                "TTL reconciliation must never auto-DELETE pause primary P");
        assertEquals(List.of(orphanId), orphanProvider.deletedIds);
        assertReleaseOk(fixture.gateway(), key, "delete");
        assertTrue(fixture.primaryProvider().deletedIds.isEmpty());
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    private static void assertReleaseDoubleFaultRetryDespitePin(String restoreFailure) throws Exception {
        String key = "remediation-d-release-restore-" + restoreFailure;
        String primaryId = key + "-P";
        RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.primaryProvider(), primaryId, BASE_URL, false, false);
        IllegalStateException cause = new IllegalStateException("release primary failure");
        fixture.primaryProvider().setNextDeleteFuture(CompletableFuture.failedFuture(cause));
        if ("read".equals(restoreFailure)) {
            fixture.store().failNextGet.set(true);
        } else {
            fixture.store().failNextBeforeWriteSet.set(true);
        }

        GatewayResponse failed = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), failed.code());
        List<Boolean> cleanupFlags = retainedCleanupFlagsForId(fixture.gateway(), key, primaryId);
        assertEquals(2, cleanupFlags.size(), "The pin and one explicit retry must be independently retained");
        assertEquals(1L, cleanupFlags.stream().filter(flag -> !flag).count());
        assertEquals(1L, cleanupFlags.stream().filter(flag -> flag).count(),
                "A matching no-cleanup pin must not suppress the new failedPrimary claim");

        GatewayResponse retry = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertNotEquals(StatusCode.SUCCESS.getCode(), retry.code());
        assertEquals("Sandbox record not found", retry.message());
        assertEquals(List.of(primaryId, primaryId), fixture.primaryProvider().deletedIds);
        assertEquals(List.of(primaryId), fixture.primaryProvider().failedDeletes);
        assertEquals(List.of(primaryId), fixture.primaryProvider().successfulDeletes);
        assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key));
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    private static void assertCurrentFlightAdoption(String onStop, boolean flightSucceeds) throws Exception {
        String key = "remediation-e-" + onStop + "-" + flightSucceeds;
        String primaryId = key + "-P";
        String orphanId = key + "-O";
        RemediationFixture fixture = prepareRemediationPrimary(key, primaryId);
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.primaryProvider(), primaryId, BASE_URL, true, true);
        addRetainedClaimForFixture(
                fixture.gateway(), key, fixture.primaryProvider(), orphanId, BASE_URL, true, true);
        CompletableFuture<Void> currentDelete = new CompletableFuture<>();
        fixture.primaryProvider().setNextDeleteFuture(currentDelete);
        CompletableFuture<Void> publicDelete = fixture.gateway().deleteSandbox(
                runningRecord(primaryId, C2_PROVIDER_TYPE));
        assertEquals(List.of(primaryId), fixture.primaryProvider().deletedIds);

        GatewayResponse keepOrPause = fixture.gateway().releaseSandbox(key, onStop).get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), keepOrPause.code());
        assertEquals(List.of(orphanId), retainedSandboxIds(fixture.gateway(), key));
        if (flightSucceeds) {
            currentDelete.complete(null);
        } else {
            currentDelete.completeExceptionally(new IllegalStateException("adopted current flight failure"));
        }
        publicDelete.handle((unused, error) -> null).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(orphanId), retainedSandboxIds(fixture.gateway(), key),
                "Current P was adopted by keep/pause and must not be restored after flight completion");
        assertEquals(List.of(primaryId), fixture.primaryProvider().deletedIds,
                "No ghost P retry may occur before an explicit lifecycle operation");

        fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        assertEquals(List.of(orphanId), fixture.primaryProvider().successfulDeletes.stream()
                .filter(orphanId::equals).toList());
        assertEquals(0, fixture.gateway().trackedGenerationCount());
    }

    private static List<Boolean> retainedCleanupFlagsForId(
            SandboxGateway gateway, String key, String sandboxId) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                return List.of();
            }
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            List<Boolean> flags = new ArrayList<>();
            for (Object claim : (List<?>) retainedField.get(generation)) {
                Field idField = claim.getClass().getDeclaredField("sandboxId");
                Field cleanupField = claim.getClass().getDeclaredField("isOrphanCleanupRequired");
                idField.setAccessible(true);
                cleanupField.setAccessible(true);
                if (java.util.Objects.equals(sandboxId, idField.get(claim))) {
                    flags.add(cleanupField.getBoolean(claim));
                }
            }
            return List.copyOf(flags);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect cleanup provenance for " + sandboxId, failure);
        }
    }

    private static List<String> sortedRetainedIds(SandboxGateway gateway, String key) {
        List<String> sorted = new ArrayList<>(retainedSandboxIds(gateway, key));
        Collections.sort(sorted);
        return sorted;
    }

    private static void assertGroupedSuffixOwnership(String failureGroup, String failureMode) throws Exception {
        String key = "design-grouped-" + failureGroup + "-" + failureMode;
        String groupA = key + "-A";
        String groupB = key + "-B";
        String groupC = key + "-C";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2o", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(key + "-P", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider providerA = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider providerB = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        C2ManagedProvider providerC = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2o").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, providerA, groupA, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, providerA, groupA, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, providerB, groupB, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, providerB, groupB, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, providerC, groupC, BASE_URL, true, true);
        store.rawHdel(key);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        IllegalStateException cause = new IllegalStateException("grouped " + failureMode);
        C2ManagedProvider failedProvider = "first".equals(failureGroup) ? providerA : providerB;
        String failedId = "first".equals(failureGroup) ? groupA : groupB;
        switch (failureMode) {
            case "failedFuture" -> failedProvider.setNextDeleteFuture(CompletableFuture.failedFuture(cause));
            case "synchronousThrow" -> failedProvider.throwOnNextDelete(cause);
            case "nullFuture" -> failedProvider.returnNullOnNextDelete();
            default -> throw new IllegalArgumentException("Unknown failure " + failureMode);
        }

        CompletableFuture<Void> eviction = gateway.evictIdle(
                System.currentTimeMillis() / 1000.0d, ttlCfg);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> eviction.get(5, TimeUnit.SECONDS));
        if ("nullFuture".equals(failureMode)) {
            assertTrue(rootCause(failure) instanceof NullPointerException);
        } else {
            assertSame(cause, rootCause(failure));
        }
        List<String> expectedAttempts = "first".equals(failureGroup)
                ? List.of(groupA) : List.of(groupA, groupB);
        List<String> expectedRetained = "first".equals(failureGroup)
                ? List.of(groupA, groupA, groupB, groupB, groupC) : List.of(groupB, groupB, groupC);
        assertEquals(expectedAttempts, C2ManagedProvider.DELETE_EVENTS);
        assertEquals(expectedRetained, sortedRetainedIds(gateway, key));
        assertEquals(failedId, failedProvider.deletedIds.get(0));

        gateway.evictIdle(System.currentTimeMillis() / 1000.0d, ttlCfg).get(5, TimeUnit.SECONDS);
        List<String> expectedFinalAttempts = "first".equals(failureGroup)
                ? List.of(groupA, groupA, groupB, groupC) : List.of(groupA, groupB, groupB, groupC);
        assertEquals(expectedFinalAttempts, C2ManagedProvider.DELETE_EVENTS);
        assertEquals(List.of(), retainedSandboxIds(gateway, key));
        assertEquals(0, gateway.trackedGenerationCount());
        assertEquals(List.of(groupA), providerA.successfulDeletes);
        assertEquals(List.of(groupB), providerB.successfulDeletes);
        assertEquals(List.of(groupC), providerC.successfulDeletes);
    }

    private static void assertStorePresentCleanupRoute(String route) throws Exception {
        String key = "design-store-present-" + route;
        String primaryId = key + "-P";
        String orphanId = key + "-O";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, true, true);

        switch (route) {
            case "endpoint" -> assertEquals(primaryId, gateway.getEndpoint(cfg, key)
                    .get(5, TimeUnit.SECONDS).sandboxId());
            case "provider" -> assertSame(provider,
                    gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS));
            case "ttl" -> {
                SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
                ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
                gateway.evictIdle(System.currentTimeMillis() / 1000.0d, ttlCfg).get(5, TimeUnit.SECONDS);
            }
            default -> throw new IllegalArgumentException("Unknown route " + route);
        }
        assertAll(
                () -> assertSame(provider, installedProvider(gateway, key, "shell")),
                () -> assertEquals(primaryId, store.rawSandboxId(key)),
                () -> assertEquals(List.of(orphanId), provider.deletedIds),
                () -> assertEquals(List.of(orphanId), provider.successfulDeletes),
                () -> assertEquals(List.of(), retainedSandboxIds(gateway, key)));
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of(orphanId, primaryId), provider.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    private static void assertBlankPrimaryOutcomes(boolean failFirstOrphan) throws Exception {
        String key = "design-blank-primary-" + failFirstOrphan;
        String orphanId = key + "-O";
        String explicitId = key + "-X";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SlowPreDeployLauncher.reset();
        SandboxRegistry.registerLauncher("pre_deploy", SlowPreDeployLauncher.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(null, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, provider, orphanId, BASE_URL, true, true);
        addRetainedClaimForFixture(gateway, key, provider, explicitId, BASE_URL, false, true);
        if (failFirstOrphan) {
            provider.failDeleteOnce.add(orphanId);
        }

        GatewayResponse first = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        if (failFirstOrphan) {
            assertNotEquals(StatusCode.SUCCESS.getCode(), first.code());
            assertEquals("present:null", store.rawGet(key)
                    .map(record -> "present:" + record.getSandboxId()).orElse("missing"));
            assertSame(provider, installedProvider(gateway, key, "shell"));
            assertEquals(List.of(orphanId, explicitId), sortedRetainedIds(gateway, key));
            assertReleaseOk(gateway, key, "delete");
            assertEquals(List.of(orphanId, orphanId, explicitId), provider.deletedIds);
        } else {
            assertEquals(StatusCode.SUCCESS.getCode(), first.code());
            assertEquals(List.of(orphanId, explicitId), provider.deletedIds);
        }
        assertEquals(0, SlowPreDeployLauncher.DELETE_CALLS.get());
        assertTrue(store.rawGet(key).isEmpty());
        assertEquals(List.of(), retainedSandboxIds(gateway, key));
        assertEquals(0, gateway.trackedGenerationCount());
    }

    private static void assertPrimaryDeleteRestoreFailureWaiterAndOwnership(String restoreFailure) throws Exception {
        String key = "verify-p4-restore-" + restoreFailure;
        String primaryId = "verify-p4-" + restoreFailure + "-A";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        primaryProvider.setNextDeleteFuture(primaryDelete);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertEquals(List.of(primaryId), primaryProvider.deletedIds);
        CompletableFuture<Object> waiter = gateway.getOrCreateProvider(cfg, key, "shell");
        assertFalse(waiter.isDone(), "The acquisition must queue behind pendingReleases");
        if ("get".equals(restoreFailure)) {
            store.failNextGet.set(true);
        } else {
            store.failNextBeforeWriteSet.set(true);
        }
        primaryDelete.completeExceptionally(new IllegalStateException("simulated primary delete failure"));
        GatewayResponse failedRelease = release.get(5, TimeUnit.SECONDS);
        store.clearFaults();
        C2ManagedProvider waiterProvider = (C2ManagedProvider) waiter.get(5, TimeUnit.SECONDS);
        String recordAfterFailure = store.rawGet(key)
                .map(record -> "present:" + record.getSandboxId()).orElse("missing");
        Object installedAfterFailure = installedProvider(gateway, key, "shell");
        List<String> retainedAfterFailure = retainedSandboxIds(gateway, key);
        List<Boolean> retainedFlagsAfterFailure = retainedDynamicFlags(gateway, key);
        List<String> successfulAfterFailure = List.copyOf(primaryProvider.successfulDeletes);
        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("P4_RESTORE_" + restoreFailure.toUpperCase()
                + " failedRelease=" + failedRelease.code()
                + " waiterCompleted=" + waiter.isDone()
                + " recordAfterFailure=" + recordAfterFailure
                + " waiterProviderInstalled=" + (installedAfterFailure == waiterProvider)
                + " retainedAfterFailure=" + retainedAfterFailure
                + " retainedFlagsAfterFailure=" + retainedFlagsAfterFailure
                + " successfulAfterFailure=" + successfulAfterFailure
                + " primaryDeletes=" + primaryProvider.deletedIds
                + " primarySuccessfulDeletes=" + primaryProvider.successfulDeletes
                + " waiterProviderDeletes=" + waiterProvider.deletedIds
                + " retry=" + retry.code());

        assertAll(
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code()),
                () -> assertTrue(waiter.isDone(), "Restore failure must not strand the queued waiter"),
                () -> assertEquals("present:" + key, recordAfterFailure,
                        "The pre-deploy waiter must establish its launched-ID replacement record"),
                () -> assertSame(waiterProvider, installedAfterFailure),
                () -> assertTrue(retainedAfterFailure.contains(primaryId)
                                || successfulAfterFailure.contains(primaryId),
                        "The failed non-dynamic primary must remain retry-owned after the waiter completes"),
                () -> assertEquals(List.of(primaryId, primaryId), primaryProvider.deletedIds,
                        "The retained non-dynamic primary must receive exactly one compensation retry"),
                () -> assertEquals(List.of(primaryId), primaryProvider.failedDeletes),
                () -> assertEquals(List.of(primaryId), primaryProvider.successfulDeletes),
                () -> assertEquals(List.of(key), waiterProvider.deletedIds,
                        "The retry must delete the waiter's launched-ID primary exactly once"),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), retry.code()),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    private static FailedPrimaryRetentionFixture prepareFailedPrimaryRetention(
            String key, String primaryId) throws Exception {
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        primaryProvider.setNextDeleteFuture(primaryDelete);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertEquals(List.of(primaryId), primaryProvider.deletedIds);
        store.failNextGet.set(true);
        primaryDelete.completeExceptionally(new IllegalStateException("simulated primary delete failure"));
        GatewayResponse failedRelease = release.get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertNotEquals(StatusCode.SUCCESS.getCode(), failedRelease.code());
        assertEquals(List.of(primaryId), retainedSandboxIds(gateway, key));
        assertEquals(List.of(false), retainedDynamicFlags(gateway, key),
                "Failed primary release ownership is non-dynamic but still requires compensation");
        assertTrue(store.rawGet(key).isEmpty());
        return new FailedPrimaryRetentionFixture(store, gateway, cfg, primaryProvider, primaryId);
    }

    private record FailedPrimaryRetentionFixture(
            FaultStore store,
            SandboxGateway gateway,
            SandboxGatewayConfig config,
            C2ManagedProvider retainedProvider,
            String primaryId) {
    }

    private static Boolean storeVerificationRequired(SandboxGateway gateway, String key) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                return null;
            }
            Field verificationField = generation.getClass().getDeclaredField("isStoreVerificationRequired");
            verificationField.setAccessible(true);
            return (Boolean) verificationField.get(generation);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect Store verification state", failure);
        }
    }

    private static List<Boolean> retainedDynamicFlags(SandboxGateway gateway, String key) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                return List.of();
            }
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            List<?> retained = (List<?>) retainedField.get(generation);
            List<Boolean> dynamicFlags = new ArrayList<>(retained.size());
            for (Object entry : retained) {
                Field dynamicField = entry.getClass().getDeclaredField("isNewlyCreatedDynamic");
                dynamicField.setAccessible(true);
                dynamicFlags.add((Boolean) dynamicField.get(entry));
            }
            return List.copyOf(dynamicFlags);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect retained cleanup disposition", failure);
        }
    }

    private static Object installedProvider(SandboxGateway gateway, String key, String opType) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                return null;
            }
            Field providersField = generation.getClass().getDeclaredField("providers");
            providersField.setAccessible(true);
            Object entry = ((Map<?, ?>) providersField.get(generation)).get(opType);
            if (entry == null) {
                return null;
            }
            Field providerField = entry.getClass().getDeclaredField("provider");
            providerField.setAccessible(true);
            return providerField.get(entry);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect installed provider restoration", failure);
        }
    }

    @Test
    void b1ManagedFourArgDynamicTrueFailedUnknownRequiresOrphanCleanup() throws Exception {
        String key = "b1-dynamic-provenance";
        String candidateId = "b1-dynamic-candidate";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord("b1-current", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();

        SandboxLifecycleProvider.PublishOutcome outcome = provider.publishDynamicReplacement(candidateId);
        store.clearFaults();

        Object retained = soleRetainedDelete(gateway, key);
        assertAll(
                () -> assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN, outcome),
                () -> assertTrue(retainedDeleteBoolean(retained, "isNewlyCreatedDynamic")),
                () -> assertTrue(retainedDeleteBoolean(retained, "isOrphanCleanupRequired")));
    }

    @Test
    void b1CallbackGateActivityRejectsMismatchPendingReleaseAndInvalidation() throws Exception {
        String key = "b1-callback-activity";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord("b1-activity-id", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.ProviderGenerationContext ctx = provider.context;
        assertTrue(ctx.coordinator().isGenerationActive(ctx));
        assertFalse(ctx.coordinator().isGenerationActive(
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        "wrong-key", ctx.generationScope(), ctx.coordinator())));
        assertFalse(ctx.coordinator().isGenerationActive(
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        key, new SandboxLifecycleProvider.GenerationScope(), ctx.coordinator())));

        CompletableFuture<Void> deletion = new CompletableFuture<>();
        provider.setNextDeleteFuture(deletion);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone());
        assertFalse(ctx.coordinator().isGenerationActive(ctx),
                "Pending release must make the installed generation inactive");

        deletion.complete(null);
        assertEquals(StatusCode.SUCCESS.getCode(), release.get(5, TimeUnit.SECONDS).code());
        assertTrue(ctx.generationScope().isInvalidated());
        assertFalse(ctx.coordinator().isGenerationActive(ctx),
                "An invalidated advanced generation must remain inactive");
    }

    @Test
    void b1CallbackGateRegistrationIsAtomicWithReleaseAndAdvance() throws Exception {
        String key = "b1-registration-advance";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord("b1-registration-id", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.ProviderGenerationContext ctx = provider.context;
        SandboxLifecycleProvider.GenerationScope oldScope = ctx.generationScope();
        Runnable cleanup = () -> { };
        Runnable rejectedCleanup = () -> { };
        addRetainedClaimForFixture(gateway, key, provider, "b1-unrelated-retained", BASE_URL, true, true);

        ctx.coordinator().registerEvictionCleanup(ctx, cleanup);
        assertSame(cleanup, evictionCleanup(oldScope),
                "A valid installed generation supports registration before any provider publish");
        ctx.coordinator().registerEvictionCleanup(ctx, null);
        assertEquals(null, evictionCleanup(oldScope), "Active null must clear through CallbackGate");

        CountDownLatch registrationInstalled = new CountDownLatch(1);
        CountDownLatch allowMonitorExit = new CountDownLatch(1);
        CountDownLatch releaseStarted = new CountDownLatch(1);
        Future<?> registration = executor.submit(() -> {
            synchronized (oldScope) {
                ctx.coordinator().registerEvictionCleanup(ctx, cleanup);
                registrationInstalled.countDown();
                awaitLatch(allowMonitorExit);
            }
        });
        assertTrue(registrationInstalled.await(5, TimeUnit.SECONDS));
        Future<GatewayResponse> release = executor.submit(() -> {
            releaseStarted.countDown();
            return gateway.releaseSandbox(key, "keep").get(5, TimeUnit.SECONDS);
        });
        assertTrue(releaseStarted.await(5, TimeUnit.SECONDS));
        assertFalse(release.isDone());
        assertFalse(registration.isDone());

        allowMonitorExit.countDown();
        registration.get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), release.get(5, TimeUnit.SECONDS).code());
        SandboxLifecycleProvider.GenerationScope nextScope = currentGenerationScope(gateway, key);
        assertNotSame(oldScope, nextScope);
        assertSame(cleanup, evictionCleanup(nextScope),
                "The registered hook must transfer atomically to the preserved next generation");

        ctx.coordinator().registerEvictionCleanup(ctx, rejectedCleanup);
        assertSame(cleanup, evictionCleanup(nextScope),
                "Registration through the invalidated old context must be a no-op");
    }

    @Test
    void b1DefaultRegistrationLosesHookWhenCheckAndSetRacesAdvance() throws Exception {
        String key = "b1-default-check-set-counterexample";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord("b1-default-registration-id", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.ProviderGenerationContext realContext = provider.context;
        SandboxLifecycleProvider.GenerationScope oldScope = realContext.generationScope();
        Runnable cleanup = () -> { };
        addRetainedClaimForFixture(gateway, key, provider, "b1-default-retained", BASE_URL, true, true);
        CountDownLatch activityChecked = new CountDownLatch(1);
        CountDownLatch allowDefaultWrite = new CountDownLatch(1);
        AtomicReference<Thread> registrationThread = new AtomicReference<>();
        SandboxLifecycleProvider.ManagedSandboxCoordinator decorator =
                new SandboxLifecycleProvider.ManagedSandboxCoordinator() {
                    @Override
                    public SandboxLifecycleProvider.PublishOutcome publish(
                            SandboxLifecycleProvider.ProviderGenerationContext ctx,
                            String newSandboxId,
                            boolean isNewlyCreatedDynamic,
                            Runnable localMemoryCommit) {
                        return realContext.coordinator().publish(
                                ctx, newSandboxId, isNewlyCreatedDynamic, localMemoryCommit);
                    }

                    @Override
                    public boolean isGenerationActive(SandboxLifecycleProvider.ProviderGenerationContext ctx) {
                        boolean active = realContext.coordinator().isGenerationActive(realContext);
                        if (active && Thread.currentThread() == registrationThread.get()) {
                            activityChecked.countDown();
                            try {
                                assertTrue(allowDefaultWrite.await(5, TimeUnit.SECONDS),
                                        "Test must release the default check/set write");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                        return active;
                    }
                };

        // This deliberately invokes the interface DEFAULT on the decorator, not CallbackGate's
        // atomic override. It is a deterministic counterexample for the default check/set bridge.
        Future<?> registration = executor.submit(() -> {
            registrationThread.set(Thread.currentThread());
            decorator.registerEvictionCleanup(realContext, cleanup);
        });
        assertTrue(activityChecked.await(5, TimeUnit.SECONDS));
        GatewayResponse release = gateway.releaseSandbox(key, "keep").get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), release.code());
        assertFalse(registration.isDone(), "The decorator must still be latched after the activity check");
        SandboxLifecycleProvider.GenerationScope nextScope = currentGenerationScope(gateway, key);
        assertNotSame(oldScope, nextScope);

        allowDefaultWrite.countDown();
        registration.get(5, TimeUnit.SECONDS);

        assertAll(
                () -> assertTrue(oldScope.isInvalidated()),
                () -> assertSame(cleanup, evictionCleanup(oldScope),
                        "The default setter writes stale cleanup onto the invalidated old scope"),
                () -> assertEquals(null, evictionCleanup(nextScope),
                        "Advance already ran without a hook, so the next scope loses that cleanup"));
    }

    @Test
    void b1CallbackGateDeclaresAtomicRegistrationOverride() throws Exception {
        String key = "b1-callback-override-declaration";
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        store.set(key, runningRecord("b1-override-id", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider provider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        SandboxLifecycleProvider.ManagedSandboxCoordinator callbackGate = provider.context.coordinator();

        Method declared = callbackGate.getClass().getDeclaredMethod(
                "registerEvictionCleanup",
                SandboxLifecycleProvider.ProviderGenerationContext.class,
                Runnable.class);

        assertSame(callbackGate.getClass(), declared.getDeclaringClass(),
                "CallbackGate itself must declare the atomic registration override");
    }

    @Test
    void r1ConfirmedReadBackCacheHookIsNotLostBeforeDyingIdReuse() throws Exception {
        String key = "r1-confirmed-read-back-cache";
        String dyingId = "r1-B1";
        String freshId = "r1-B2";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r1-B")
                .gateDelete(dyingId, deleteEntered, releaseDelete);
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));

        // Post-write failure with a matching read-back runs localMemoryCommit, which seeds the
        // direct cache and registers its eviction cleanup before FAILED_UNKNOWN advances scope.
        store.failPostWriteSet.set(true);
        GatewayResponse failedCreate = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(failedCreate);
        assertEquals(dyingId, store.rawSandboxId(key));
        assertEquals(1, box.postSeq.get());
        assertTrue(box.deletedIds.isEmpty());

        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of("policy_mode", "strict"), 60);
        CompletableFuture<Void> eviction = gateway.evictIdle(nowSec, ttlCfg);
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS));

        box.executedIds.clear();
        String coldId;
        int postsDuringDelete;
        List<String> eventsDuringDelete;
        List<String> deletesDuringDelete;
        try {
            execShellOk(gateway, cfg, key);
            coldId = store.rawSandboxId(key);
            postsDuringDelete = box.postSeq.get();
            eventsDuringDelete = List.copyOf(box.events);
            deletesDuringDelete = List.copyOf(box.deletedIds);
        } finally {
            releaseDelete.countDown();
        }
        eviction.get(5, TimeUnit.SECONDS);
        List<String> executedDuringDelete = List.copyOf(box.executedIds);
        System.out.println("R1_CACHE confirmedReadBack=" + dyingId
                + " duringDelete={storeId:" + coldId + ",postCount:" + postsDuringDelete
                + ",executedIds:" + executedDuringDelete + ",deleteAttempts:" + deletesDuringDelete + "}"
                + " eventsDuringDelete=" + eventsDuringDelete
                + " eventsAfterDelete=" + List.copyOf(box.events)
                + " deletesAfterDelete=" + List.copyOf(box.deletedIds));

        assertAll(
                () -> assertEquals(freshId, coldId,
                        "Confirmed read-back cache cleanup must survive until TTL eviction, not be discarded"),
                () -> assertEquals(2, postsDuringDelete,
                        "A cold request during the dying ID's DELETE must create a fresh sandbox"),
                () -> assertEquals(List.of(freshId), executedDuringDelete),
                () -> assertTrue(deletesDuringDelete.isEmpty(),
                        "The cold request must complete while the old HTTP DELETE is still gated"),
                () -> assertFalse(eventsDuringDelete.contains("delete-succeeded:" + dyingId)));
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of(dyingId, freshId), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void r2OrdinaryTtlDeleteDoesNotReuseDyingIdOnHead() throws Exception {
        String key = "r2-ordinary-ttl-cache-control";
        String dyingId = "r2-B1";
        String freshId = "r2-B2";
        CountDownLatch deleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        FaultStore store = new FaultStore();
        MockJiuwenBox box = new MockJiuwenBox("r2-B")
                .gateDelete(dyingId, deleteEntered, releaseDelete);
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = gatewayConfig(box.client(), Map.of("policy_mode", "strict"));

        execShellOk(gateway, cfg, key);
        assertEquals(dyingId, store.rawSandboxId(key));
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = ttlGatewayConfig(box.client(), Map.of("policy_mode", "strict"), 60);
        CompletableFuture<Void> eviction = gateway.evictIdle(nowSec, ttlCfg);
        assertTrue(deleteEntered.await(5, TimeUnit.SECONDS));

        box.executedIds.clear();
        String coldId;
        int postsDuringDelete;
        List<String> eventsDuringDelete;
        List<String> deletesDuringDelete;
        try {
            execShellOk(gateway, cfg, key);
            coldId = store.rawSandboxId(key);
            postsDuringDelete = box.postSeq.get();
            eventsDuringDelete = List.copyOf(box.events);
            deletesDuringDelete = List.copyOf(box.deletedIds);
        } finally {
            releaseDelete.countDown();
        }
        eviction.get(5, TimeUnit.SECONDS);
        List<String> executedDuringDelete = List.copyOf(box.executedIds);
        System.out.println("R2_CACHE ordinaryCommit=" + dyingId
                + " duringDelete={storeId:" + coldId + ",postCount:" + postsDuringDelete
                + ",executedIds:" + executedDuringDelete + ",deleteAttempts:" + deletesDuringDelete + "}"
                + " eventsDuringDelete=" + eventsDuringDelete
                + " eventsAfterDelete=" + List.copyOf(box.events)
                + " deletesAfterDelete=" + List.copyOf(box.deletedIds));

        assertAll(
                () -> assertEquals(freshId, coldId),
                () -> assertEquals(2, postsDuringDelete),
                () -> assertEquals(List.of(freshId), executedDuringDelete),
                () -> assertTrue(deletesDuringDelete.isEmpty()),
                () -> assertFalse(eventsDuringDelete.contains("delete-succeeded:" + dyingId)));
        assertReleaseOk(gateway, key, "delete");
        assertEquals(List.of(dyingId, freshId), box.deletedIds);
        assertEquals(0, gateway.trackedGenerationCount());
    }

    @Test
    void r3PublicDeleteReclaimReadFailureDoesNotFailSettledDelete() throws Exception {
        String key = "r3-final-reclaim-read-failure";
        String deletedId = "r3-P";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(key + "-seed", C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider captured = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                captured.publishReplacement(deletedId));
        store.clearFaults();
        assertEquals(key + "-seed", store.rawHdel(key).orElseThrow().getSandboxId(),
                "The final-only captured key must have no Store record or active provider");

        CompletableFuture<Void> physicalDelete = new CompletableFuture<>();
        captured.setNextDeleteFuture(physicalDelete);
        CompletableFuture<Void> publicDelete = gateway.deleteSandbox(runningRecord(deletedId, C2_PROVIDER_TYPE));
        assertEquals(List.of(deletedId), captured.deletedIds);
        assertFalse(publicDelete.isDone());
        int readsBeforeCompletion = store.getKeys.size();
        store.failNextGet.set(true);
        physicalDelete.complete(null);
        String publicOutcome = publicDelete.handle((unused, error) ->
                error == null ? "success" : "failed:" + rootCause(error)).get(5, TimeUnit.SECONDS);
        List<String> completionReads = List.copyOf(
                store.getKeys.subList(readsBeforeCompletion, store.getKeys.size()));
        List<String> retainedAfter = retainedSandboxIds(gateway, key);
        int generationsAfter = gateway.trackedGenerationCount();
        System.out.println("R3_EVENTS publicOutcome=" + publicOutcome
                + " completionStoreReads=" + completionReads
                + " deletedIds=" + List.copyOf(captured.deletedIds)
                + " successfulDeletes=" + List.copyOf(captured.successfulDeletes)
                + " retainedAfter=" + retainedAfter
                + " trackedGenerations=" + generationsAfter);

        assertAll(
                () -> assertEquals("success", publicOutcome,
                        "A successful physical DELETE must not be reported failed by its later reclaim read"),
                () -> assertEquals(List.of(key), completionReads,
                        "The one-shot fault must land exactly on final reclaimGenerationIfIdleLocked"),
                () -> assertEquals(List.of(deletedId), captured.successfulDeletes),
                () -> assertEquals(List.of(), retainedAfter,
                        "The physically settled retained identity must remain settled"),
                () -> assertEquals(1, generationsAfter,
                        "An indeterminate Store read must conservatively skip generation reclaim"),
                () -> assertTrue(captured.evictionCleanupIds.isEmpty(),
                        "No provider/scope cleanup may escape the indeterminate reclaim phase"));
    }

    @Test
    void r4PublicDeleteMatchedReadFailurePreservesProviderAndSettlesRetained() throws Exception {
        String key = "r4-matched-read-failure-with-retained";
        String deletedId = "r4-P";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders providers = preparePublicDeleteMatchedKey(gateway, cfg, store, key, deletedId);

        CompletableFuture<Void> physicalDelete = new CompletableFuture<>();
        providers.capturedProvider().setNextDeleteFuture(physicalDelete);
        CompletableFuture<Void> publicDelete = gateway.deleteSandbox(runningRecord(deletedId, C2_PROVIDER_TYPE));
        assertEquals(List.of(deletedId), providers.capturedProvider().deletedIds);
        assertFalse(publicDelete.isDone());
        int readsBeforeCompletion = store.getKeys.size();
        store.failNextGet.set(true);
        physicalDelete.complete(null);
        String publicOutcome = publicDelete.handle((unused, error) ->
                error == null ? "success" : "failed:" + rootCause(error)).get(5, TimeUnit.SECONDS);
        List<String> completionReads = List.copyOf(
                store.getKeys.subList(readsBeforeCompletion, store.getKeys.size()));
        Object cachedAfter = gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        List<String> retainedAfter = retainedSandboxIds(gateway, key);
        System.out.println("R4_EVENTS publicOutcome=" + publicOutcome
                + " completionStoreReads=" + completionReads
                + " capturedDeletedIds=" + List.copyOf(providers.capturedProvider().deletedIds)
                + " capturedSuccessfulDeletes=" + List.copyOf(providers.capturedProvider().successfulDeletes)
                + " activeDeletedIds=" + List.copyOf(providers.activeProvider().deletedIds)
                + " activeProviderPreserved=" + (cachedAfter == providers.activeProvider())
                + " activeScopeInvalidated=" + providers.activeProvider().context.generationScope().isInvalidated()
                + " retainedAfter=" + retainedAfter);

        assertAll(
                () -> assertEquals("success", publicOutcome),
                () -> assertEquals(List.of(key), completionReads,
                        "The sole read must fail in matched-phase; the retained active provider makes final reclaim "
                                + "return before any Store read"),
                () -> assertSame(providers.activeProvider(), cachedAfter,
                        "Matched-phase read failure must conservatively preserve the installed provider"),
                () -> assertFalse(providers.activeProvider().context.generationScope().isInvalidated()),
                () -> assertTrue(providers.activeProvider().evictionCleanupIds.isEmpty()),
                () -> assertEquals(List.of(), retainedAfter,
                        "Final settlement must remove only the physically deleted captured identity"),
                () -> assertEquals(List.of(deletedId), providers.capturedProvider().successfulDeletes),
                () -> assertTrue(providers.activeProvider().deletedIds.isEmpty()),
                () -> assertEquals(deletedId, store.rawSandboxId(key)));
        assertReleaseOk(gateway, key, "keep");
        assertEquals(0, gateway.trackedGenerationCount());
        assertEquals(List.of(deletedId), providers.capturedProvider().deletedIds,
                "Final cleanup must not duplicate the settled public DELETE");
    }

    @Test
    void r5OrphanRestoreDuringPendingReleaseKeepsRetryOwnershipWithoutZombie() throws Exception {
        String key = "r5-restore-during-pending-release";
        String seedId = "r5-seed-A";
        String orphanId = "r5-O";
        String primaryId = "r5-B";
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(seedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        store.armPreWriteDoubleFault();
        assertEquals(SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN,
                orphanProvider.publishDynamicReplacement(orphanId));
        store.clearFaults();

        CompletableFuture<Void> firstOrphanDelete = new CompletableFuture<>();
        orphanProvider.setNextDeleteFuture(firstOrphanDelete);
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        assertEquals(SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                primaryProvider.publishDynamicReplacement(primaryId));
        CompletableFuture<Void> primaryDelete = new CompletableFuture<>();
        primaryProvider.setNextDeleteFuture(primaryDelete);
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox(key, "delete");
        assertFalse(release.isDone());
        assertEquals(List.of(primaryId), primaryProvider.deletedIds);

        firstOrphanDelete.completeExceptionally(new IllegalStateException("simulated delete failure"));
        List<String> retainedDuringPending = retainedSandboxIds(gateway, key);
        assertFalse(release.isDone(), "restoreOrphansForRetry must land while pendingReleases contains the key");
        primaryDelete.complete(null);
        GatewayResponse releaseResponse = release.get(5, TimeUnit.SECONDS);
        List<String> retainedAfterRelease = retainedSandboxIds(gateway, key);
        int generationsAfterRelease = gateway.trackedGenerationCount();
        GatewayResponse retryResponse = gateway.releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
        System.out.println("R5_EVENTS sequence=[O.delete.start,B.primary-delete.start,"
                + "O.delete.failed->restore,B.primary-delete.succeeded->release-success,retry.O.delete.succeeded]"
                + " retainedDuringPending=" + retainedDuringPending
                + " retainedAfterRelease=" + retainedAfterRelease
                + " generationsAfterRelease=" + generationsAfterRelease
                + " orphanDeletedIds=" + List.copyOf(orphanProvider.deletedIds)
                + " orphanFailedDeletes=" + List.copyOf(orphanProvider.failedDeletes)
                + " orphanSuccessfulDeletes=" + List.copyOf(orphanProvider.successfulDeletes)
                + " primaryDeletedIds=" + List.copyOf(primaryProvider.deletedIds)
                + " generationsAfterRetry=" + gateway.trackedGenerationCount());

        assertAll(
                () -> assertEquals(List.of(orphanId), retainedDuringPending),
                () -> assertEquals(StatusCode.SUCCESS.getCode(), releaseResponse.code()),
                () -> assertEquals(List.of(orphanId), retainedAfterRelease,
                        "Release settlement must not discard later restored retry ownership"),
                () -> assertEquals(1, generationsAfterRelease,
                        "The remaining generation is live retry ownership, not a zombie"),
                () -> assertNotEquals(StatusCode.SUCCESS.getCode(), retryResponse.code()),
                () -> assertEquals("Sandbox record not found", retryResponse.message()),
                () -> assertEquals(List.of(orphanId, orphanId), orphanProvider.deletedIds),
                () -> assertEquals(List.of(orphanId), orphanProvider.failedDeletes),
                () -> assertEquals(List.of(orphanId), orphanProvider.successfulDeletes),
                () -> assertEquals(List.of(primaryId), primaryProvider.deletedIds),
                () -> assertEquals(0, gateway.trackedGenerationCount(),
                        "Successful retry must reclaim the generation without a zombie"));
    }

    private static void assertConfirmedOverlapDeleteFailureRestores(
            String key, String retainedId, String failureMode) throws Exception {
        UncertainRetainedPrimaryFixture fixture = prepareConfirmedRetainedPrimary(key, retainedId);
        IllegalStateException cause = new IllegalStateException("confirmed overlap " + failureMode);
        switch (failureMode) {
            case "failedFuture" -> fixture.retainedProvider()
                    .setNextDeleteFuture(CompletableFuture.failedFuture(cause));
            case "synchronousThrow" -> fixture.retainedProvider().throwOnNextDelete(cause);
            case "nullFuture" -> fixture.retainedProvider().returnNullOnNextDelete();
            default -> throw new IllegalArgumentException("Unknown failure mode " + failureMode);
        }

        CompletableFuture<Void> failedEviction = fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig());
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> failedEviction.get(5, TimeUnit.SECONDS));
        if ("nullFuture".equals(failureMode)) {
            assertTrue(rootCause(failure) instanceof NullPointerException);
        } else {
            assertSame(cause, rootCause(failure));
        }
        List<String> deletesAfterFailure = List.copyOf(fixture.retainedProvider().deletedIds);
        List<String> retainedAfterFailure = retainedSandboxIds(fixture.gateway(), key);
        int generationsAfterFailure = fixture.gateway().trackedGenerationCount();
        fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig()).get(5, TimeUnit.SECONDS);
        System.out.println("TTL-T1-" + failureMode + " deletesAfterFailure=" + deletesAfterFailure
                + ", retainedAfterFailure=" + retainedAfterFailure
                + ", deletesFinal=" + fixture.retainedProvider().deletedIds
                + ", successFinal=" + fixture.retainedProvider().successfulDeletes
                + ", failedFinal=" + fixture.retainedProvider().failedDeletes
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        assertAll(
                () -> assertEquals(List.of(retainedId), deletesAfterFailure),
                () -> assertEquals(List.of(retainedId), retainedAfterFailure,
                        "Confirmed overlap failure must restore the captured dynamic ownership"),
                () -> assertEquals(1, generationsAfterFailure),
                () -> assertEquals(List.of(retainedId, retainedId), fixture.retainedProvider().deletedIds,
                        "The restored confirmed overlap entry must be retried exactly once"),
                () -> assertEquals(List.of(retainedId), fixture.retainedProvider().successfulDeletes),
                () -> assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key)),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()));
    }

    private static UncertainRetainedPrimaryFixture prepareConfirmedRetainedPrimary(
            String key, String retainedId) throws Exception {
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders providers = prepareRetainedPrimaryOnGateway(
                gateway, cfg, store, key, retainedId, true);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        // Deliberately no armEvictGetFailure: the post-expiration Store read confirms absence.
        return new UncertainRetainedPrimaryFixture(store, gateway, cfg, ttlCfg,
                providers.capturedProvider(), providers.activeProvider(), nowSec);
    }

    private static RetainedActiveProviders prepareRetainedPrimaryOnGateway(
            SandboxGateway gateway, SandboxGatewayConfig cfg, FaultStore store,
            String key, String retainedId, boolean isDynamic) throws Exception {
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        store.rawSet(key, runningRecord(retainedId, C2_PROVIDER_TYPE));
        C2ManagedProvider activeProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider capturedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                gateway, key, capturedProvider, retainedId, BASE_URL, isDynamic, isDynamic);
        return new RetainedActiveProviders(capturedProvider, activeProvider);
    }

    private static RetainedActiveProviders prepareDynamicOrphanOnGateway(
            SandboxGateway gateway, SandboxGatewayConfig cfg, FaultStore store,
            String key, String primaryId, String orphanId) throws Exception {
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        store.rawSet(key, runningRecord(primaryId, C2_PROVIDER_TYPE));
        C2ManagedProvider primaryProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider orphanProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, orphanProvider, orphanId, BASE_URL, true, true);
        return new RetainedActiveProviders(orphanProvider, primaryProvider);
    }

    private static void assertUncertainPrimaryInFlightDoesNotDuplicate(String operation) throws Exception {
        String key = "ttl-t2-" + operation;
        String retainedId = "ttl-t2-shared-" + operation;
        UncertainRetainedPrimaryFixture fixture = prepareUncertainRetainedPrimary(key, retainedId, true);
        CompletableFuture<Void> physicalDelete = new CompletableFuture<>();
        fixture.retainedProvider().setNextDeleteFuture(physicalDelete);
        CompletableFuture<Void> eviction = fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig());
        assertEquals(List.of(retainedId), fixture.retainedProvider().deletedIds);
        assertFalse(eviction.isDone(), "The uncertain primary DELETE must remain in flight");
        assertEquals(List.of(retainedId), retainedSandboxIds(fixture.gateway(), key));

        C2ManagedProvider recreated = null;
        GatewayResponse release = null;
        GatewayResponse secondRelease = null;
        try {
            switch (operation) {
                case "secondEvict" -> fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig())
                        .get(5, TimeUnit.SECONDS);
                case "endpointReconcile" -> {
                    SandboxEndpoint endpoint = fixture.gateway().getEndpoint(fixture.config(), key)
                            .get(5, TimeUnit.SECONDS);
                    assertEquals(key, endpoint.sandboxId());
                    recreated = (C2ManagedProvider) fixture.gateway()
                            .getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);
                }
                case "getProvider" -> recreated = (C2ManagedProvider) fixture.gateway()
                        .getOrCreateProvider(fixture.config(), key, "shell").get(5, TimeUnit.SECONDS);
                case "release" -> release = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
                default -> throw new IllegalArgumentException("Unknown operation " + operation);
            }
        } finally {
            physicalDelete.complete(null);
        }
        eviction.get(5, TimeUnit.SECONDS);
        List<String> deletesAfterOperation = List.copyOf(fixture.retainedProvider().deletedIds);
        switch (operation) {
            case "secondEvict" -> fixture.gateway().evictIdle(fixture.nowSec(), fixture.ttlConfig())
                    .get(5, TimeUnit.SECONDS);
            case "endpointReconcile", "getProvider" -> assertReleaseOk(fixture.gateway(), key, "delete");
            case "release" -> secondRelease = fixture.gateway().releaseSandbox(key, "delete").get(5, TimeUnit.SECONDS);
            default -> throw new IllegalArgumentException("Unknown operation " + operation);
        }
        List<String> recreatedDeletes = recreated == null ? List.of() : List.copyOf(recreated.deletedIds);
        System.out.println("TTL-T2-" + operation + " deletesAfterOperation=" + deletesAfterOperation
                + ", finalDeletes=" + fixture.retainedProvider().deletedIds
                + ", success=" + fixture.retainedProvider().successfulDeletes
                + ", failed=" + fixture.retainedProvider().failedDeletes
                + ", recreatedDeletes=" + recreatedDeletes
                + ", retained=" + retainedSandboxIds(fixture.gateway(), key)
                + ", generations=" + fixture.gateway().trackedGenerationCount()
                + ", events=" + C2ManagedProvider.DELETE_EVENTS);
        C2ManagedProvider finalRecreated = recreated;
        GatewayResponse finalRelease = release;
        GatewayResponse finalSecondRelease = secondRelease;
        assertAll(
                () -> assertEquals(List.of(retainedId), fixture.retainedProvider().deletedIds,
                        "A second operation must not duplicate the in-flight physical DELETE"),
                () -> assertEquals(List.of(retainedId), fixture.retainedProvider().successfulDeletes),
                () -> assertTrue(fixture.retainedProvider().failedDeletes.isEmpty()),
                () -> assertTrue(fixture.activeProvider().deletedIds.isEmpty()),
                () -> assertEquals(List.of(), retainedSandboxIds(fixture.gateway(), key),
                        "Completing the original DELETE must not leave ghost retry ownership"),
                () -> assertEquals(0, fixture.gateway().trackedGenerationCount()),
                () -> {
                    if (finalRecreated != null) {
                        assertEquals(List.of(key), finalRecreated.deletedIds);
                    }
                },
                () -> {
                    if (finalRelease != null) {
                        assertNotEquals(StatusCode.SUCCESS.getCode(), finalRelease.code());
                        assertNotEquals(StatusCode.SUCCESS.getCode(), finalSecondRelease.code());
                    }
                });
    }

    private record ConfirmedOrphanFixture(
            FaultStore store,
            SandboxGateway gateway,
            SandboxGatewayConfig config,
            SandboxGatewayConfig ttlConfig,
            C2ManagedProvider orphanProvider,
            C2ManagedProvider primaryProvider,
            CompletableFuture<Void> physicalDelete,
            CompletableFuture<Void> eviction,
            double nowSec) {
    }

    private static ConfirmedOrphanFixture prepareConfirmedOrphanDeleteInFlight(
            String key, String primaryId, String orphanId) throws Exception {
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        RetainedActiveProviders providers = prepareDynamicOrphanOnGateway(
                gateway, cfg, store, key, primaryId, orphanId);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        CompletableFuture<Void> physicalDelete = new CompletableFuture<>();
        providers.capturedProvider().setNextDeleteFuture(physicalDelete);
        CompletableFuture<Void> eviction = gateway.evictIdle(nowSec, ttlCfg);
        assertEquals(List.of(primaryId), providers.activeProvider().deletedIds);
        assertEquals(List.of(orphanId), providers.capturedProvider().deletedIds);
        assertFalse(eviction.isDone(), "The confirmed orphan DELETE must remain in flight");
        assertEquals(0, gateway.trackedGenerationCount(),
                "Confirmed eviction must detach the old generation before the held orphan completes");
        return new ConfirmedOrphanFixture(store, gateway, cfg, ttlCfg,
                providers.capturedProvider(), providers.activeProvider(), physicalDelete, eviction, nowSec);
    }

    private static void assertSequentialOrphanFailureRestoresCrossKeySuffix(String failureMode) throws Exception {
        List<String> keys = List.of("a", "b", "c");
        List<String> primaryIds = List.of("ttl-t5-primary-a", "ttl-t5-primary-b", "ttl-t5-primary-c");
        List<String> orphanIds = List.of("ttl-t5-orphan-a", "ttl-t5-orphan-b", "ttl-t5-orphan-c");
        for (int index = 0; index < keys.size(); index++) {
            assertNotEquals(primaryIds.get(index), orphanIds.get(index),
                    "Each expired primary must differ from its dynamic orphan so the overlap filter cannot exclude it");
        }
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        List<RetainedActiveProviders> providers = new ArrayList<>();
        for (int index = 0; index < keys.size(); index++) {
            providers.add(prepareDynamicOrphanOnGateway(
                    gateway, cfg, store, keys.get(index), primaryIds.get(index), orphanIds.get(index)));
        }
        double nowSec = System.currentTimeMillis() / 1000.0d;
        for (String key : keys) {
            store.age(key, nowSec - 120.0d);
        }
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        IllegalStateException cause = new IllegalStateException("sequential orphan " + failureMode);
        if ("synchronousThrow".equals(failureMode)) {
            providers.get(1).capturedProvider().throwOnNextDelete(cause);
        } else if ("nullFuture".equals(failureMode)) {
            providers.get(1).capturedProvider().returnNullOnNextDelete();
        } else {
            throw new IllegalArgumentException("Unknown failure mode " + failureMode);
        }

        CompletableFuture<Void> failedEviction = gateway.evictIdle(nowSec, ttlCfg);
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> failedEviction.get(5, TimeUnit.SECONDS));
        if ("nullFuture".equals(failureMode)) {
            assertTrue(rootCause(failure) instanceof NullPointerException);
        } else {
            assertSame(cause, rootCause(failure));
        }
        List<String> eventsAfterFailure = List.copyOf(C2ManagedProvider.DELETE_EVENTS);
        List<List<String>> deletesAfterFailure = providers.stream()
                .map(entry -> List.copyOf(entry.capturedProvider().deletedIds)).toList();
        List<List<String>> retainedAfterFailure = keys.stream()
                .map(key -> retainedSandboxIds(gateway, key)).toList();
        int generationsAfterFailure = gateway.trackedGenerationCount();
        gateway.evictIdle(nowSec, ttlCfg).get(5, TimeUnit.SECONDS);
        List<List<String>> finalDeletes = providers.stream()
                .map(entry -> List.copyOf(entry.capturedProvider().deletedIds)).toList();
        List<List<String>> finalSuccess = providers.stream()
                .map(entry -> List.copyOf(entry.capturedProvider().successfulDeletes)).toList();
        List<List<String>> primaryDeletes = providers.stream()
                .map(entry -> List.copyOf(entry.activeProvider().deletedIds)).toList();
        List<String> finalEvents = List.copyOf(C2ManagedProvider.DELETE_EVENTS);
        System.out.println("TTL-T5-" + failureMode + " eventsAfterFailure=" + eventsAfterFailure
                + ", deletesAfterFailure=" + deletesAfterFailure
                + ", retainedAfterFailure=" + retainedAfterFailure
                + ", finalDeletes=" + finalDeletes + ", finalSuccess=" + finalSuccess
                + ", primaryDeletes=" + primaryDeletes + ", finalEvents=" + finalEvents);
        assertAll(
                () -> assertEquals(List.of(primaryIds.get(0), primaryIds.get(1), primaryIds.get(2),
                        orphanIds.get(0), orphanIds.get(1)), eventsAfterFailure,
                        "The global sequence must prove the synchronous/null failure occurs at orphan index 1"),
                () -> assertEquals(List.of(primaryIds.get(0), primaryIds.get(1), primaryIds.get(2),
                        orphanIds.get(0), orphanIds.get(1), orphanIds.get(1), orphanIds.get(2)), finalEvents),
                () -> assertEquals(List.of(List.of(orphanIds.get(0)), List.of(orphanIds.get(1)), List.of()),
                        deletesAfterFailure,
                        "The index>0 failure must short-circuit the cross-key suffix"),
                () -> assertEquals(List.of(List.of(), List.of(orphanIds.get(1)), List.of(orphanIds.get(2))),
                        retainedAfterFailure,
                        "Only the failed and skipped suffix entries must be restored"),
                () -> assertEquals(2, generationsAfterFailure),
                () -> assertEquals(List.of(
                        List.of(orphanIds.get(0)),
                        List.of(orphanIds.get(1), orphanIds.get(1)),
                        List.of(orphanIds.get(2))), finalDeletes),
                () -> assertEquals(orphanIds.stream().map(List::of).toList(), finalSuccess),
                () -> assertEquals(primaryIds.stream().map(List::of).toList(), primaryDeletes),
                () -> assertEquals(0, gateway.trackedGenerationCount()));
    }

    private static boolean generationBoolean(SandboxGateway gateway, String key, String fieldName) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                throw new AssertionError("Missing generation for " + key);
            }
            Field field = generation.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.getBoolean(generation);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect generation flag " + fieldName, failure);
        }
    }

    private record RetainedActiveProviders(
            C2ManagedProvider capturedProvider,
            C2ManagedProvider activeProvider) {
    }

    private static RetainedActiveProviders preparePublicDeleteMatchedKey(
            SandboxGateway gateway,
            SandboxGatewayConfig cfg,
            FaultStore store,
            String key,
            String sharedId) throws Exception {
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        store.rawSet(key, runningRecord(sharedId, C2_PROVIDER_TYPE));
        C2ManagedProvider activeProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider capturedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(gateway, key, capturedProvider, sharedId, BASE_URL, false, false);
        detachProviderForFixture(gateway, key, "c2n");
        return new RetainedActiveProviders(capturedProvider, activeProvider);
    }

    private static void prependRetainedClaimForFixture(
            SandboxGateway gateway,
            String key,
            SandboxLifecycleProvider provider,
            String sandboxId) {
        Object prepended = addRetainedClaimForFixture(
                gateway, key, provider, sandboxId, BASE_URL, true, true);
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> claims = (List<Object>) retainedField.get(generation);
            claims.removeIf(candidate -> candidate == prepended);
            claims.add(0, prepended);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to order retained cleanup fixture", failure);
        }
    }

    private static SandboxLifecycleProvider retainedProviderForFixture(SandboxGateway gateway, String key) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            List<?> claims = (List<?>) retainedField.get(generation);
            if (claims.isEmpty()) {
                throw new AssertionError("Missing retained provider fixture for " + key);
            }
            Field providerField = claims.get(0).getClass().getDeclaredField("provider");
            providerField.setAccessible(true);
            return (SandboxLifecycleProvider) providerField.get(claims.get(0));
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect retained provider fixture", failure);
        }
    }

    private static void removeRetainedClaimsForFixture(
            SandboxGateway gateway, String key, SandboxLifecycleProvider provider) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            List<?> claims = (List<?>) retainedField.get(generation);
            Field providerField = null;
            for (Object claim : List.copyOf(claims)) {
                if (providerField == null) {
                    providerField = claim.getClass().getDeclaredField("provider");
                    providerField.setAccessible(true);
                }
                if (providerField.get(claim) == provider) {
                    ((List<?>) retainedField.get(generation)).remove(claim);
                    return;
                }
            }
        } catch (ReflectiveOperationException | UnsupportedOperationException failure) {
            throw new AssertionError("Unable to adjust retained identity fixture", failure);
        }
    }

    private static void setRetainedCleanupForFixture(
            SandboxGateway gateway, String key, boolean requiresCleanup) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> claims = (List<Object>) retainedField.get(generation);
            Class<?> retainedType = Class.forName(
                    "com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway$RetainedDelete");
            Constructor<?> constructor = retainedType.getDeclaredConstructor(
                    String.class, SandboxLifecycleProvider.class, String.class, String.class,
                    boolean.class, boolean.class);
            constructor.setAccessible(true);
            for (int index = 0; index < claims.size(); index++) {
                Object claim = claims.get(index);
                Field isolationKey = retainedType.getDeclaredField("isolationKey");
                Field provider = retainedType.getDeclaredField("provider");
                Field sandboxId = retainedType.getDeclaredField("sandboxId");
                Field baseUrl = retainedType.getDeclaredField("baseUrl");
                Field dynamic = retainedType.getDeclaredField("isNewlyCreatedDynamic");
                for (Field field : List.of(isolationKey, provider, sandboxId, baseUrl, dynamic)) {
                    field.setAccessible(true);
                }
                claims.set(index, constructor.newInstance(
                        isolationKey.get(claim), provider.get(claim), sandboxId.get(claim), baseUrl.get(claim),
                        dynamic.getBoolean(claim), requiresCleanup));
            }
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to adjust retained cleanup fixture timing", failure);
        }
    }

    private static void detachProviderForFixture(SandboxGateway gateway, String key, String opType) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            Field providersField = generation.getClass().getDeclaredField("providers");
            providersField.setAccessible(true);
            ((Map<?, ?>) providersField.get(generation)).remove(opType);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to detach retained fixture provider", failure);
        }
    }

    private static SandboxLifecycleProvider.GenerationScope currentGenerationScope(
            SandboxGateway gateway,
            String key) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                return null;
            }
            Field scopeField = generation.getClass().getDeclaredField("scope");
            scopeField.setAccessible(true);
            return (SandboxLifecycleProvider.GenerationScope) scopeField.get(generation);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect current generation scope", failure);
        }
    }

    private static Runnable evictionCleanup(SandboxLifecycleProvider.GenerationScope scope) {
        try {
            Field field = SandboxLifecycleProvider.GenerationScope.class.getDeclaredField("evictionCleanup");
            field.setAccessible(true);
            return (Runnable) field.get(scope);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect generation cleanup", failure);
        }
    }

    private static List<String> retainedSandboxIds(SandboxGateway gateway, String key) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                return List.of();
            }
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            List<?> retained = (List<?>) retainedField.get(generation);
            List<String> sandboxIds = new ArrayList<>(retained.size());
            for (Object entry : retained) {
                Field sandboxIdField = entry.getClass().getDeclaredField("sandboxId");
                sandboxIdField.setAccessible(true);
                sandboxIds.add((String) sandboxIdField.get(entry));
            }
            return List.copyOf(sandboxIds);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect retained ownership for the deterministic oracle", failure);
        }
    }

    private static Object addRetainedClaimForFixture(
            SandboxGateway gateway,
            String key,
            SandboxLifecycleProvider provider,
            String sandboxId,
            String baseUrl,
            boolean isDynamic,
            boolean requiresCleanup) {
        try {
            Class<?> retainedType = Class.forName(
                    "com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway$RetainedDelete");
            Constructor<?> constructor = retainedType.getDeclaredConstructor(
                    String.class, SandboxLifecycleProvider.class, String.class, String.class,
                    boolean.class, boolean.class);
            constructor.setAccessible(true);
            Object claim = constructor.newInstance(
                    key, provider, sandboxId, baseUrl, isDynamic, requiresCleanup);
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                throw new AssertionError("Missing generation for retained fixture " + key);
            }
            Method addRetained = generation.getClass().getDeclaredMethod("addRetainedDelete", retainedType);
            addRetained.setAccessible(true);
            addRetained.invoke(generation, claim);
            if (requiresCleanup) {
                Field verification = generation.getClass().getDeclaredField("isStoreVerificationRequired");
                verification.setAccessible(true);
                verification.setBoolean(generation, true);
            }
            return claim;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to install retained cleanup fixture", failure);
        }
    }

    private static Object soleRetainedDelete(SandboxGateway gateway, String key) {
        try {
            Field generationsField = SandboxGateway.class.getDeclaredField("keyGenerations");
            generationsField.setAccessible(true);
            Object generation = ((Map<?, ?>) generationsField.get(gateway)).get(key);
            if (generation == null) {
                throw new AssertionError("Missing generation for " + key);
            }
            Field retainedField = generation.getClass().getDeclaredField("retainedDeletes");
            retainedField.setAccessible(true);
            List<?> retained = (List<?>) retainedField.get(generation);
            assertEquals(1, retained.size(), "Expected one retained identity for " + key);
            return retained.get(0);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect retained identity for " + key, failure);
        }
    }

    private static boolean retainedDeleteBoolean(Object retainedDelete, String fieldName) {
        try {
            Field field = retainedDelete.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.getBoolean(retainedDelete);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect retained delete flag " + fieldName, failure);
        }
    }

    private record UncertainRetainedPrimaryFixture(
            FaultStore store,
            SandboxGateway gateway,
            SandboxGatewayConfig config,
            SandboxGatewayConfig ttlConfig,
            C2ManagedProvider retainedProvider,
            C2ManagedProvider activeProvider,
            double nowSec) {
    }

    private static UncertainRetainedPrimaryFixture prepareUncertainRetainedPrimary(
            String key, String retainedId, boolean isDynamic) throws Exception {
        C2ManagedProvider.reset();
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "shell", C2ManagedProvider.class);
        SandboxRegistry.registerProvider(C2_PROVIDER_TYPE, "c2n", C2ManagedProvider.class);
        FaultStore store = new FaultStore();
        store.rawSet(key, runningRecord(retainedId, C2_PROVIDER_TYPE));
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig cfg = preDeployConfig(C2_PROVIDER_TYPE);
        C2ManagedProvider activeProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "shell").get(5, TimeUnit.SECONDS);
        C2ManagedProvider retainedProvider = (C2ManagedProvider)
                gateway.getOrCreateProvider(cfg, key, "c2n").get(5, TimeUnit.SECONDS);
        addRetainedClaimForFixture(
                gateway, key, retainedProvider, retainedId, BASE_URL, isDynamic, isDynamic);
        double nowSec = System.currentTimeMillis() / 1000.0d;
        store.age(key, nowSec - 120.0d);
        store.armEvictGetFailure(key);
        SandboxGatewayConfig ttlCfg = preDeployConfig(C2_PROVIDER_TYPE);
        ttlCfg.getLauncherConfig().setIdleTtlSeconds(60);
        return new UncertainRetainedPrimaryFixture(
                store, gateway, cfg, ttlCfg, retainedProvider, activeProvider, nowSec);
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static void createRetainedDynamicOrphanWithId(
            SandboxGateway gateway, SandboxGatewayConfig cfg, FaultStore store, MockJiuwenBox box,
            String key, String sandboxId, int postSeq) throws Exception {
        box.gatePost(postSeq, sandboxId, new CountDownLatch(0), new CountDownLatch(0));
        createRetainedDynamicOrphan(gateway, cfg, store, key);
    }

    private static void createRetainedDynamicOrphan(
            SandboxGateway gateway, SandboxGatewayConfig cfg, FaultStore store, String key) throws Exception {
        store.armPreWriteDoubleFault();
        GatewayResponse response = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        store.clearFaults();
        assertShellCmdFailed(response);
        assertEquals(null, store.rawSandboxId(key));
    }

    private static void assertEvictIdleDeleteFailure(CompletableFuture<Void> eviction) {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> eviction.get(5, TimeUnit.SECONDS));
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertTrue(cause.getMessage() != null && cause.getMessage().contains("simulated delete failure"),
                "The original DELETE failure must propagate, actual=" + cause);
    }

    private static SandboxGatewayConfig gatewayConfig(HttpClient httpClient, Map<String, Object> extraParams) {
        SandboxGatewayConfig cfg = JiuwenBoxSandboxProfile.config(BASE_URL, new LinkedHashMap<>(extraParams));
        cfg.getParams().put("_ojw_http_client", httpClient);
        return cfg;
    }

    private static SandboxGatewayConfig ttlGatewayConfig(
            HttpClient httpClient, Map<String, Object> extraParams, int ttlSeconds) {
        SandboxGatewayConfig cfg = gatewayConfig(httpClient, extraParams);
        cfg.getLauncherConfig().setIdleTtlSeconds(ttlSeconds);
        return cfg;
    }

    private static SandboxGatewayConfig launcherConfig(String launcherType, String sandboxType) {
        return SandboxGatewayConfig.builder()
                .launcherConfig(SandboxLauncherConfig.builder()
                        .launcherType(launcherType)
                        .sandboxType(sandboxType)
                        .build())
                .timeoutSeconds(30)
                .build();
    }

    private static SandboxGatewayConfig preDeployConfig(String sandboxType) {
        PreDeployLauncherConfig launcher = new PreDeployLauncherConfig(BASE_URL);
        launcher.setSandboxType(sandboxType);
        return SandboxGatewayConfig.builder().launcherConfig(launcher).timeoutSeconds(30).build();
    }

    private static SandboxRecord runningRecord(String sandboxId, String sandboxType) {
        return new SandboxRecord(
                sandboxId, BASE_URL, SandboxStatus.RUNNING, "pre_deploy", sandboxType, "race-config");
    }

    private static SandboxInfo lifecycleInfo(String sandboxId, SandboxPhase phase) {
        return new SandboxInfo(
                sandboxId, phase, "process", null, null, null, null, null, Map.of(), "", "", "");
    }

    private static GatewayResponse execShellOk(
            SandboxGateway gateway, SandboxGatewayConfig cfg, String key) throws Exception {
        GatewayResponse resp = gateway.handleRequest(cfg, shellReq(key)).get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), resp.code());
        if (resp.data() instanceof ExecuteCmdResult cmd) {
            assertEquals(StatusCode.SUCCESS.getCode(), cmd.getCode());
        }
        return resp;
    }

    private static void assertShellOk(GatewayResponse resp) {
        assertEquals(StatusCode.SUCCESS.getCode(), resp.code());
        assertEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) resp.data()).getCode());
    }

    private static void assertShellCmdFailed(GatewayResponse resp) {
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) resp.data()).getCode());
    }

    private static void assertShellCmdFailed(GatewayResponse resp, String message) {
        assertNotEquals(StatusCode.SUCCESS.getCode(), ((ExecuteCmdResult) resp.data()).getCode(), message);
    }

    private static GatewayResponse assertReleaseOk(
            SandboxGateway gateway, String key, String action) throws Exception {
        GatewayResponse resp = gateway.releaseSandbox(key, action).get(5, TimeUnit.SECONDS);
        assertEquals(StatusCode.SUCCESS.getCode(), resp.code());
        return resp;
    }

    private static void awaitLatch(CountDownLatch latch) {
        if (latch == null) {
            return;
        }
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitGate(CountDownLatch entered, CountDownLatch release) {
        if (entered != null) {
            entered.countDown();
        }
        awaitLatch(release);
    }

    private static final class FaultStore extends AbstractSandboxStore {
        private final InMemorySandboxStore delegate = new InMemorySandboxStore();
        final AtomicInteger getCalls = new AtomicInteger();
        final List<String> getKeys = new CopyOnWriteArrayList<>();
        final AtomicBoolean failAllGets = new AtomicBoolean(false);
        final AtomicBoolean failNextGet = new AtomicBoolean(false);
        final AtomicBoolean failBeforeWriteSet = new AtomicBoolean(false);
        final AtomicBoolean failNextBeforeWriteSet = new AtomicBoolean(false);
        final AtomicBoolean failPostWriteSet = new AtomicBoolean(false);
        final AtomicBoolean armReadBackFailure = new AtomicBoolean(false);
        final AtomicBoolean insidePublishGetWindow = new AtomicBoolean(false);
        final AtomicBoolean failPublishGet = new AtomicBoolean(false);
        private final AtomicReference<String> armedEvictFailKey = new AtomicReference<>();
        private final AtomicReference<String> failNextGetForKey = new AtomicReference<>();
        private final AtomicReference<String> watchKey = new AtomicReference<>();
        private final AtomicReference<CountDownLatch> watchLatch = new AtomicReference<>();
        private volatile Consumer<SandboxRecord> setObserver = ignored -> {
        };

        void armPreWriteDoubleFault() {
            failBeforeWriteSet.set(true);
            armReadBackFailure.set(true);
        }

        void armPostWriteDoubleFault() {
            failPostWriteSet.set(true);
            armReadBackFailure.set(true);
        }

        void clearFaults() {
            failBeforeWriteSet.set(false);
            failNextBeforeWriteSet.set(false);
            failPostWriteSet.set(false);
            armReadBackFailure.set(false);
            failNextGet.set(false);
            insidePublishGetWindow.set(false);
        }

        void armEvictGetFailure(String keyOrWildcard) {
            armedEvictFailKey.set(keyOrWildcard);
        }

        void watchNextGet(String key, CountDownLatch latch) {
            watchKey.set(key);
            watchLatch.set(latch);
        }

        Optional<SandboxRecord> rawGet(String key) {
            return delegate.get(key);
        }

        void rawSet(String key, SandboxRecord record) {
            delegate.set(key, record);
        }

        String rawSandboxId(String key) {
            return delegate.get(key).orElseThrow().getSandboxId();
        }

        Optional<SandboxRecord> rawHdel(String key) {
            return delegate.hdel(key);
        }

        void age(String key, double timestampSec) {
            delegate.get(key).orElseThrow().setLastUsedTs(timestampSec);
        }

        @Override
        public Optional<SandboxRecord> get(String isolationKey) {
            getCalls.incrementAndGet();
            getKeys.add(isolationKey);
            if (failAllGets.get()) {
                throw new IllegalStateException("simulated store.get outage");
            }
            if (insidePublishGetWindow.get() && failPublishGet.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated publish pre-write store.get outage");
            }
            String targetedKey = failNextGetForKey.get();
            if (targetedKey != null && ("*".equals(targetedKey) || targetedKey.equals(isolationKey))
                    && failNextGetForKey.compareAndSet(targetedKey, null)) {
                throw new IllegalStateException("simulated targeted store.get outage");
            }
            if (failNextGet.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated one-shot store.get outage");
            }
            Optional<SandboxRecord> result = delegate.get(isolationKey);
            if (isolationKey.equals(watchKey.get())) {
                CountDownLatch latch = watchLatch.getAndSet(null);
                if (latch != null) {
                    latch.countDown();
                }
            }
            return result;
        }

        @Override
        public void set(String isolationKey, SandboxRecord record) {
            if (record.getSandboxId() != null && failNextBeforeWriteSet.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated one-shot pre-write store.set outage");
            }
            if (record.getSandboxId() != null && failBeforeWriteSet.get()) {
                if (armReadBackFailure.compareAndSet(true, false)) {
                    failNextGet.set(true);
                }
                throw new IllegalStateException("simulated pre-write store.set outage");
            }
            delegate.set(isolationKey, record);
            setObserver.accept(record);
            if (record.getSandboxId() != null && failPostWriteSet.get()) {
                if (armReadBackFailure.compareAndSet(true, false)) {
                    failNextGet.set(true);
                }
                throw new IllegalStateException("simulated post-write store.set outage");
            }
        }

        @Override
        public Optional<SandboxRecord> hdel(String isolationKey) {
            return delegate.hdel(isolationKey);
        }

        @Override
        public List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            List<SandboxRecord> evicted = delegate.evictExpired(idleTtlSeconds, now);
            String armed = armedEvictFailKey.get();
            if (!evicted.isEmpty() && armed != null && armedEvictFailKey.compareAndSet(armed, null)) {
                failNextGetForKey.set(armed);
            }
            return evicted;
        }

        @Override
        public List<SandboxRecord> flushdb() {
            return delegate.flushdb();
        }
    }

    private static final class MockJiuwenBox {
        private final String idPrefix;
        final AtomicInteger postSeq = new AtomicInteger();
        final List<String> createBodies = new CopyOnWriteArrayList<>();
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> executedIds = new CopyOnWriteArrayList<>();
        final List<String> deletedIds = new CopyOnWriteArrayList<>();
        final List<String> successfulDeletes = new CopyOnWriteArrayList<>();
        final List<String> describedIds = new CopyOnWriteArrayList<>();
        final List<String> startedIds = new CopyOnWriteArrayList<>();
        final List<String> restartedIds = new CopyOnWriteArrayList<>();
        final List<String> stoppedIds = new CopyOnWriteArrayList<>();
        final List<String> uploadedIds = new CopyOnWriteArrayList<>();
        final List<String> authorizationHeaders = new CopyOnWriteArrayList<>();
        final Map<String, SandboxPhase> phases = new ConcurrentHashMap<>();
        final Set<String> fail404Once = ConcurrentHashMap.newKeySet();
        final Set<String> fail404Always = ConcurrentHashMap.newKeySet();
        final Set<String> failDeleteOnce = ConcurrentHashMap.newKeySet();
        final AtomicBoolean fail500Once = new AtomicBoolean(false);
        private volatile Runnable onPost;
        private volatile int gatedPostSeq;
        private volatile String gatedPostId;
        private volatile CountDownLatch postEntered;
        private volatile CountDownLatch releasePost;
        private volatile long postGateTimeoutSeconds;
        private volatile String gatedDeleteId;
        private volatile CountDownLatch deleteEntered;
        private volatile CountDownLatch releaseDelete;
        private volatile long deleteGateTimeoutSeconds;
        private volatile String watchDeleteId;
        private volatile CountDownLatch watchDeleteLatch;
        private volatile String watchedSuccessfulExecId;
        private volatile CountDownLatch successfulExecLatch;
        private final Map<String, HttpGate> actionGates = new ConcurrentHashMap<>();
        private final Map<String, HttpGate> describeGates = new ConcurrentHashMap<>();
        private final HttpClient client;

        MockJiuwenBox(String idPrefix) throws IOException, InterruptedException {
            this.idPrefix = idPrefix;
            this.client = mockHttp(this::handle);
        }

        HttpClient client() {
            return client;
        }

        MockJiuwenBox onPost(Runnable hook) {
            this.onPost = hook;
            return this;
        }

        MockJiuwenBox gatePost(int targetSeq, String overrideId, CountDownLatch entered, CountDownLatch release) {
            return gatePost(targetSeq, overrideId, entered, release, 5L);
        }

        MockJiuwenBox gatePost(
                int targetSeq, String overrideId, CountDownLatch entered, CountDownLatch release,
                long timeoutSeconds) {
            this.gatedPostSeq = targetSeq;
            this.gatedPostId = overrideId;
            this.postEntered = entered;
            this.releasePost = release;
            this.postGateTimeoutSeconds = timeoutSeconds;
            return this;
        }

        MockJiuwenBox gateDelete(String targetId, CountDownLatch entered, CountDownLatch release) {
            return gateDelete(targetId, entered, release, 5L);
        }

        MockJiuwenBox gateDelete(
                String targetId, CountDownLatch entered, CountDownLatch release, long timeoutSeconds) {
            this.gatedDeleteId = targetId;
            this.deleteEntered = entered;
            this.releaseDelete = release;
            this.deleteGateTimeoutSeconds = timeoutSeconds;
            return this;
        }

        MockJiuwenBox watchDelete(String targetId, CountDownLatch latch) {
            this.watchDeleteId = targetId;
            this.watchDeleteLatch = latch;
            return this;
        }

        MockJiuwenBox watchSuccessfulExecution(String targetId, CountDownLatch latch) {
            this.watchedSuccessfulExecId = targetId;
            this.successfulExecLatch = latch;
            return this;
        }

        MockJiuwenBox gateAction(
                String action, String targetId, CountDownLatch entered, CountDownLatch release) {
            actionGates.put(action + ":" + targetId, new HttpGate(entered, release));
            return this;
        }

        MockJiuwenBox gateDescribe(String targetId, CountDownLatch entered, CountDownLatch release) {
            describeGates.put(targetId, new HttpGate(entered, release));
            return this;
        }

        List<String> actionTargets(String action) {
            return switch (action) {
                case "start" -> startedIds;
                case "restart" -> restartedIds;
                case "stop" -> stoppedIds;
                default -> throw new IllegalArgumentException("Unknown lifecycle action: " + action);
            };
        }

        private void awaitHttpGate(HttpGate gate, String description) throws InterruptedException {
            if (gate == null) {
                return;
            }
            gate.entered().countDown();
            assertTrue(gate.release().await(5, TimeUnit.SECONDS), "Timed out at HTTP gate " + description);
        }

        private String infoJson(String sandboxId) {
            SandboxPhase phase = phases.getOrDefault(sandboxId, SandboxPhase.READY);
            return "{\"id\":\"" + sandboxId + "\",\"phase\":\"" + phase.value()
                    + "\",\"runtime\":\"process\",\"error_message\":\"mock lifecycle error\"}";
        }

        private record HttpGate(CountDownLatch entered, CountDownLatch release) {
        }

        private HttpResponse<String> handle(HttpRequest req) throws InterruptedException {
            String path = req.uri().getPath();
            String method = req.method();
            authorizationHeaders.add(req.headers().firstValue("Authorization").orElse(""));
            if ("POST".equals(method) && "/api/v1/sandboxes".equals(path)) {
                createBodies.add(readBody(req));
                int seq = postSeq.incrementAndGet();
                String id = seq == gatedPostSeq && gatedPostId != null ? gatedPostId : idPrefix + seq;
                if (seq == gatedPostSeq) {
                    postEntered.countDown();
                    assertTrue(releasePost.await(postGateTimeoutSeconds, TimeUnit.SECONDS));
                }
                Runnable hook = onPost;
                if (hook != null) {
                    hook.run();
                }
                events.add("create:" + id);
                return mockResp(201, infoJson(id));
            }
            if ("POST".equals(method) && path.matches("/api/v1/sandboxes/[^/]+/upload")) {
                String[] parts = path.split("/");
                String uploadedId = parts[parts.length - 2];
                uploadedIds.add(uploadedId);
                events.add("upload:" + uploadedId);
                return mockResp(200, "{}");
            }
            if ("POST".equals(method) && path.matches("/api/v1/sandboxes/[^/]+/(start|restart|stop)")) {
                String[] parts = path.split("/");
                String action = parts[parts.length - 1];
                String targetId = parts[parts.length - 2];
                actionTargets(action).add(targetId);
                awaitHttpGate(actionGates.remove(action + ":" + targetId), action + ":" + targetId);
                SandboxPhase newPhase = "stop".equals(action) ? SandboxPhase.STOPPED : SandboxPhase.READY;
                phases.put(targetId, newPhase);
                events.add(action + ":" + targetId);
                return mockResp(200, infoJson(targetId));
            }
            if ("POST".equals(method) && path.endsWith("/exec")) {
                String[] parts = path.split("/");
                String targetId = parts[parts.length - 2];
                executedIds.add(targetId);
                if (fail500Once.compareAndSet(true, false)) {
                    events.add("exec:" + targetId + ":500");
                    return mockResp(500, "{\"error\":\"stream boom\"}");
                }
                if (fail404Always.contains(targetId) || fail404Once.remove(targetId)) {
                    events.add("exec:" + targetId + ":404");
                    return mockResp(404, "{\"detail\":\"Sandbox " + targetId + " not found\"}");
                }
                events.add("exec:" + targetId + ":200");
                if (targetId.equals(watchedSuccessfulExecId) && successfulExecLatch != null) {
                    successfulExecLatch.countDown();
                }
                return mockResp(200, "{\"stdout\":\"ok\",\"stderr\":\"\",\"exit_code\":0}");
            }
            if ("GET".equals(method) && path.matches("/api/v1/sandboxes/[^/]+")) {
                String describedId = path.substring(path.lastIndexOf('/') + 1);
                describedIds.add(describedId);
                awaitHttpGate(describeGates.remove(describedId), "describe:" + describedId);
                return mockResp(200, infoJson(describedId));
            }
            if ("DELETE".equals(method)) {
                String deletedId = path.substring(path.lastIndexOf('/') + 1);
                if (deletedId.equals(gatedDeleteId) && deleteEntered != null && deleteEntered.getCount() == 1) {
                    deleteEntered.countDown();
                    assertTrue(releaseDelete.await(deleteGateTimeoutSeconds, TimeUnit.SECONDS));
                }
                deletedIds.add(deletedId);
                events.add("delete:" + deletedId);
                if (failDeleteOnce.remove(deletedId)) {
                    events.add("delete-failed:" + deletedId);
                    return mockResp(500, "{\"error\":\"simulated delete failure\"}");
                }
                successfulDeletes.add(deletedId);
                events.add("delete-succeeded:" + deletedId);
                if (deletedId.equals(watchDeleteId) && watchDeleteLatch != null) {
                    watchDeleteLatch.countDown();
                }
                return mockResp(204, "");
            }
            return mockResp(200, "{}");
        }
    }

    private static GatewayInvokeRequest shellReq(String key) {
        return GatewayInvokeRequest.builder()
                .opType("shell")
                .method("executeCmd")
                .params(Map.of("command", "echo hi"))
                .isolationKey(key)
                .build();
    }

    private static GatewayInvokeRequest streamShellReq(String key) {
        return GatewayInvokeRequest.builder()
                .opType("shell")
                .method("executeCmdStream")
                .params(Map.of("command", "echo stream"))
                .isolationKey(key)
                .build();
    }

    private static GatewayInvokeRequest codeReq(String key) {
        return GatewayInvokeRequest.builder()
                .opType("code")
                .method("executeCode")
                .params(Map.of("code", "print(1)", "language", "python"))
                .isolationKey(key)
                .build();
    }

    @FunctionalInterface
    private interface HttpHandler {
        HttpResponse<String> handle(HttpRequest request) throws Exception;
    }

    private static HttpClient mockHttp(HttpHandler handler) throws IOException, InterruptedException {
        HttpClient client = mock(HttpClient.class);
        when(client.send(any(HttpRequest.class), any())).thenAnswer(inv -> {
            HttpRequest request = inv.getArgument(0);
            return withLifecycleDefaults(request, handler.handle(request));
        });
        return client;
    }

    private static HttpResponse<String> withLifecycleDefaults(
            HttpRequest request, HttpResponse<String> response) {
        String path = request.uri().getPath();
        int status = response.statusCode();
        if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path) && status == 201) {
            return mockResp(status, withReadyPhase(response.body()));
        }
        if ("GET".equals(request.method()) && path.matches("/api/v1/sandboxes/[^/]+")
                && status >= 200 && status < 300
                && (response.body() == null || !response.body().contains("\"phase\""))) {
            String sandboxId = path.substring(path.lastIndexOf('/') + 1);
            return mockResp(200, "{\"id\":\"" + sandboxId
                    + "\",\"phase\":\"ready\",\"runtime\":\"process\"}");
        }
        return response;
    }

    private static String withReadyPhase(String body) {
        if (body != null && body.contains("\"phase\"")) {
            return body;
        }
        String payload = body == null || body.isBlank() ? "{}" : body;
        int closingBrace = payload.lastIndexOf('}');
        String separator = payload.substring(0, closingBrace).trim().equals("{") ? "" : ",";
        return payload.substring(0, closingBrace) + separator
                + "\"phase\":\"ready\",\"runtime\":\"process\"}";
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockResp(int status, String body) {
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(status);
        when(resp.body()).thenReturn(body);
        return resp;
    }

    @SuppressWarnings("unchecked")
    private static void subscribeAll(Flow.Publisher<?> publisher, CountDownLatch done) {
        ((Flow.Publisher<Object>) publisher).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(Object item) {
                // ignore
            }

            @Override
            public void onError(Throwable throwable) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void subscribeAndCancel(Flow.Publisher<?> publisher, CountDownLatch subscribed) {
        ((Flow.Publisher<Object>) publisher).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.cancel();
                subscribed.countDown();
            }

            @Override
            public void onNext(Object item) {
                // ignore
            }

            @Override
            public void onError(Throwable throwable) {
                // ignore
            }

            @Override
            public void onComplete() {
                // ignore
            }
        });
    }

    private static String readBody(HttpRequest request) {
        if (request.bodyPublisher().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        CountDownLatch done = new CountDownLatch(1);
        request.bodyPublisher().get().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                sb.append(new String(bytes, StandardCharsets.UTF_8));
            }

            @Override
            public void onError(Throwable throwable) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        awaitLatch(done);
        return sb.toString();
    }

    /**
     * Test provider whose first construction blocks on a latch to exercise [G2] cross-release discard.
     */
    public static final class ProviderConstructGateProvider {
        static final AtomicReference<ProviderConstructGateProvider> FIRST_INSTANCE = new AtomicReference<>();
        private static final AtomicInteger CONSTRUCT_COUNT = new AtomicInteger();
        private static volatile CountDownLatch firstEntered;
        private static volatile CountDownLatch releaseFirst;

        public ProviderConstructGateProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            if (CONSTRUCT_COUNT.incrementAndGet() == 1) {
                FIRST_INSTANCE.set(this);
                awaitGate(firstEntered, releaseFirst);
            }
        }

        static void gateFirst(CountDownLatch entered, CountDownLatch release) {
            CONSTRUCT_COUNT.set(0);
            FIRST_INSTANCE.set(null);
            firstEntered = entered;
            releaseFirst = release;
        }

        static void reset() {
            CONSTRUCT_COUNT.set(0);
            FIRST_INSTANCE.set(null);
            firstEntered = null;
            releaseFirst = null;
        }
    }

    /**
     * Test {@link SandboxLauncher} wrapping {@link PreDeploymentLauncher} whose first launch blocks on a latch.
     */
    public static final class SlowPreDeployLauncher extends SandboxLauncher {
        static final AtomicInteger DELETE_CALLS = new AtomicInteger();
        private static final AtomicInteger CALLS = new AtomicInteger();
        private static volatile CountDownLatch entered;
        private static volatile CountDownLatch release;
        private final PreDeploymentLauncher delegate = new PreDeploymentLauncher();

        static void blockFirstLaunch(CountDownLatch onEnter, CountDownLatch onRelease) {
            CALLS.set(0);
            DELETE_CALLS.set(0);
            entered = onEnter;
            release = onRelease;
        }

        static void reset() {
            CALLS.set(0);
            DELETE_CALLS.set(0);
            entered = null;
            release = null;
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            DELETE_CALLS.incrementAndGet();
            return delegate.delete(sandboxId);
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            if (CALLS.incrementAndGet() == 1) {
                return CompletableFuture.supplyAsync(() -> {
                    awaitGate(entered, release);
                    return delegate.launch(config, timeoutSeconds, isolationKey).join();
                });
            }
            return delegate.launch(config, timeoutSeconds, isolationKey);
        }
    }

    /**
     * Custom stateful launcher returning unique physical IDs and recording deletions.
     */
    public static final class StatefulRaceLauncher extends SandboxLauncher {
        static final List<String> DELETED_IDS = Collections.synchronizedList(new ArrayList<>());
        private static final AtomicInteger SEQ = new AtomicInteger();
        private static volatile CountDownLatch pairLatch;
        private static volatile CountDownLatch releaseLatch;
        private static volatile CountDownLatch singleEntered;
        private static volatile CountDownLatch singleRelease;
        private static volatile String fixedId;
        private static final AtomicInteger SINGLE_CALLS = new AtomicInteger();

        static void configureConcurrentPair(CountDownLatch pair, CountDownLatch release) {
            reset();
            pairLatch = pair;
            releaseLatch = release;
        }

        static void configureSingleBlockedWithFixedId(
                CountDownLatch entered, CountDownLatch release, String sharedId) {
            reset();
            singleEntered = entered;
            singleRelease = release;
            fixedId = sharedId;
        }

        static void reset() {
            DELETED_IDS.clear();
            SEQ.set(0);
            SINGLE_CALLS.set(0);
            pairLatch = null;
            releaseLatch = null;
            singleEntered = null;
            singleRelease = null;
            fixedId = null;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            int n = SEQ.incrementAndGet();
            String configuredId = fixedId;
            String id = configuredId != null ? configuredId : "stateful-" + n;
            return CompletableFuture.supplyAsync(() -> {
                if (pairLatch != null && releaseLatch != null) {
                    awaitGate(pairLatch, releaseLatch);
                }
                if (singleEntered != null && singleRelease != null && SINGLE_CALLS.incrementAndGet() == 1) {
                    awaitGate(singleEntered, singleRelease);
                }
                return new LaunchedSandbox(BASE_URL, id);
            });
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            if (sandboxId != null && !sandboxId.isBlank()) {
                DELETED_IDS.add(sandboxId);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> pause(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> resume(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            return CompletableFuture.completedFuture(SandboxStatus.RUNNING);
        }
    }

    /**
     * Launcher whose first {@code checkStatus} blocks and returns RUNNING while the second returns KILLED.
     */
    public static final class StatusRaceLauncher extends SandboxLauncher {
        private static final AtomicInteger CHECK_SEQ = new AtomicInteger();
        private static final AtomicInteger LAUNCH_SEQ = new AtomicInteger();
        private static volatile CountDownLatch firstCheckEntered;
        private static volatile CountDownLatch releaseFirstCheck;

        static void configure(CountDownLatch entered, CountDownLatch release) {
            CHECK_SEQ.set(0);
            LAUNCH_SEQ.set(0);
            firstCheckEntered = entered;
            releaseFirstCheck = release;
        }

        static void reset() {
            CHECK_SEQ.set(0);
            LAUNCH_SEQ.set(0);
            firstCheckEntered = null;
            releaseFirstCheck = null;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox(BASE_URL, "fresh-id-" + LAUNCH_SEQ.incrementAndGet()));
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            if (CHECK_SEQ.incrementAndGet() == 1) {
                return CompletableFuture.supplyAsync(() -> {
                    awaitGate(firstCheckEntered, releaseFirstCheck);
                    return SandboxStatus.RUNNING;
                });
            }
            return CompletableFuture.completedFuture(SandboxStatus.KILLED);
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> pause(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> resume(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Launcher that always fails cold launch to verify generation cleanup on failure.
     */
    public static final class FailingColdLauncher extends SandboxLauncher {
        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.failedFuture(new IllegalStateException("launch boom"));
        }
    }

    /**
     * Launcher whose first {@code checkStatus} blocks and returns a configured late status
     * while subsequent {@code checkStatus} calls return RUNNING immediately.
     */
    public static final class LateStatusRaceLauncher extends SandboxLauncher {
        static final AtomicInteger LAUNCH_CALLS = new AtomicInteger();
        private static final AtomicInteger CHECK_SEQ = new AtomicInteger();
        private static volatile CountDownLatch firstCheckEntered;
        private static volatile CountDownLatch releaseFirstCheck;
        private static volatile SandboxStatus firstCheckResult = SandboxStatus.RUNNING;

        static void configure(CountDownLatch entered, CountDownLatch release, SandboxStatus lateStatus) {
            LAUNCH_CALLS.set(0);
            CHECK_SEQ.set(0);
            firstCheckEntered = entered;
            releaseFirstCheck = release;
            firstCheckResult = lateStatus;
        }

        static void reset() {
            LAUNCH_CALLS.set(0);
            CHECK_SEQ.set(0);
            firstCheckEntered = null;
            releaseFirstCheck = null;
            firstCheckResult = SandboxStatus.RUNNING;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox(BASE_URL, "relaunch-" + LAUNCH_CALLS.incrementAndGet()));
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            if (CHECK_SEQ.incrementAndGet() == 1) {
                SandboxStatus result = firstCheckResult;
                return CompletableFuture.supplyAsync(() -> {
                    awaitGate(firstCheckEntered, releaseFirstCheck);
                    return result;
                });
            }
            return CompletableFuture.completedFuture(SandboxStatus.RUNNING);
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Launcher whose first launch fails immediately while its second launch blocks and returns LIVE-2.
     */
    public static final class FailThenLiveLauncher extends SandboxLauncher {
        static final AtomicInteger LAUNCH_CALLS = new AtomicInteger();
        private static volatile CountDownLatch secondEntered;
        private static volatile CountDownLatch releaseSecond;

        static void configure(CountDownLatch entered, CountDownLatch release) {
            LAUNCH_CALLS.set(0);
            secondEntered = entered;
            releaseSecond = release;
        }

        static void reset() {
            LAUNCH_CALLS.set(0);
            secondEntered = null;
            releaseSecond = null;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            int n = LAUNCH_CALLS.incrementAndGet();
            if (n == 1) {
                return CompletableFuture.supplyAsync(() -> {
                    awaitLatch(secondEntered);
                    throw new IllegalStateException("launch #1 boom");
                });
            }
            if (n == 2) {
                return CompletableFuture.supplyAsync(() -> {
                    awaitGate(secondEntered, releaseSecond);
                    return new LaunchedSandbox(BASE_URL, "LIVE-2");
                });
            }
            return CompletableFuture.completedFuture(new LaunchedSandbox(BASE_URL, "LIVE-" + n));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Launcher fallback probe for provider-backed pause release. */
    public static final class FrozenPauseLauncher extends SandboxLauncher {
        static final List<String> PAUSED_IDS = new CopyOnWriteArrayList<>();

        static void reset() {
            PAUSED_IDS.clear();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox(BASE_URL));
        }

        @Override
        public CompletableFuture<Void> pause(String sandboxId) {
            PAUSED_IDS.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Recording launcher for blank-ID callback compatibility probes. */
    public static final class RecordingBlankLauncher extends SandboxLauncher {
        static final List<String> DELETED_IDS = new CopyOnWriteArrayList<>();
        static final AtomicBoolean FAIL_DELETES = new AtomicBoolean();

        static void reset() {
            DELETED_IDS.clear();
            FAIL_DELETES.set(false);
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox(BASE_URL, isolationKey));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            DELETED_IDS.add(sandboxId);
            return FAIL_DELETES.get()
                    ? CompletableFuture.failedFuture(new IllegalStateException("blank launcher delete failure"))
                    : CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Launcher with controllable blocking delete for testing release finish failure safety.
     */
    public static final class BlockingDeleteLauncher extends SandboxLauncher {
        private static final AtomicInteger SEQ = new AtomicInteger();
        private static volatile CountDownLatch deleteEntered;
        private static volatile CountDownLatch releaseDelete;
        private static volatile boolean failDelete;

        static void configure(CountDownLatch entered, CountDownLatch release, boolean shouldFail) {
            deleteEntered = entered;
            releaseDelete = release;
            failDelete = shouldFail;
        }

        static void reset() {
            SEQ.set(0);
            deleteEntered = null;
            releaseDelete = null;
            failDelete = false;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox(BASE_URL, "blk-" + SEQ.incrementAndGet()));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            CountDownLatch e = deleteEntered;
            CountDownLatch r = releaseDelete;
            boolean shouldFail = failDelete;
            return CompletableFuture.runAsync(() -> {
                awaitGate(e, r);
                if (shouldFail) {
                    throw new IllegalStateException("simulated delete failure");
                }
            });
        }
    }

    /**
     * Custom {@link SandboxLifecycleProvider} whose {@code getSandboxId()} counts calls and can block.
     */
    public static final class BlockingGetterLifecycleProvider implements SandboxLifecycleProvider {
        static final AtomicInteger GET_ID_CALLS = new AtomicInteger();
        private static volatile CountDownLatch blockEntered;
        private static volatile CountDownLatch releaseBlock;
        private static volatile RuntimeException nextException;

        private final String baseUrl;

        public BlockingGetterLifecycleProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.baseUrl = endpoint.baseUrl();
        }

        static void blockNextGetId(CountDownLatch entered, CountDownLatch release) {
            blockEntered = entered;
            releaseBlock = release;
            nextException = null;
        }

        static void blockAndThrowNextGetId(
                CountDownLatch entered, CountDownLatch release, RuntimeException exception) {
            blockEntered = entered;
            releaseBlock = release;
            nextException = exception;
        }

        static void reset() {
            GET_ID_CALLS.set(0);
            blockEntered = null;
            releaseBlock = null;
            nextException = null;
        }

        @Override
        public String getSandboxId() {
            GET_ID_CALLS.incrementAndGet();
            CountDownLatch e = blockEntered;
            CountDownLatch r = releaseBlock;
            RuntimeException ex = nextException;
            if (e != null && r != null) {
                blockEntered = null;
                releaseBlock = null;
                nextException = null;
                awaitGate(e, r);
                if (ex != null) {
                    throw ex;
                }
            }
            return "custom-unrelated-id";
        }

        @Override
        public String getSandboxBaseUrl() {
            return baseUrl;
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxInfo> describeSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> startSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> stopSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.STOPPED));
        }

        @Override
        public CompletableFuture<SandboxInfo> restartSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }
    }

    /**
     * Legacy custom provider using only {@code SANDBOX_ID_CALLBACK_PARAM} to verify losing callback isolation.
     */
    public static final class LegacyCallbackRaceProvider {
        private static final AtomicInteger CTOR_SEQ = new AtomicInteger();
        private static volatile CountDownLatch firstEntered;
        private static volatile CountDownLatch releaseFirst;
        private static volatile Consumer<String> firstCallback;

        @SuppressWarnings("unchecked")
        public LegacyCallbackRaceProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            int n = CTOR_SEQ.incrementAndGet();
            Consumer<String> callback = (Consumer<String>) config.getParams()
                    .get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM);
            if (n == 1) {
                firstCallback = callback;
                awaitGate(firstEntered, releaseFirst);
                if (callback != null) {
                    callback.accept("id-1");
                }
            } else {
                if (callback != null) {
                    callback.accept("id-" + n);
                }
            }
        }

        static void configure(CountDownLatch entered, CountDownLatch release) {
            CTOR_SEQ.set(0);
            firstEntered = entered;
            releaseFirst = release;
            firstCallback = null;
        }

        static void fireFirstCallbackAgain(String id) {
            Consumer<String> cb = firstCallback;
            if (cb != null) {
                cb.accept(id);
            }
        }

        static void reset() {
            CTOR_SEQ.set(0);
            firstEntered = null;
            releaseFirst = null;
            firstCallback = null;
        }
    }

    /**
     * Sequential launcher returning T1, T2, ... and recording deletions for R1 testing.
     */
    public static final class StaticSequenceLauncher extends SandboxLauncher {
        static final List<String> DELETED_IDS = new CopyOnWriteArrayList<>();
        private static final AtomicInteger SEQ = new AtomicInteger();

        static void reset() {
            SEQ.set(0);
            DELETED_IDS.clear();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox(BASE_URL, "T" + SEQ.incrementAndGet()));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            DELETED_IDS.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Sequential launcher returning LIVE-1, LIVE-2, ... with controllable one-shot delete failure for R2 testing.
     */
    public static final class R2LiveLauncher extends SandboxLauncher {
        static final List<String> DELETED_IDS = new CopyOnWriteArrayList<>();
        private static final AtomicInteger SEQ = new AtomicInteger();
        private static final AtomicBoolean FAIL_NEXT_DELETE = new AtomicBoolean(false);
        private static volatile Runnable onDeleteFailure;

        static void armFailNextDelete(Runnable beforeFailure) {
            onDeleteFailure = beforeFailure;
            FAIL_NEXT_DELETE.set(true);
        }

        static CompletableFuture<Void> recordAndDelete(String sandboxId) {
            DELETED_IDS.add(sandboxId);
            if (FAIL_NEXT_DELETE.compareAndSet(true, false)) {
                Runnable hook = onDeleteFailure;
                onDeleteFailure = null;
                if (hook != null) {
                    hook.run();
                }
                return CompletableFuture.failedFuture(new IOException("simulated delete failure: " + sandboxId));
            }
            return CompletableFuture.completedFuture(null);
        }

        static void reset() {
            SEQ.set(0);
            DELETED_IDS.clear();
            FAIL_NEXT_DELETE.set(false);
            onDeleteFailure = null;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox(BASE_URL, "LIVE-" + SEQ.incrementAndGet()));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            return recordAndDelete(sandboxId);
        }
    }

    /**
     * Custom lifecycle provider capturing {@code SANDBOX_ID_CALLBACK_PARAM} and supporting held requests for R2.
     */
    public static final class R2CallbackSyncProvider implements SandboxLifecycleProvider {
        static final List<Consumer<String>> SAVED_CALLBACKS = new CopyOnWriteArrayList<>();
        private static volatile CountDownLatch holdEntered;
        private static volatile CountDownLatch releaseHold;

        private final String sandboxId;
        private final String baseUrl;

        @SuppressWarnings("unchecked")
        public R2CallbackSyncProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.sandboxId = endpoint.sandboxId();
            this.baseUrl = endpoint.baseUrl();
            Object rawCallback = config.getParams().get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM);
            if (rawCallback instanceof Consumer<?> consumer) {
                SAVED_CALLBACKS.add((Consumer<String>) consumer);
            }
        }

        static void armHold(CountDownLatch entered, CountDownLatch release) {
            holdEntered = entered;
            releaseHold = release;
        }

        static void reset() {
            SAVED_CALLBACKS.clear();
            holdEntered = null;
            releaseHold = null;
        }

        public CompletableFuture<String> executeCmd(String command) {
            if ("hold-old".equals(command)) {
                CountDownLatch e = holdEntered;
                CountDownLatch r = releaseHold;
                return CompletableFuture.supplyAsync(() -> {
                    awaitGate(e, r);
                    return sandboxId;
                });
            }
            return CompletableFuture.completedFuture(sandboxId);
        }

        @Override
        public String getSandboxId() {
            return sandboxId;
        }

        @Override
        public String getSandboxBaseUrl() {
            return baseUrl;
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String id) {
            return R2LiveLauncher.recordAndDelete(id);
        }

        @Override
        public CompletableFuture<SandboxInfo> describeSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> startSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> stopSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.STOPPED));
        }

        @Override
        public CompletableFuture<SandboxInfo> restartSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }
    }

    /**
     * Custom lifecycle provider installed alongside JiuwenBox shell to assert creator delete affinity (R4).
     */
    public static final class R4TrackingCustomFsProvider implements SandboxLifecycleProvider {
        static final List<String> DELETE_TARGETS = new CopyOnWriteArrayList<>();
        private final String baseUrl;

        public R4TrackingCustomFsProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.baseUrl = endpoint.baseUrl();
        }

        static void reset() {
            DELETE_TARGETS.clear();
        }

        @Override
        public String getSandboxId() {
            return null;
        }

        @Override
        public String getSandboxBaseUrl() {
            return baseUrl;
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            DELETE_TARGETS.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxInfo> describeSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> startSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> stopSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.STOPPED));
        }

        @Override
        public CompletableFuture<SandboxInfo> restartSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }
    }

    /** Managed provider that captures P before blocking stale-delete cleanup, then publishes Q. */
    public static final class C2ManagedProvider implements SandboxLifecycleProvider {
        private static volatile CountDownLatch configuredGetterEntered;
        private static volatile CountDownLatch configuredReleaseGetter;
        private static volatile CountDownLatch activeGetterEntered;
        private static volatile CountDownLatch activeReleaseGetter;
        static final List<String> DELETE_EVENTS = new CopyOnWriteArrayList<>();

        private final String baseUrl;
        private final SandboxLifecycleProvider.ProviderGenerationContext context;
        private volatile String sandboxId;
        private volatile String sandboxIdAfterNextGet;
        final List<String> deletedIds = new CopyOnWriteArrayList<>();
        final List<String> successfulDeletes = new CopyOnWriteArrayList<>();
        final List<String> failedDeletes = new CopyOnWriteArrayList<>();
        final Set<String> failDeleteOnce = ConcurrentHashMap.newKeySet();
        final List<String> stoppedIds = new CopyOnWriteArrayList<>();
        final Set<String> failStopOnce = ConcurrentHashMap.newKeySet();
        final List<String> evictionCleanupIds = new CopyOnWriteArrayList<>();
        private volatile CompletableFuture<Void> nextDeleteFuture;
        private volatile RuntimeException nextDeleteException;
        private volatile boolean shouldReturnNullOnNextDelete;
        private volatile CountDownLatch nextDeleteOutcomeEntered;
        private volatile CountDownLatch nextDeleteOutcomeRelease;

        public C2ManagedProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.baseUrl = endpoint.baseUrl();
            this.sandboxId = endpoint.sandboxId();
            this.context = (SandboxLifecycleProvider.ProviderGenerationContext)
                    config.getParams().get(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM);
        }

        static void gateGetterAfterDelete(CountDownLatch entered, CountDownLatch release) {
            configuredGetterEntered = entered;
            configuredReleaseGetter = release;
        }

        static void gateNextGetSandboxId(CountDownLatch entered, CountDownLatch release) {
            activeGetterEntered = entered;
            activeReleaseGetter = release;
        }

        static void reset() {
            configuredGetterEntered = null;
            configuredReleaseGetter = null;
            activeGetterEntered = null;
            activeReleaseGetter = null;
            DELETE_EVENTS.clear();
        }

        void changeIdAfterNextGet(String replacementId) {
            sandboxIdAfterNextGet = replacementId;
        }

        void setSandboxId(String replacementId) {
            sandboxId = replacementId;
            sandboxIdAfterNextGet = null;
        }

        void setNextDeleteFuture(CompletableFuture<Void> deletion) {
            nextDeleteFuture = deletion;
        }

        void throwOnNextDelete(RuntimeException failure) {
            nextDeleteException = failure;
        }

        void returnNullOnNextDelete() {
            shouldReturnNullOnNextDelete = true;
        }

        void gateNextDeleteOutcome(CountDownLatch entered, CountDownLatch release) {
            nextDeleteOutcomeEntered = entered;
            nextDeleteOutcomeRelease = release;
        }

        SandboxLifecycleProvider.PublishOutcome publishReplacement(String replacementId) {
            return publishReplacement(replacementId, false);
        }

        SandboxLifecycleProvider.PublishOutcome publishDynamicReplacement(String replacementId) {
            return publishReplacement(replacementId, true);
        }

        private SandboxLifecycleProvider.PublishOutcome publishReplacement(
                String replacementId, boolean isNewlyCreatedDynamic) {
            return context.coordinator().publish(context, replacementId, isNewlyCreatedDynamic, () -> {
                sandboxId = replacementId;
                context.coordinator().registerEvictionCleanup(
                        context, () -> evictionCleanupIds.add(replacementId));
            });
        }

        public CompletableFuture<String> executeCmd(String command) {
            return CompletableFuture.completedFuture(sandboxId);
        }

        @Override
        public String getSandboxId() {
            String capturedId = sandboxId;
            CountDownLatch entered = activeGetterEntered;
            if (entered != null) {
                CountDownLatch release = activeReleaseGetter;
                activeGetterEntered = null;
                activeReleaseGetter = null;
                awaitGate(entered, release);
            }
            String replacementId = sandboxIdAfterNextGet;
            if (replacementId != null) {
                sandboxIdAfterNextGet = null;
                sandboxId = replacementId;
            }
            return capturedId;
        }

        @Override
        public String getSandboxBaseUrl() {
            return baseUrl;
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            deletedIds.add(sandboxId);
            DELETE_EVENTS.add(sandboxId);
            activeGetterEntered = configuredGetterEntered;
            activeReleaseGetter = configuredReleaseGetter;
            configuredGetterEntered = null;
            configuredReleaseGetter = null;
            CountDownLatch outcomeEntered = nextDeleteOutcomeEntered;
            CountDownLatch outcomeRelease = nextDeleteOutcomeRelease;
            nextDeleteOutcomeEntered = null;
            nextDeleteOutcomeRelease = null;
            if (outcomeEntered != null) {
                awaitGate(outcomeEntered, outcomeRelease);
            }
            RuntimeException synchronousFailure = nextDeleteException;
            nextDeleteException = null;
            if (synchronousFailure != null) {
                throw synchronousFailure;
            }
            if (shouldReturnNullOnNextDelete) {
                shouldReturnNullOnNextDelete = false;
                return null;
            }
            CompletableFuture<Void> controlledDeletion = nextDeleteFuture;
            nextDeleteFuture = null;
            if (controlledDeletion != null) {
                return controlledDeletion.whenComplete((unused, error) -> {
                    if (error == null) {
                        successfulDeletes.add(sandboxId);
                    } else {
                        failedDeletes.add(sandboxId);
                    }
                });
            }
            if (failDeleteOnce.remove(sandboxId)) {
                failedDeletes.add(sandboxId);
                return CompletableFuture.failedFuture(new IllegalStateException("simulated delete failure"));
            }
            successfulDeletes.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxInfo> describeSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> startSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }

        @Override
        public CompletableFuture<SandboxInfo> stopSandbox(String sandboxId) {
            stoppedIds.add(sandboxId);
            if (failStopOnce.remove(sandboxId)) {
                return CompletableFuture.failedFuture(new IOException("simulated stop failure"));
            }
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.STOPPED));
        }

        @Override
        public CompletableFuture<SandboxInfo> restartSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(lifecycleInfo(sandboxId, SandboxPhase.READY));
        }
    }

    /** Legacy provider whose constructor reports its ID through the callback before installation. */
    public static final class C6LegacyConstructorProvider {
        static final List<C6LegacyConstructorProvider> INSTANCES = new CopyOnWriteArrayList<>();
        private static final List<Consumer<String>> CALLBACKS = new CopyOnWriteArrayList<>();

        @SuppressWarnings("unchecked")
        public C6LegacyConstructorProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            INSTANCES.add(this);
            Object rawCallback = config.getParams().get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM);
            Consumer<String> callback = rawCallback instanceof Consumer<?> ? (Consumer<String>) rawCallback : null;
            if (callback != null) {
                CALLBACKS.add(callback);
                callback.accept("c6-legacy-" + INSTANCES.size());
            }
        }

        static void fireCallback(int index, String sandboxId) {
            CALLBACKS.get(index).accept(sandboxId);
        }

        static void reset() {
            INSTANCES.clear();
            CALLBACKS.clear();
        }
    }

    /**
     * Custom provider calling {@code ManagedSandboxCoordinator#publish} during construction for R6 testing.
     */
    public static final class R6ManagedCtorPublishProvider {
        static final AtomicReference<R6ManagedCtorPublishProvider> FIRST_INSTANCE = new AtomicReference<>();
        static final AtomicReference<SandboxLifecycleProvider.PublishOutcome> FIRST_CTOR_OUTCOME =
                new AtomicReference<>();
        static final AtomicReference<SandboxLifecycleProvider.PublishOutcome> SECOND_CTOR_OUTCOME =
                new AtomicReference<>();
        static final List<String> COMMITTED_IDS = new CopyOnWriteArrayList<>();
        private static final AtomicInteger CTOR_SEQ = new AtomicInteger();
        private static volatile CountDownLatch firstEntered;
        private static volatile CountDownLatch releaseFirst;

        private final SandboxLifecycleProvider.ProviderGenerationContext ctx;

        public R6ManagedCtorPublishProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.ctx = (SandboxLifecycleProvider.ProviderGenerationContext)
                    config.getParams().get(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM);
            int seq = CTOR_SEQ.incrementAndGet();
            if (seq == 1) {
                FIRST_INSTANCE.set(this);
                awaitGate(firstEntered, releaseFirst);
                FIRST_CTOR_OUTCOME.set(publishAfterInstall("C1-ctor"));
            } else {
                SECOND_CTOR_OUTCOME.set(publishAfterInstall("C2-ctor"));
            }
        }

        static void configure(CountDownLatch entered, CountDownLatch release) {
            reset();
            firstEntered = entered;
            releaseFirst = release;
        }

        static void reset() {
            CTOR_SEQ.set(0);
            FIRST_INSTANCE.set(null);
            FIRST_CTOR_OUTCOME.set(null);
            SECOND_CTOR_OUTCOME.set(null);
            COMMITTED_IDS.clear();
            firstEntered = null;
            releaseFirst = null;
        }

        SandboxLifecycleProvider.PublishOutcome publishAfterInstall(String id) {
            return ctx.coordinator().publish(ctx, id, () -> COMMITTED_IDS.add(id));
        }
    }
}

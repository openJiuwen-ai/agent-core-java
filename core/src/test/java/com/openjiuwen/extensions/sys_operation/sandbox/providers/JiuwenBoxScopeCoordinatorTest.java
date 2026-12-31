/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.JiuwenBoxScopeCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Deterministic latch-gated concurrency and ownership tests for {@link JiuwenBoxScopeCoordinator}
 * and {@link JiuwenBoxProviderSupport}. Covers SC-01..SC-09, SC-28 (single-flight), and SC-29 (direct/O-History).
 */
class JiuwenBoxScopeCoordinatorTest {

    private static final String BASE_URL = "http://coord-test.mock:8321";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final JiuwenBoxScopeCoordinator coordinator = new JiuwenBoxScopeCoordinator();
    private final ExecutorService executor = new ThreadPoolExecutor(
            12, 12, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64),
            runnable -> {
                Thread thread = new Thread(runnable, "jiuwenbox-scope-coord-test");
                thread.setDaemon(true);
                return thread;
            });

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void sc01DirectColdCreateAndRecreateRunTrulyInParallelAcrossIndependentScopes() throws Exception {
        CountDownLatch firstPostArrived = new CountDownLatch(1);
        CountDownLatch secondPostArrived = new CountDownLatch(1);
        CountDownLatch releaseFirstPost = new CountDownLatch(1);
        AtomicInteger activeCreates = new AtomicInteger();
        AtomicInteger maxActiveCreates = new AtomicInteger();
        AtomicInteger seq = new AtomicInteger();

        HttpClient httpClient = mockHttp(request -> {
            String path = request.uri().getPath();
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                int active = activeCreates.incrementAndGet();
                maxActiveCreates.accumulateAndGet(active, Math::max);
                int id = seq.incrementAndGet();
                try {
                    if (id == 1) {
                        firstPostArrived.countDown();
                        assertTrue(releaseFirstPost.await(5, TimeUnit.SECONDS));
                    } else if (id == 2) {
                        secondPostArrived.countDown();
                    }
                } finally {
                    activeCreates.decrementAndGet();
                }
                return mockResp(201, "{\"id\":\"sb-" + id + "\"}");
            }
            return mockResp(200, "{\"stdout\":\"ok\",\"stderr\":\"\",\"exit_code\":0}");
        });

        JiuwenBoxProviderSupport.ProviderState stateA = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("scope-A", httpClient, Map.of(), Map.of()));
        JiuwenBoxProviderSupport.ProviderState stateB = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("scope-B", httpClient, Map.of(), Map.of()));

        Future<String> futA = executor.submit(stateA::getSandboxId);
        assertTrue(firstPostArrived.await(5, TimeUnit.SECONDS));

        Future<String> futB = executor.submit(stateB::getSandboxId);
        assertTrue(secondPostArrived.await(5, TimeUnit.SECONDS), "Scope B POST must arrive while A is blocked");
        releaseFirstPost.countDown();

        String idA = futA.get(5, TimeUnit.SECONDS);
        String idB = futB.get(5, TimeUnit.SECONDS);
        assertNotEquals(idA, idB);
        assertTrue(maxActiveCreates.get() >= 2, "Expected overlapping POSTs, got " + maxActiveCreates.get());

        // Also verify parallel 404 recreate across independent scopes
        CountDownLatch recreateFirstArrived = new CountDownLatch(1);
        CountDownLatch recreateSecondArrived = new CountDownLatch(1);
        CountDownLatch releaseRecreateFirst = new CountDownLatch(1);
        AtomicInteger recreateActive = new AtomicInteger();
        AtomicInteger maxRecreateActive = new AtomicInteger();
        AtomicInteger recreateSeq = new AtomicInteger();
        HttpClient recreateHttp = mockHttp(request -> {
            String path = request.uri().getPath();
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                int active = recreateActive.incrementAndGet();
                maxRecreateActive.accumulateAndGet(active, Math::max);
                int id = recreateSeq.incrementAndGet();
                try {
                    if (id == 1) {
                        recreateFirstArrived.countDown();
                        assertTrue(releaseRecreateFirst.await(5, TimeUnit.SECONDS));
                    } else if (id == 2) {
                        recreateSecondArrived.countDown();
                    }
                } finally {
                    recreateActive.decrementAndGet();
                }
                return mockResp(201, "{\"id\":\"recreated-" + id + "\"}");
            }
            return mockResp(204, "");
        });

        JiuwenBoxProviderSupport.ProviderState recA = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("rec-A", recreateHttp, Map.of(), Map.of()));
        JiuwenBoxProviderSupport.ProviderState recB = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("rec-B", recreateHttp, Map.of(), Map.of()));
        Future<String> recFutA = executor.submit(() -> recA.recreateSandboxAfterLoss("old-A"));
        assertTrue(recreateFirstArrived.await(5, TimeUnit.SECONDS));
        Future<String> recFutB = executor.submit(() -> recB.recreateSandboxAfterLoss("old-B"));
        assertTrue(recreateSecondArrived.await(5, TimeUnit.SECONDS));
        releaseRecreateFirst.countDown();

        assertNotEquals(recFutA.get(5, TimeUnit.SECONDS), recFutB.get(5, TimeUnit.SECONDS));
        assertTrue(maxRecreateActive.get() >= 2);
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void sc02BlockedUploadAndCallbackOnScopeADoNotBlockScopeB() throws Exception {
        Path preserveFile = tempDir.resolve("a.txt");
        Files.writeString(preserveFile, "hello", StandardCharsets.UTF_8);

        CountDownLatch uploadArrived = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        AtomicInteger seq = new AtomicInteger();

        HttpClient httpClient = mockHttp(request -> {
            String path = request.uri().getPath();
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                return mockResp(201, "{\"id\":\"sb-" + seq.incrementAndGet() + "\"}");
            }
            if ("POST".equals(request.method()) && path.endsWith("/upload")) {
                uploadArrived.countDown();
                assertTrue(releaseUpload.await(5, TimeUnit.SECONDS));
                return mockResp(200, "{\"ok\":true}");
            }
            return mockResp(200, "{}");
        });

        Consumer<String> blockingCallback = id -> {
            callbackEntered.countDown();
            try {
                assertTrue(releaseCallback.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };

        Map<String, Object> extraA = Map.of("preserve_files_upload", List.of(Map.of(
                "host_path", preserveFile.toString(),
                "sandbox_path", "/p/a.txt",
                "kind", "file")));
        Map<String, Object> paramsA = Map.of(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, blockingCallback);

        JiuwenBoxProviderSupport.ProviderState stateA = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("upload-A", httpClient, extraA, paramsA));
        JiuwenBoxProviderSupport.ProviderState stateB = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("upload-B", httpClient, Map.of(), Map.of()));
        JiuwenBoxProviderSupport.ProviderState stateC = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("upload-C", httpClient, Map.of(), Map.of()));

        Future<String> futA = executor.submit(stateA::getSandboxId);
        assertTrue(uploadArrived.await(5, TimeUnit.SECONDS));
        // Scope B succeeds while A is stuck in upload
        String idB = executor.submit(stateB::getSandboxId).get(5, TimeUnit.SECONDS);
        assertNotEquals("", idB);

        releaseUpload.countDown();
        assertTrue(callbackEntered.await(5, TimeUnit.SECONDS));
        // Scope C succeeds while A is stuck in user callback
        String idC = executor.submit(stateC::getSandboxId).get(5, TimeUnit.SECONDS);
        assertNotEquals(idB, idC);

        releaseCallback.countDown();
        assertNotEquals(idB, futA.get(5, TimeUnit.SECONDS));
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void sc03IdleTimeoutDeduplicatesSameConfigOrdersDifferentConfigsRunsParallelAcrossBackendsAndSurvivesErrors()
            throws Exception {
        CountDownLatch put1Arrived = new CountDownLatch(1);
        CountDownLatch releasePut1 = new CountDownLatch(1);
        AtomicInteger sameBackendPuts = new AtomicInteger();
        List<Integer> appliedOrder = Collections.synchronizedList(new ArrayList<>());

        JiuwenBoxProviderSupport.TimeoutConfig cfg60 = new JiuwenBoxProviderSupport.TimeoutConfig(60, 10);
        JiuwenBoxProviderSupport.TimeoutConfig cfg120 = new JiuwenBoxProviderSupport.TimeoutConfig(120, 20);

        // 2 concurrent callers with same config + 1 concurrent caller with different config
        Future<?> f1 = executor.submit(() -> coordinator.ensureServerIdleTimeout(BASE_URL + "/", cfg60, () -> {
            sameBackendPuts.incrementAndGet();
            put1Arrived.countDown();
            assertTrue(releasePut1.await(5, TimeUnit.SECONDS));
            appliedOrder.add(60);
        }));
        assertTrue(put1Arrived.await(5, TimeUnit.SECONDS));

        Future<?> f2 = executor.submit(() -> coordinator.ensureServerIdleTimeout(BASE_URL, cfg60, () -> {
            sameBackendPuts.incrementAndGet();
            appliedOrder.add(60);
        }));
        Future<?> f3 = executor.submit(() -> coordinator.ensureServerIdleTimeout(BASE_URL, cfg120, () -> {
            sameBackendPuts.incrementAndGet();
            appliedOrder.add(120);
        }));

        // Different backend runs in parallel without waiting for BASE_URL
        CountDownLatch otherBackendDone = new CountDownLatch(1);
        coordinator.ensureServerIdleTimeout("http://other-backend.mock:8321", cfg60, otherBackendDone::countDown);
        assertTrue(otherBackendDone.await(5, TimeUnit.SECONDS));

        // Wait deterministically until both f2 (same config) and f3 (different config) join BASE_URL's in-flight slot.
        awaitTimeoutSlotRefCount(BASE_URL, 3);

        releasePut1.countDown();
        f1.get(5, TimeUnit.SECONDS);
        f2.get(5, TimeUnit.SECONDS);
        f3.get(5, TimeUnit.SECONDS);

        assertEquals(2, sameBackendPuts.get(), "Same config must dedup; different config must run once in order");
        assertEquals(List.of(60, 120), appliedOrder);
        assertEquals(0, coordinator.activeTimeoutInFlightCount());

        // PUT failure must NOT cache failed config and must NOT block subsequent POST
        AtomicInteger failedUrlCalls = new AtomicInteger();
        coordinator.ensureServerIdleTimeout("http://flaky-timeout.mock:8321", cfg60, () -> {
            failedUrlCalls.incrementAndGet();
            throw new IOException("timeout endpoint down");
        });
        coordinator.ensureServerIdleTimeout("http://flaky-timeout.mock:8321", cfg60, failedUrlCalls::incrementAndGet);
        assertEquals(2, failedUrlCalls.get(), "Failed PUT must not be cached");
        assertFalse(coordinator.hasTimeoutInFlight("http://flaky-timeout.mock:8321"));
    }

    @Test
    void sc04ConcurrentGetClientOnSameProviderStateReturnsSingleInstance() throws Exception {
        JiuwenBoxProviderSupport.ProviderState state = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, "sb-fixed"),
                config("client-dcl", mockHttp(req -> mockResp(200, "{}")), Map.of(), Map.of()));

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        Set<JiuwenBoxProviderSupport.JiuwenBoxClient> seen = ConcurrentHashMap.newKeySet();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                try {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                seen.add(state.getClient());
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        for (Future<?> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, seen.size());
    }

    @Test
    void sc05SameScopeSingleFlightAndStreamingReadinessGateWaitForPreserveFileUpload() throws Exception {
        Path preserveFile = tempDir.resolve("ready.txt");
        Files.writeString(preserveFile, "data", StandardCharsets.UTF_8);

        CountDownLatch uploadArrived = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        AtomicInteger postCount = new AtomicInteger();
        AtomicInteger execCountBeforeUploadFinished = new AtomicInteger();
        AtomicBoolean uploadFinished = new AtomicBoolean();

        HttpClient httpClient = mockHttp(request -> {
            String path = request.uri().getPath();
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                return mockResp(201, "{\"id\":\"sb-shared-" + postCount.incrementAndGet() + "\"}");
            }
            if ("POST".equals(request.method()) && path.endsWith("/upload")) {
                uploadArrived.countDown();
                assertTrue(releaseUpload.await(5, TimeUnit.SECONDS));
                uploadFinished.set(true);
                return mockResp(200, "{\"ok\":true}");
            }
            if ("POST".equals(request.method()) && path.endsWith("/exec")) {
                if (!uploadFinished.get()) {
                    execCountBeforeUploadFinished.incrementAndGet();
                }
                return mockResp(200, "{\"stdout\":\"ran\\n\",\"stderr\":\"\",\"exit_code\":0}");
            }
            return mockResp(200, "{}");
        });

        Map<String, Object> extra = Map.of("preserve_files_upload", List.of(Map.of(
                "host_path", preserveFile.toString(),
                "sandbox_path", "/p/ready.txt",
                "kind", "file")));
        SandboxGatewayConfig cfg = config("same-scope", httpClient, extra, Map.of());
        SandboxEndpoint ep = new SandboxEndpoint(BASE_URL, null);

        JiuwenBoxShellProvider shell = new JiuwenBoxShellProvider(ep, cfg);
        JiuwenBoxCodeProvider code = new JiuwenBoxCodeProvider(ep, cfg);

        CompletableFuture<?> shellFut = shell.executeCmd("echo 1", null, 30, null, null);
        assertTrue(uploadArrived.await(5, TimeUnit.SECONDS));

        // Concurrent code call and streaming shell call arrive while upload is in progress
        CompletableFuture<?> codeFut = code.executeCode("print(1)", "python", 30, null, null, null);
        Flow.Publisher<ExecuteCmdStreamResult> stream = shell.executeCmdStream("echo stream", null, 30, null, null);
        AtomicInteger streamItemsBeforeRelease = new AtomicInteger();
        CountDownLatch streamCompleted = new CountDownLatch(1);
        stream.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ExecuteCmdStreamResult item) {
                if (!uploadFinished.get()) {
                    streamItemsBeforeRelease.incrementAndGet();
                }
            }

            @Override
            public void onError(Throwable throwable) {
                streamCompleted.countDown();
            }

            @Override
            public void onComplete() {
                streamCompleted.countDown();
            }
        });

        assertEquals(0, execCountBeforeUploadFinished.get());
        assertEquals(0, streamItemsBeforeRelease.get());

        releaseUpload.countDown();
        shellFut.get(5, TimeUnit.SECONDS);
        codeFut.get(5, TimeUnit.SECONDS);
        assertTrue(streamCompleted.await(5, TimeUnit.SECONDS));

        assertEquals(1, postCount.get(), "Same scope must issue exactly one POST");
        assertEquals(0, execCountBeforeUploadFinished.get(), "No exec allowed before upload finishes");
        assertEquals(0, streamItemsBeforeRelease.get(), "No stream item allowed before upload finishes");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void sc06AndSc07ColdCreateCoalescesWith404RecreateAndBlocksStaleCacheRead() throws Exception {
        CountDownLatch recreatePostArrived = new CountDownLatch(1);
        CountDownLatch releaseRecreatePost = new CountDownLatch(1);
        AtomicInteger postCount = new AtomicInteger();
        List<String> deletedIds = Collections.synchronizedList(new ArrayList<>());

        HttpClient httpClient = mockHttp(request -> {
            String path = request.uri().getPath();
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                recreatePostArrived.countDown();
                assertTrue(releaseRecreatePost.await(5, TimeUnit.SECONDS));
                return mockResp(201, "{\"id\":\"sb-new-" + postCount.incrementAndGet() + "\"}");
            }
            if ("DELETE".equals(request.method())) {
                deletedIds.add(path.substring(path.lastIndexOf('/') + 1));
                return mockResp(204, "");
            }
            return mockResp(200, "{}");
        });

        SandboxGatewayConfig cfg = config("coalesce-404", httpClient, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState state1 =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);
        JiuwenBoxProviderSupport.ProviderState state2 =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);
        JiuwenBoxProviderSupport.ProviderState coldCaller =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);

        // Pre-populate stale ID in cache (simulating stale cache before recreate completes)
        coordinator.putDirectSandboxId(state1.sharedScopeKey(), "stale-A");

        Future<String> recreate1 = executor.submit(() -> state1.recreateSandboxAfterLoss("stale-A"));
        assertTrue(recreatePostArrived.await(5, TimeUnit.SECONDS));

        // Concurrent second 404 recreate + cold caller MUST wait on the in-flight slot instead of reading stale-A
        Future<String> recreate2 = executor.submit(() -> state2.recreateSandboxAfterLoss("stale-A"));
        Future<String> cold = executor.submit(coldCaller::getSandboxId);
        awaitSlotRefCount(state1.sharedScopeKey(), 3);

        assertFalse(cold.isDone(), "SC-07: cold caller must wait on in-flight recreate, not read stale-A");
        releaseRecreatePost.countDown();

        String id1 = recreate1.get(5, TimeUnit.SECONDS);
        String id2 = recreate2.get(5, TimeUnit.SECONDS);
        String idCold = cold.get(5, TimeUnit.SECONDS);

        assertEquals("sb-new-1", id1);
        assertEquals("sb-new-1", id2);
        assertEquals("sb-new-1", idCold);
        assertEquals(1, postCount.get(), "SC-06: concurrent 404 recreates + cold create must issue 1 POST");
        assertEquals(List.of("stale-A"), deletedIds, "Must delete only stale-A, never sb-new-1");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void c4DirectCreationBoundariesDoNotShareKeysOrFlights() throws Exception {
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch releaseCreate = new CountDownLatch(1);
        List<String> createTargets = new CopyOnWriteArrayList<>();
        List<String> createBodies = new CopyOnWriteArrayList<>();
        List<String> execIds = new CopyOnWriteArrayList<>();
        List<String> deletedIds = new CopyOnWriteArrayList<>();
        List<String> httpEvents = new CopyOnWriteArrayList<>();

        HttpClient httpClient = mockHttp(request -> {
            String path = request.uri().getPath();
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                String requestBody = readBody(request);
                JsonNode target = JSON.readTree(requestBody).get("sandbox_id");
                createTargets.add(target == null || target.isNull() ? "<absent>" : target.asText());
                createBodies.add(requestBody);
                httpEvents.add("POST_CREATE body=" + requestBody);
                createEntered.countDown();
                assertTrue(releaseCreate.await(5, TimeUnit.SECONDS));
                return mockResp(201, "{\"id\":\"dynamic-D\"}");
            }
            String resourcePath = path.substring("/api/v1/sandboxes/".length());
            String sandboxId = resourcePath.split("/")[0];
            if ("POST".equals(request.method()) && path.endsWith("/exec")) {
                execIds.add(sandboxId);
                httpEvents.add("POST_EXEC id=" + sandboxId);
                return mockResp(200, "{\"stdout\":\"ok\",\"stderr\":\"\",\"exit_code\":0}");
            }
            if ("DELETE".equals(request.method())) {
                deletedIds.add(sandboxId);
                httpEvents.add("DELETE id=" + sandboxId);
                return mockResp(204, "");
            }
            httpEvents.add(request.method() + " path=" + path);
            return mockResp(200, "{}");
        });

        SandboxGatewayConfig dynamicConfig = config("c4-separated", httpClient, Map.of(), Map.of());
        SandboxGatewayConfig pinnedConfig =
                config("c4-separated", httpClient, Map.of("sandbox_id", "pin-P"), Map.of());
        JiuwenBoxProviderSupport.ProviderState dynamicState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), dynamicConfig);
        JiuwenBoxProviderSupport.ProviderState pinnedState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), pinnedConfig);
        String dynamicKey = dynamicState.sharedScopeKey();
        String pinnedKey = pinnedState.sharedScopeKey();
        coordinator.putDirectSandboxId(dynamicKey, "stale-A");
        coordinator.putDirectSandboxId(pinnedKey, "stale-A");

        Future<String> dynamicRecreate = executor.submit(() -> dynamicState.recreateSandboxAfterLoss("stale-A"));
        assertTrue(createEntered.await(5, TimeUnit.SECONDS));
        Future<String> pinnedRecreate = executor.submit(() -> pinnedState.recreateSandboxAfterLoss("stale-A"));
        final boolean pinnedCompletedBeforeRelease;
        final boolean sharedFlightObserved;
        try {
            awaitCompletionOrSlotRefCount(pinnedRecreate, dynamicKey, 2);
            pinnedCompletedBeforeRelease = pinnedRecreate.isDone();
            sharedFlightObserved = !pinnedCompletedBeforeRelease
                    && coordinator.slotRefCount(dynamicKey) >= 2;
        } finally {
            releaseCreate.countDown();
        }

        String dynamicResult = dynamicRecreate.get(5, TimeUnit.SECONDS);
        String pinnedResult = pinnedRecreate.get(5, TimeUnit.SECONDS);
        pinnedState.executeWithSandboxRetry(id -> pinnedState.getClient().exec(
                id, List.of("echo", "pinned"), null, 30, null, null));
        dynamicState.executeWithSandboxRetry(id -> dynamicState.getClient().exec(
                id, List.of("echo", "dynamic"), null, 30, null, null));

        System.out.print("C4-EVIDENCE-BEGIN\n"
                + "dynamic_key=" + dynamicKey + "\n"
                + "pinned_key=" + pinnedKey + "\n"
                + "pinned_completed_before_dynamic_release=" + pinnedCompletedBeforeRelease + "\n"
                + "shared_flight_observed=" + sharedFlightObserved + "\n"
                + "dynamic_recreate_result=" + dynamicResult + "\n"
                + "pinned_recreate_result=" + pinnedResult + "\n"
                + "create_targets=" + createTargets + "\n"
                + "create_bodies=" + createBodies + "\n"
                + "exec_ids=" + execIds + "\n"
                + "delete_ids=" + deletedIds + "\n"
                + "http_events=" + httpEvents + "\n"
                + "C4-EVIDENCE-END\n");

        /*
         * TC-REUSE-004b keeps same-domain single-flight/anti-overwrite coverage in:
         * - sc05SameScopeSingleFlightAndStreamingReadinessGateWaitForPreserveFileUpload.
         * - SandboxGatewayConcurrencyRaceTest:
         *   concurrentProviderMissConvergesToSingleInstanceAndCoalescesSameKeyColdCreate.
         *   releasedOldGenerationSlowPostIsRejectedCompensatedAndNeverBlocksNewGeneration.
         */
        assertAll(
                () -> assertNotEquals(dynamicKey, pinnedKey,
                        "Launcher-pinned and dynamic direct creation identities need independent keys"),
                () -> assertTrue(pinnedCompletedBeforeRelease,
                        "The pinned recreation must finish without joining the blocked dynamic flight"),
                () -> assertFalse(sharedFlightObserved,
                        "The pinned recreation must not join the dynamic active flight"),
                () -> assertEquals("dynamic-D", dynamicResult),
                () -> assertEquals("pin-P", pinnedResult),
                () -> assertEquals("dynamic-D", coordinator.getDirectSandboxId(dynamicKey)),
                () -> assertEquals("pin-P", coordinator.getDirectSandboxId(pinnedKey)),
                () -> assertEquals(List.of("<absent>"), createTargets,
                        "Exactly one dynamic POST must carry no creation sandbox_id"),
                () -> assertEquals(1, createBodies.size()),
                () -> assertEquals(List.of("pin-P", "dynamic-D"), execIds),
                () -> assertFalse(deletedIds.contains("pin-P"),
                        "Dynamic recreation cleanup must never delete the launcher-pinned ID"),
                () -> assertEquals(0, coordinator.activeSlotCount()));
    }

    @Test
    void c4DirectPinRecreationKeepsPinPrecedenceWhenNoNewerSharedSandboxExists() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        HttpClient httpClient = mockHttp(request -> {
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(request.uri().getPath())) {
                posts.incrementAndGet();
                return mockResp(201, "{\"id\":\"unexpected-dynamic-id\"}");
            }
            return mockResp(204, "");
        });
        SandboxGatewayConfig pinnedConfig =
                config("c4-pin-precedence", httpClient, Map.of("sandbox_id", "pin-P"), Map.of());
        JiuwenBoxProviderSupport.ProviderState pinnedState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), pinnedConfig);
        String sharedKey = pinnedState.sharedScopeKey();
        coordinator.putDirectSandboxId(sharedKey, "stale-A");

        String recreated = pinnedState.recreateSandboxAfterLoss("stale-A");

        assertAll(
                () -> assertEquals("pin-P", recreated,
                        "An uncontended recreation must retain launcher-pin precedence over dynamic creation"),
                () -> assertEquals("pin-P", coordinator.getDirectSandboxId(sharedKey),
                        "With no active flight or newer B, the pin remains the shared published ID"),
                () -> assertEquals(0, posts.get(),
                        "Resolving an available launcher pin must not create a dynamic sandbox"),
                () -> assertEquals(0, coordinator.activeSlotCount()));
    }

    @Test
    void sc08LeaderFailureClearsSlotBeforeWakeupAndSingleWaiterTimeoutOrInterruptIsIsolated() throws Exception {
        // Part 1: Leader failure clears slot BEFORE waking waiters so immediate retry issues 1 fresh POST
        CountDownLatch failPostArrived = new CountDownLatch(1);
        CountDownLatch releaseFailPost = new CountDownLatch(1);
        AtomicInteger attempt = new AtomicInteger();

        HttpClient flakyClient = mockHttp(request -> {
            int n = attempt.incrementAndGet();
            if (n == 1) {
                failPostArrived.countDown();
                assertTrue(releaseFailPost.await(5, TimeUnit.SECONDS));
                return mockResp(500, "{\"error\":\"boom\"}");
            }
            return mockResp(201, "{\"id\":\"sb-recovered-" + n + "\"}");
        });

        SandboxGatewayConfig cfg = config("fail-retry", flakyClient, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState leader =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);
        JiuwenBoxProviderSupport.ProviderState waiter =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);

        Future<String> leaderFut = executor.submit(leader::getSandboxId);
        assertTrue(failPostArrived.await(5, TimeUnit.SECONDS));
        Future<String> waiterRetryFut = executor.submit(() -> {
            assertThrows(Exception.class, waiter::getSandboxId);
            // Immediate retry right after waiter wakes up MUST NOT replay old exception
            return waiter.getSandboxId();
        });
        awaitSlotRefCount(leader.sharedScopeKey(), 2);

        releaseFailPost.countDown();
        assertThrows(Exception.class, () -> leaderFut.get(5, TimeUnit.SECONDS));
        assertEquals("sb-recovered-2", waiterRetryFut.get(5, TimeUnit.SECONDS));
        assertEquals(2, attempt.get());

        // Part 2: 1 Leader + 2 Waiters -> 1 waiter hits bounded wait timeout, Leader and Waiter 2 still succeed
        CountDownLatch slowPostArrived = new CountDownLatch(1);
        CountDownLatch releaseSlowPost = new CountDownLatch(1);
        AtomicInteger slowPosts = new AtomicInteger();
        HttpClient slowClient = mockHttp(request -> {
            slowPostArrived.countDown();
            assertTrue(releaseSlowPost.await(5, TimeUnit.SECONDS));
            return mockResp(201, "{\"id\":\"sb-slow-" + slowPosts.incrementAndGet() + "\"}");
        });

        SandboxGatewayConfig normalCfg = config("waiter-iso", slowClient, Map.of(), Map.of());
        SandboxGatewayConfig shortBudgetCfg = config("waiter-iso", slowClient, Map.of(),
                Map.of(JiuwenBoxProviderSupport.WAIT_BUDGET_MILLIS_PARAM, 50L));

        JiuwenBoxProviderSupport.ProviderState pLeader =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), normalCfg);
        JiuwenBoxProviderSupport.ProviderState pTimeoutWaiter =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), shortBudgetCfg);
        JiuwenBoxProviderSupport.ProviderState pHealthyWaiter =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), normalCfg);

        Future<String> lFut = executor.submit(pLeader::getSandboxId);
        assertTrue(slowPostArrived.await(5, TimeUnit.SECONDS));
        Future<String> wHealthyFut = executor.submit(pHealthyWaiter::getSandboxId);
        awaitSlotRefCount(pLeader.sharedScopeKey(), 2);
        IOException timeoutEx = assertThrows(IOException.class, pTimeoutWaiter::getSandboxId);
        assertTrue(timeoutEx.getMessage().contains("Timed out waiting"));

        releaseSlowPost.countDown();
        assertEquals("sb-slow-1", lFut.get(5, TimeUnit.SECONDS));
        assertEquals("sb-slow-1", wHealthyFut.get(5, TimeUnit.SECONDS));
        assertEquals(1, slowPosts.get(), "Timed-out waiter must NOT cancel shared creation or clear slot");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void sc09PostWakeupReverificationDetectsDeletedCacheInWindowC6() throws Exception {
        CountDownLatch leaderPublished = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicInteger creates = new AtomicInteger();
        String flightKey = "c6-scope";

        Future<String> leader = executor.submit(() -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        flightKey,
                        null,
                        null,
                        5_000L,
                        null,
                        () -> coordinator.getDirectSandboxId(flightKey),
                        () -> {
                            assertTrue(releaseLeader.await(5, TimeUnit.SECONDS));
                            return new JiuwenBoxScopeCoordinator.CreateCandidate(
                                    "sb-" + creates.incrementAndGet(), true);
                        },
                        candidate -> {
                            coordinator.putDirectSandboxId(flightKey, candidate.sandboxId());
                            // Simulate [C6] delete occurring immediately after publish before waiter resumes
                            if ("sb-1".equals(candidate.sandboxId())) {
                                coordinator.invalidateDirectCacheIfMatch(flightKey, "sb-1");
                                leaderPublished.countDown();
                            }
                            return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                        },
                        null,
                        null)));

        // Wait until leader owns the slot, launch waiter, and confirm waiter genuinely entered slot before releasing
        awaitSlotRefCount(flightKey, 1);

        Future<String> waiter = executor.submit(() -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        flightKey,
                        null,
                        null,
                        5_000L,
                        null,
                        () -> coordinator.getDirectSandboxId(flightKey),
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate("sb-" + creates.incrementAndGet(), true),
                        candidate -> {
                            coordinator.putDirectSandboxId(flightKey, candidate.sandboxId());
                            return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                        },
                        null,
                        null)));

        awaitSlotRefCount(flightKey, 2);
        releaseLeader.countDown();

        assertTrue(leaderPublished.await(5, TimeUnit.SECONDS));
        assertEquals("sb-1", leader.get(5, TimeUnit.SECONDS));
        assertEquals("sb-2", waiter.get(5, TimeUnit.SECONDS),
                "Waiter must re-verify cache after wakeup and recreate when sb-1 was deleted in [C6]");
        assertEquals(2, creates.get());
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void b2EnvironmentReaderIsIsolatedPerProviderForPinsAndRecreateRetries() throws Exception {
        CyclicBarrier readers = new CyclicBarrier(2);
        List<String> readerACalls = new CopyOnWriteArrayList<>();
        List<String> readerBCalls = new CopyOnWriteArrayList<>();
        Function<String, String> readerA = name -> {
            readerACalls.add(name);
            awaitReaderBarrier(readers);
            return switch (name) {
                case "JIUWENBOX_SANDBOX_ID" -> "env-A";
                case "JIUWENBOX_SANDBOX_RECREATE_RETRIES" -> "7";
                default -> null;
            };
        };
        Function<String, String> readerB = name -> {
            readerBCalls.add(name);
            awaitReaderBarrier(readers);
            return "JIUWENBOX_SANDBOX_RECREATE_RETRIES".equals(name) ? "1" : null;
        };
        HttpClient http = mockHttp(request -> mockResp(204, ""));
        SandboxGatewayConfig configA = config("b2-instance-A", http, Map.of(),
                Map.of(JiuwenBoxProviderSupport.ENV_READER_PARAM, readerA));
        SandboxGatewayConfig configB = config("b2-instance-B", http, Map.of(),
                Map.of(JiuwenBoxProviderSupport.ENV_READER_PARAM, readerB));
        JiuwenBoxProviderSupport.ProviderState stateA = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, "endpoint-A"), configA);
        JiuwenBoxProviderSupport.ProviderState stateB = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, "endpoint-B"), configB);

        Future<String> pinA = executor.submit(stateA::getSandboxId);
        Future<String> pinB = executor.submit(stateB::getSandboxId);
        String resolvedA = pinA.get(5, TimeUnit.SECONDS);
        String resolvedB = pinB.get(5, TimeUnit.SECONDS);
        Future<Integer> retriesA = executor.submit(() -> resolveRecreateRetries(stateA));
        Future<Integer> retriesB = executor.submit(() -> resolveRecreateRetries(stateB));
        int resolvedRetriesA = retriesA.get(5, TimeUnit.SECONDS);
        int resolvedRetriesB = retriesB.get(5, TimeUnit.SECONDS);

        List<String> expectedCalls = List.of("JIUWENBOX_SANDBOX_ID", "JIUWENBOX_SANDBOX_RECREATE_RETRIES");
        assertAll(
                () -> assertEquals("env-A", resolvedA),
                () -> assertEquals("endpoint-B", resolvedB,
                        "Instance B must observe no environment pin and retain its configured endpoint"),
                () -> assertEquals(7, resolvedRetriesA),
                () -> assertEquals(1, resolvedRetriesB),
                () -> assertEquals(expectedCalls, readerACalls,
                        "Instance A must use only its own reader for pin and retries"),
                () -> assertEquals(expectedCalls, readerBCalls,
                        "Instance B must use only its own reader for pin and retries"));
    }

    @Test
    void b2UninjectedProviderUsesSystemEnvironmentForRecreateRetries() throws Exception {
        HttpClient http = mockHttp(request -> mockResp(204, ""));
        JiuwenBoxProviderSupport.ProviderState state = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, "endpoint-default"),
                config("b2-default-reader", http, Map.of(), Map.of()));
        String raw = System.getenv("JIUWENBOX_SANDBOX_RECREATE_RETRIES");
        int expected = 3;
        if (raw != null && !raw.isBlank()) {
            try {
                expected = Math.max(Integer.parseInt(raw), 0);
            } catch (NumberFormatException ignored) {
                expected = 3;
            }
        }

        assertEquals(expected, resolveRecreateRetries(state));
    }

    @Test
    void sc29DirectPinPrecedenceCacheBoundaryConditionalDeleteAndManagedHistory() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        HttpClient httpClient = mockHttp(request -> {
            request.headers().firstValue("X-Test-Auth").ifPresent(lastAuthHeader::set);
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(request.uri().getPath())) {
                return mockResp(201, "{\"id\":\"dyn-" + posts.incrementAndGet() + "\"}");
            }
            return mockResp(204, "");
        });

        // 1. Direct dual-source conflict: explicit endpoint=A vs launcher=B (no env) -> baseline order uses A, 0 POST
        SandboxGatewayConfig cfgPinB = config("pin-dual", httpClient, Map.of("sandbox_id", "launcher-B"), Map.of());
        JiuwenBoxProviderSupport.ProviderState dualState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, "endpoint-A"), cfgPinB);
        assertEquals("endpoint-A", dualState.getSandboxId());
        assertEquals(0, posts.get());

        // 2. An instance-specific env reader overrides direct endpoint and launcher for that instance only.
        Function<String, String> envReader = name -> "JIUWENBOX_SANDBOX_ID".equals(name) ? "env-E" : null;
        SandboxGatewayConfig cfgEnv = config("pin-dual", httpClient, Map.of("sandbox_id", "launcher-B"),
                Map.of(JiuwenBoxProviderSupport.ENV_READER_PARAM, envReader));
        JiuwenBoxProviderSupport.ProviderState envState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, "endpoint-A"), cfgEnv);
        assertEquals("env-E", envState.getSandboxId());

        // 3. Direct static cache has B; new provider with pin=A uses A without overwriting B, 404 adopts B
        SandboxGatewayConfig cfgNoPin = config("pin-cache-B", httpClient, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState pinnedProvider =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, "pin-A"), cfgNoPin);
        coordinator.putDirectSandboxId(pinnedProvider.sharedScopeKey(), "cached-B");
        assertEquals("pin-A", pinnedProvider.getSandboxId());
        assertEquals("cached-B", coordinator.getDirectSandboxId(pinnedProvider.sharedScopeKey()),
                "Direct pin must not overwrite existing shared cache B");
        assertEquals("cached-B", pinnedProvider.recreateSandboxAfterLoss("pin-A"));
        assertEquals("cached-B", pinnedProvider.getSandboxId(), "After 404 recreate, provider must keep B not pin-A");

        // 4. Direct deleteSandbox(id) removes cache ONLY if physical ID matches (never clears concurrent newer ID)
        pinnedProvider.deleteSandbox("pin-A", executor).get(5, TimeUnit.SECONDS);
        assertEquals("cached-B", coordinator.getDirectSandboxId(pinnedProvider.sharedScopeKey()));
        pinnedProvider.deleteSandbox("cached-B", executor).get(5, TimeUnit.SECONDS);
        assertNull(coordinator.getDirectSandboxId(pinnedProvider.sharedScopeKey()));

        // 5. Recreate preserves injected HttpClient & auth headers
        Map<String, Object> authParams = Map.of("_ojw_auth_headers", Map.of("X-Test-Auth", "secret-token"));
        JiuwenBoxProviderSupport.ProviderState authState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null),
                config("auth-recreate", httpClient, Map.of(), authParams));
        String created = authState.recreateSandboxAfterLoss("old-stale");
        assertTrue(created.startsWith("dyn-"));
        assertEquals("secret-token", lastAuthHeader.get(), "404 recreate must reuse injected client and auth headers");

        // 6. Managed O-History never backfills cache; fails explicitly if awaited new ID disappears (never reverts H)
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        SandboxLifecycleProvider.ProviderGenerationContext ctx =
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        "managed-history", scope,
                        managedCoordinator("managed-history", scope));
        SandboxGatewayConfig histCfg = config("managed-history", httpClient, Map.of(),
                Map.of(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM, ctx));
        JiuwenBoxProviderSupport.ProviderState histState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, "history-H"), histCfg);
        assertEquals("history-H", histState.getSandboxId());
        assertNull(scope.authoritativeSandboxId(), "O-History must never backfill generation authoritative cache");
        assertNull(coordinator.getDirectSandboxId(histState.sharedScopeKey()),
                "O-History must never backfill direct shared cache");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void sc08SyncThrowBlankOrStaleIdAndWaiterThreadInterrupt() throws Exception {
        // 1. [C1] Leader synchronous throw clears slot before wakeup; immediate retry issues 1 fresh attempt
        AtomicInteger calls = new AtomicInteger();
        String syncKey = "c1-sync-throw";
        assertThrows(IllegalStateException.class, () -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        syncKey, null, null, 5_000L, null,
                        () -> coordinator.getDirectSandboxId(syncKey),
                        () -> {
                            calls.incrementAndGet();
                            throw new IllegalStateException("sync-c1-boom");
                        },
                        candidate -> SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                        null,
                        null)));
        assertNull(coordinator.getDirectSandboxId(syncKey));
        assertEquals(0, coordinator.activeSlotCount());

        String recovered = coordinator.acquireOrCreate(new JiuwenBoxScopeCoordinator.AcquireRequest(
                syncKey, null, null, 5_000L, null,
                () -> coordinator.getDirectSandboxId(syncKey),
                () -> new JiuwenBoxScopeCoordinator.CreateCandidate("sb-after-c1-" + calls.incrementAndGet(), true),
                candidate -> {
                    coordinator.putDirectSandboxId(syncKey, candidate.sandboxId());
                    return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                },
                null,
                null));
        assertEquals("sb-after-c1-2", recovered);
        assertEquals(0, coordinator.activeSlotCount());

        // 2. Leader returning blank ID or stale ID is rejected, never cached, slot reclaimed
        String blankKey = "blank-stale-key";
        assertThrows(IOException.class, () -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        blankKey, null, "old-id", 5_000L, null,
                        () -> coordinator.getDirectSandboxId(blankKey),
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate("   ", true),
                        candidate -> SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                        null,
                        null)));
        assertThrows(IOException.class, () -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        blankKey, null, "old-id", 5_000L, null,
                        () -> coordinator.getDirectSandboxId(blankKey),
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate("old-id", true),
                        candidate -> SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                        null,
                        null)));
        assertNull(coordinator.getDirectSandboxId(blankKey));
        assertEquals(0, coordinator.activeSlotCount());

        // 3. 1 Leader + 2 Waiters: Thread.interrupt() on Waiter 1 restores interrupt flag and does not cancel shared create
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicInteger postCount = new AtomicInteger();
        HttpClient http = mockHttp(req -> {
            leaderEntered.countDown();
            assertTrue(releaseLeader.await(5, TimeUnit.SECONDS));
            return mockResp(201, "{\"id\":\"sb-int-" + postCount.incrementAndGet() + "\"}");
        });
        SandboxGatewayConfig cfg = config("waiter-interrupt", http, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState leader =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);
        JiuwenBoxProviderSupport.ProviderState waiterInterrupted =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);
        JiuwenBoxProviderSupport.ProviderState waiterHealthy =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);

        Future<String> leaderFut = executor.submit(leader::getSandboxId);
        assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));

        AtomicBoolean caughtInterruptedException = new AtomicBoolean(false);
        CountDownLatch waiter1Done = new CountDownLatch(1);
        Thread waiter1Thread = new Thread(() -> {
            try {
                waiterInterrupted.getSandboxId();
            } catch (InterruptedException ex) {
                caughtInterruptedException.set(true);
            } catch (Exception ignored) {
                // Unexpected failure will fail assertions below.
            } finally {
                waiter1Done.countDown();
            }
        });
        waiter1Thread.start();
        Future<String> waiter2Fut = executor.submit(waiterHealthy::getSandboxId);
        awaitSlotRefCount(leader.sharedScopeKey(), 3);

        waiter1Thread.interrupt();
        assertTrue(waiter1Done.await(5, TimeUnit.SECONDS));
        assertTrue(caughtInterruptedException.get(),
                "Interrupted waiter must exit cooperatively with InterruptedException");

        releaseLeader.countDown();
        assertEquals("sb-int-1", leaderFut.get(5, TimeUnit.SECONDS));
        assertEquals("sb-int-1", waiter2Fut.get(5, TimeUnit.SECONDS));
        assertEquals(1, postCount.get(), "Waiter interrupt must not cancel shared creation");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void sc29ManagedHistoryWaitsInFlightAndNeverRevertsToHistoryWhenNewIdRemoved() throws Exception {
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        HttpClient http = mockHttp(req -> {
            leaderEntered.countDown();
            assertTrue(releaseLeader.await(5, TimeUnit.SECONDS));
            return mockResp(201, "{\"id\":\"sb-brand-new\"}");
        });
        SandboxLifecycleProvider.ProviderGenerationContext ctx =
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        "managed-hist-wait", scope,
                        managedCoordinator("managed-hist-wait", scope, id ->
                                // Simulate immediate deletion right after publish before O-History waiter resumes
                                setAuthoritativeSandboxId(scope, null)));
        SandboxGatewayConfig cfg = config("managed-hist-wait", http, Map.of(),
                Map.of(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM, ctx));
        JiuwenBoxProviderSupport.ProviderState leader =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);
        JiuwenBoxProviderSupport.ProviderState historyCaller =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, "history-H"), cfg);

        Future<String> leaderFut = executor.submit(leader::getSandboxId);
        assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));
        Future<String> historyFut = executor.submit(historyCaller::getSandboxId);
        awaitSlotRefCount(scope, 2);

        releaseLeader.countDown();
        assertEquals("sb-brand-new", leaderFut.get(5, TimeUnit.SECONDS));
        Exception ex = assertThrows(Exception.class, () -> historyFut.get(5, TimeUnit.SECONDS));
        assertTrue(ex.getCause() instanceof IOException,
                "SC-29: O-History caller must fail if awaited new ID disappeared, never revert to history-H");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void interruptedTimeoutPutExitsCooperativelyAndDoesNotCacheFailure() {
        AtomicInteger putCalls = new AtomicInteger();
        JiuwenBoxProviderSupport.TimeoutConfig desired = new JiuwenBoxProviderSupport.TimeoutConfig(120, 30);

        coordinator.ensureServerIdleTimeout(BASE_URL, desired, () -> {
            putCalls.incrementAndGet();
            throw new InterruptedException("injected-timeout-put-interrupt");
        });
        assertEquals(0, coordinator.appliedTimeoutCacheSize(),
                "Interrupted PUT /api/v1/timeout must NOT cache failed configuration");
        assertEquals(0, coordinator.activeTimeoutInFlightCount());

        // Subsequent healthy call must still send PUT /api/v1/timeout and cache success.
        coordinator.ensureServerIdleTimeout(BASE_URL, desired, putCalls::incrementAndGet);
        assertEquals(2, putCalls.get());
        assertEquals(1, coordinator.appliedTimeoutCacheSize());
    }

    @Test
    void interruptedStaleDeleteExitsCooperativelyWithoutBreakingNewPublish() throws Exception {
        AtomicInteger deleteCalls = new AtomicInteger();
        HttpClient http = mockHttp(req -> {
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(req.uri().getPath())) {
                return mockResp(201, "{\"id\":\"sb-new-after-interrupt\"}");
            }
            if ("DELETE".equals(req.method())) {
                deleteCalls.incrementAndGet();
                throw new InterruptedException("injected-stale-delete-interrupt");
            }
            return mockResp(200, "{}");
        });

        SandboxGatewayConfig cfg = config("stale-delete-interrupt", http, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState state =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, "sb-old"), cfg);

        String newId = state.recreateSandboxAfterLoss("sb-old");
        assertEquals("sb-new-after-interrupt", newId);
        assertEquals(1, deleteCalls.get());
        assertEquals("sb-new-after-interrupt", coordinator.getDirectSandboxId(state.sharedScopeKey()),
                "Interrupted stale DELETE must not roll back the newly published sandbox ID");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void jsonNullOrMissingSandboxIdIsRejectedNeverCachedAndAllowsSubsequentRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        HttpClient http = mockHttp(req -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                return mockResp(201, "{\"id\":null}");
            }
            if (n == 2) {
                return mockResp(201, "{}");
            }
            return mockResp(201, "{\"id\":\"sb-valid-" + n + "\"}");
        });

        SandboxGatewayConfig cfg = config("json-null-id", http, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState state =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), cfg);

        assertThrows(IOException.class, state::getSandboxId,
                "JSON {\"id\":null} must be rejected instead of turning into string \"null\"");
        assertNull(coordinator.getDirectSandboxId(state.sharedScopeKey()));
        assertEquals(0, coordinator.activeSlotCount());

        assertThrows(IOException.class, state::getSandboxId,
                "Missing id field in JSON response must be rejected");
        assertNull(coordinator.getDirectSandboxId(state.sharedScopeKey()));
        assertEquals(0, coordinator.activeSlotCount());

        assertEquals("sb-valid-3", state.getSandboxId());
        assertEquals("sb-valid-3", coordinator.getDirectSandboxId(state.sharedScopeKey()));
        assertEquals(0, coordinator.activeSlotCount());

        // Managed publish writes sharedScopeKey cache inside localMemoryCommit (before publish returns),
        // so an immediate concurrent delete cannot be undone by a post-publish cache write.
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        AtomicReference<JiuwenBoxProviderSupport.ProviderState> holder = new AtomicReference<>();
        SandboxLifecycleProvider.ProviderGenerationContext ctx =
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        "managed-commit-order",
                        scope,
                        managedCoordinator("managed-commit-order", scope, id ->
                                // Cache must already be populated inside localCommit so concurrent delete clears it.
                                assertTrue(coordinator.invalidateDirectCacheIfMatch(
                                        holder.get().sharedScopeKey(), id))));
        SandboxGatewayConfig managedCfg = config("managed-commit-order", http, Map.of(),
                Map.of(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM, ctx));
        JiuwenBoxProviderSupport.ProviderState managedState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), managedCfg);
        holder.set(managedState);
        assertEquals("sb-valid-4", managedState.getSandboxId());
        assertNull(coordinator.getDirectSandboxId(managedState.sharedScopeKey()),
                "Post-publish return must not resurrect a sandbox ID already cleared by concurrent delete");
    }

    @Test
    void direct404RecreateFailureEvictsStaleCacheAndManagedInFlightRecreateWaitsBeforeReadingAuthId() throws Exception {
        // Part 1: Direct mode 404 recreate returning 500 must evict confirmed-stale ID so next cold request POSTs fresh
        AtomicInteger directPosts = new AtomicInteger();
        HttpClient directHttp = mockHttp(req -> {
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(req.uri().getPath())) {
                if (directPosts.incrementAndGet() == 1) {
                    return mockResp(500, "{\"error\":\"recreate boom\"}");
                }
                return mockResp(201, "{\"id\":\"fresh-after-500\"}");
            }
            return mockResp(204, "");
        });
        SandboxGatewayConfig directCfg = config("p2-7-direct", directHttp, Map.of(), Map.of());
        JiuwenBoxProviderSupport.ProviderState state1 =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), directCfg);
        coordinator.putDirectSandboxId(state1.sharedScopeKey(), "stale-1");

        assertThrows(IOException.class, () -> state1.recreateSandboxAfterLoss("stale-1"));
        assertNull(coordinator.getDirectSandboxId(state1.sharedScopeKey()),
                "Failed 404 recreate must have evicted confirmed-stale ID from shared cache");

        JiuwenBoxProviderSupport.ProviderState state2 =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), directCfg);
        assertEquals("fresh-after-500", state2.getSandboxId(),
                "Next cold direct provider must POST a fresh sandbox instead of reusing confirmed-stale ID");
        assertEquals(2, directPosts.get());

        // Part 2: Managed mode concurrent caller must await in-flight 404 recreate instead of reading stale auth ID
        CountDownLatch recreateEntered = new CountDownLatch(1);
        CountDownLatch releaseRecreate = new CountDownLatch(1);
        HttpClient managedHttp = mockHttp(req -> {
            if ("POST".equals(req.method()) && "/api/v1/sandboxes".equals(req.uri().getPath())) {
                recreateEntered.countDown();
                assertTrue(releaseRecreate.await(5, TimeUnit.SECONDS));
                return mockResp(201, "{\"id\":\"managed-new-2\"}");
            }
            return mockResp(204, "");
        });
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        setAuthoritativeSandboxId(scope, "managed-stale-1");
        SandboxLifecycleProvider.ProviderGenerationContext ctx =
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        "p2-7-managed",
                        scope,
                        managedCoordinator("p2-7-managed", scope));
        SandboxGatewayConfig managedCfg = config("p2-7-managed", managedHttp, Map.of(),
                Map.of(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM, ctx));
        JiuwenBoxProviderSupport.ProviderState leaderState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), managedCfg);
        JiuwenBoxProviderSupport.ProviderState readerState =
                new JiuwenBoxProviderSupport.ProviderState(new SandboxEndpoint(BASE_URL, null), managedCfg);

        Future<String> recreateFuture = executor.submit(() -> leaderState.recreateSandboxAfterLoss("managed-stale-1"));
        assertTrue(recreateEntered.await(5, TimeUnit.SECONDS));

        Future<String> readerFuture = executor.submit(readerState::getSandboxId);
        awaitSlotRefCount(scope, 2);
        assertFalse(readerFuture.isDone(),
                "Reader must wait for in-flight 404 recreate instead of returning stale authoritative ID");

        releaseRecreate.countDown();
        assertEquals("managed-new-2", recreateFuture.get(5, TimeUnit.SECONDS));
        assertEquals("managed-new-2", readerFuture.get(5, TimeUnit.SECONDS));
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void idleTimeoutCacheFastPathDoesNotBypassInFlightConflictingPut() throws Exception {
        String url = "http://p2-12-timeout.mock:8321";
        List<Integer> appliedOrder = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch put120Entered = new CountDownLatch(1);
        CountDownLatch releasePut120 = new CountDownLatch(1);

        // 1. Prime cache with 60
        coordinator.ensureServerIdleTimeout(url, new JiuwenBoxProviderSupport.TimeoutConfig(60, 10),
                () -> appliedOrder.add(60));
        assertEquals(List.of(60), appliedOrder);

        // 2. Start 120 and block after server applies 120
        Future<?> put120 = executor.submit(() -> coordinator.ensureServerIdleTimeout(
                url,
                new JiuwenBoxProviderSupport.TimeoutConfig(120, 10),
                () -> {
                    appliedOrder.add(120);
                    put120Entered.countDown();
                    assertTrue(releasePut120.await(5, TimeUnit.SECONDS));
                }));
        assertTrue(put120Entered.await(5, TimeUnit.SECONDS));

        // 3. Request 60 while 120 is in flight -> must NOT hit fast-path cache and skip re-applying 60
        Future<?> put60Again = executor.submit(() -> coordinator.ensureServerIdleTimeout(
                url,
                new JiuwenBoxProviderSupport.TimeoutConfig(60, 10),
                () -> appliedOrder.add(60)));
        awaitTimeoutSlotRefCount(url, 2);
        assertFalse(put60Again.isDone(),
                "Reverting to cached config 60 must wait for conflicting in-flight 120 and re-apply 60");

        releasePut120.countDown();
        put120.get(5, TimeUnit.SECONDS);
        put60Again.get(5, TimeUnit.SECONDS);
        assertEquals(List.of(60, 120, 60), appliedOrder,
                "Server must receive final revert to 60 after conflicting 120 finishes");
        assertEquals(0, coordinator.activeTimeoutInFlightCount());
    }

    @Test
    void lateSameIdRecreateAdmitsRepublishedCacheWithoutSecondCreate() throws Exception {
        String flightKey = "same-id-late-admit";
        coordinator.putDirectSandboxId(flightKey, "pin-P");
        AtomicInteger creates = new AtomicInteger();
        long observedAtLoss = coordinator.currentPublishEpoch(flightKey);

        String first = coordinator.acquireOrCreate(sameIdRecreateRequest(
                flightKey, observedAtLoss, creates));
        assertEquals("pin-P", first);
        assertEquals(1, creates.get());
        assertTrue(coordinator.currentPublishEpoch(flightKey) > observedAtLoss);

        String late = coordinator.acquireOrCreate(sameIdRecreateRequest(
                flightKey, observedAtLoss, creates));
        assertEquals("pin-P", late);
        assertEquals(1, creates.get(), "Late same-ID recreate must reuse the republished pin");

        long observedAfterPublish = coordinator.currentPublishEpoch(flightKey);
        String secondLoss = coordinator.acquireOrCreate(sameIdRecreateRequest(
                flightKey, observedAfterPublish, creates));
        assertEquals("pin-P", secondLoss);
        assertEquals(2, creates.get(), "A later loss observation must recreate the dead cached pin");
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void staleCleanupCompletesBeforeWaitersWakeUpOnRecreate() throws Exception {
        String flightKey = "stale-before-wakeup";
        coordinator.putDirectSandboxId(flightKey, "old-1");
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseCreate = new CountDownLatch(1);
        CountDownLatch staleDeleteEntered = new CountDownLatch(1);
        CountDownLatch releaseStaleDelete = new CountDownLatch(1);
        List<String> staleDeleted = new CopyOnWriteArrayList<>();

        Future<String> leader = executor.submit(() -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        flightKey,
                        null,
                        "old-1",
                        5_000L,
                        null,
                        () -> coordinator.getDirectSandboxId(flightKey),
                        () -> {
                            leaderEntered.countDown();
                            assertTrue(releaseCreate.await(5, TimeUnit.SECONDS));
                            return new JiuwenBoxScopeCoordinator.CreateCandidate("new-2", true);
                        },
                        candidate -> {
                            coordinator.putDirectSandboxId(flightKey, candidate.sandboxId());
                            return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                        },
                        null,
                        staleId -> {
                            staleDeleteEntered.countDown();
                            try {
                                assertTrue(releaseStaleDelete.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException ignored) {
                                // Test latch wait.
                            }
                            staleDeleted.add(staleId);
                        })));

        assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));
        Future<String> waiter = executor.submit(() -> coordinator.acquireOrCreate(
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        flightKey,
                        null,
                        "old-1",
                        5_000L,
                        null,
                        () -> coordinator.getDirectSandboxId(flightKey),
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate("unexpected-3", true),
                        candidate -> SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                        null,
                        null)));
        awaitSlotRefCount(flightKey, 2);

        releaseCreate.countDown();
        assertTrue(staleDeleteEntered.await(5, TimeUnit.SECONDS));

        try {
            assertFalse(waiter.isDone(),
                    "Waiters must not observe new-2 while best-effort stale DELETE old-1 is still running");
        } finally {
            releaseStaleDelete.countDown();
        }
        assertEquals("new-2", leader.get(5, TimeUnit.SECONDS));
        assertEquals("new-2", waiter.get(5, TimeUnit.SECONDS));
        assertEquals(List.of("old-1"), staleDeleted);
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void explicitPinLeaderHoldsScopeThroughPublishCleanupAndSettlementWhileFollowerJoins() throws Exception {
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        setAuthoritativeSandboxId(scope, "explicit-A");
        CountDownLatch creatorEntered = new CountDownLatch(1);
        CountDownLatch releaseCreator = new CountDownLatch(1);
        CountDownLatch staleDeleteEntered = new CountDownLatch(1);
        CountDownLatch releaseStaleDelete = new CountDownLatch(1);
        CountDownLatch releaseEntered = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();

        JiuwenBoxScopeCoordinator.AcquireRequest request = new JiuwenBoxScopeCoordinator.AcquireRequest(
                scope,
                scope,
                "explicit-A",
                5_000L,
                () -> !scope.isInvalidated(),
                scope::authoritativeSandboxId,
                () -> {
                    assertTrue(Thread.holdsLock(scope), "Explicit creator must run under the scope monitor");
                    creatorEntered.countDown();
                    assertTrue(releaseCreator.await(5, TimeUnit.SECONDS));
                    return new JiuwenBoxScopeCoordinator.CreateCandidate("explicit-B", false);
                },
                candidate -> {
                    assertTrue(Thread.holdsLock(scope), "Explicit publish must run under the scope monitor");
                    setAuthoritativeSandboxId(scope, candidate.sandboxId());
                    events.add("publish:" + candidate.sandboxId());
                    return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                },
                null,
                staleId -> {
                    assertTrue(Thread.holdsLock(scope), "Explicit stale cleanup must run under the scope monitor");
                    staleDeleteEntered.countDown();
                    try {
                        assertTrue(releaseStaleDelete.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                    events.add("stale-deleted:" + staleId);
                });

        Future<String> leader = executor.submit(() -> coordinator.acquireExplicitPinOrCreate(request));
        assertTrue(creatorEntered.await(5, TimeUnit.SECONDS));
        Future<String> follower = executor.submit(() -> coordinator.acquireOrCreate(request));
        awaitSlotRefCount(scope, 2);
        Future<?> release = executor.submit(() -> {
            synchronized (scope) {
                events.add("release-detach");
                releaseEntered.countDown();
            }
        });

        assertFalse(releaseEntered.await(300, TimeUnit.MILLISECONDS),
                "Release must not overtake an admitted explicit-pin creator");
        releaseCreator.countDown();
        assertTrue(staleDeleteEntered.await(5, TimeUnit.SECONDS));
        assertFalse(releaseEntered.await(300, TimeUnit.MILLISECONDS),
                "Release must not interpose between explicit publish and stale cleanup");
        assertFalse(follower.isDone(), "Followers must remain joined without acquiring the scope");
        assertEquals("explicit-B", scope.authoritativeSandboxId());

        releaseStaleDelete.countDown();
        assertEquals("explicit-B", leader.get(5, TimeUnit.SECONDS));
        assertEquals("explicit-B", follower.get(5, TimeUnit.SECONDS));
        assertTrue(releaseEntered.await(5, TimeUnit.SECONDS));
        release.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("publish:explicit-B", "stale-deleted:explicit-A", "release-detach"), events);
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void dynamicCreatorRunsOutsideScopeAndPublishCompensationReleasesMonitorAfterFailure() throws Exception {
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        setAuthoritativeSandboxId(scope, "dynamic-A");
        CountDownLatch creatorEntered = new CountDownLatch(1);
        CountDownLatch releaseCreator = new CountDownLatch(1);
        CountDownLatch releaseEntered = new CountDownLatch(1);
        List<String> compensated = new CopyOnWriteArrayList<>();
        AtomicBoolean releaseWon = new AtomicBoolean(false);

        JiuwenBoxScopeCoordinator.AcquireRequest request = new JiuwenBoxScopeCoordinator.AcquireRequest(
                scope,
                scope,
                "dynamic-A",
                5_000L,
                () -> !releaseWon.get(),
                scope::authoritativeSandboxId,
                () -> {
                    assertFalse(Thread.holdsLock(scope), "Dynamic POST/upload must remain outside the scope");
                    creatorEntered.countDown();
                    assertTrue(releaseCreator.await(5, TimeUnit.SECONDS));
                    return new JiuwenBoxScopeCoordinator.CreateCandidate("dynamic-B", true);
                },
                candidate -> {
                    assertTrue(Thread.holdsLock(scope), "Dynamic publish must acquire the scope");
                    return releaseWon.get()
                            ? SandboxLifecycleProvider.PublishOutcome.REJECTED
                            : SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                },
                dynamicId -> {
                    assertTrue(Thread.holdsLock(scope), "Dynamic compensation must acquire the scope");
                    compensated.add(dynamicId);
                },
                staleId -> {
                    throw new AssertionError("Rejected dynamic publish must not run stale cleanup");
                });

        Future<String> leader = executor.submit(() -> coordinator.acquireOrCreate(request));
        assertTrue(creatorEntered.await(5, TimeUnit.SECONDS));
        Future<?> release = executor.submit(() -> {
            synchronized (scope) {
                releaseWon.set(true);
                releaseEntered.countDown();
            }
        });
        assertTrue(releaseEntered.await(5, TimeUnit.SECONDS),
                "A blocked dynamic POST must not prevent release from owning the scope");
        release.get(5, TimeUnit.SECONDS);

        releaseCreator.countDown();
        Exception failure = assertThrows(Exception.class, () -> leader.get(5, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof IOException);
        assertEquals(List.of("dynamic-B"), compensated);
        assertEquals(0, coordinator.activeSlotCount());
        synchronized (scope) {
            // Reaching this section proves rejection/compensation did not leak the monitor.
        }
    }

    @Test
    void scopeMonitorIsReleasedAfterPublisherAndCleanupFailures() throws Exception {
        SandboxLifecycleProvider.GenerationScope publishScope = new SandboxLifecycleProvider.GenerationScope();
        JiuwenBoxScopeCoordinator.AcquireRequest publishFailure =
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        publishScope,
                        publishScope,
                        null,
                        5_000L,
                        () -> true,
                        publishScope::authoritativeSandboxId,
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate("publisher-failure-B", false),
                        candidate -> {
                            assertTrue(Thread.holdsLock(publishScope));
                            throw new IllegalStateException("injected publisher failure");
                        },
                        null,
                        null);
        assertThrows(IllegalStateException.class, () -> coordinator.acquireExplicitPinOrCreate(publishFailure));
        synchronized (publishScope) {
            // The failed publisher must not strand release or a later flight on this monitor.
        }
        assertEquals(0, coordinator.activeSlotCount());

        SandboxLifecycleProvider.GenerationScope cleanupScope = new SandboxLifecycleProvider.GenerationScope();
        JiuwenBoxScopeCoordinator.AcquireRequest cleanupFailure =
                new JiuwenBoxScopeCoordinator.AcquireRequest(
                        cleanupScope,
                        cleanupScope,
                        "cleanup-A",
                        5_000L,
                        () -> true,
                        cleanupScope::authoritativeSandboxId,
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate("cleanup-B", true),
                        candidate -> SandboxLifecycleProvider.PublishOutcome.COMMITTED,
                        null,
                        staleId -> {
                            assertTrue(Thread.holdsLock(cleanupScope));
                            throw new AssertionError("injected cleanup failure");
                        });
        assertThrows(AssertionError.class, () -> coordinator.acquireOrCreate(cleanupFailure));
        synchronized (cleanupScope) {
            // Nested finally must settle the flight and release the scope after a fatal cleanup failure.
        }
        assertEquals(0, coordinator.activeSlotCount());
    }

    @Test
    void b3NonScopeFlightKeyUsesExplicitPublicationMonitor() throws Exception {
        SandboxLifecycleProvider.GenerationScope monitor = new SandboxLifecycleProvider.GenerationScope();
        JiuwenBoxScopeCoordinator.AcquireRequest request = new JiuwenBoxScopeCoordinator.AcquireRequest(
                "non-scope-flight-key",
                monitor,
                "stale-A",
                5_000L,
                () -> true,
                () -> null,
                () -> {
                    assertFalse(Thread.holdsLock(monitor), "Dynamic creator/upload must remain outside the monitor");
                    return new JiuwenBoxScopeCoordinator.CreateCandidate("dynamic-B", true);
                },
                candidate -> {
                    assertTrue(Thread.holdsLock(monitor), "Explicit monitor must guard dynamic publication");
                    return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                },
                null,
                staleId -> assertTrue(Thread.holdsLock(monitor),
                        "Explicit monitor must guard dynamic stale cleanup"));

        assertEquals("dynamic-B", coordinator.acquireOrCreate(request));
    }

    @Test
    void b3GenerationScopeFlightKeyWithoutMonitorDoesNotInferLock() throws Exception {
        SandboxLifecycleProvider.GenerationScope flightKey = new SandboxLifecycleProvider.GenerationScope();
        JiuwenBoxScopeCoordinator.AcquireRequest request = new JiuwenBoxScopeCoordinator.AcquireRequest(
                flightKey,
                null,
                "direct-stale-A",
                5_000L,
                null,
                () -> null,
                () -> {
                    assertFalse(Thread.holdsLock(flightKey), "No-monitor creator must be unlocked");
                    return new JiuwenBoxScopeCoordinator.CreateCandidate("direct-B", true);
                },
                candidate -> {
                    assertFalse(Thread.holdsLock(flightKey),
                            "GenerationScope key type alone must not lock publication");
                    return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                },
                null,
                staleId -> assertFalse(Thread.holdsLock(flightKey), "No-monitor cleanup must be unlocked"));

        assertEquals("direct-B", coordinator.acquireOrCreate(request));
    }

    @Test
    void b3PublicationMonitorRequiresScopeValiditySource() {
        SandboxLifecycleProvider.GenerationScope monitor = new SandboxLifecycleProvider.GenerationScope();

        assertThrows(NullPointerException.class, () -> new JiuwenBoxScopeCoordinator.AcquireRequest(
                "invalid-managed-request", monitor, null, 5_000L, null,
                null, null, null, null, null));
    }

    @Test
    void b1DefaultEvictionCleanupRegistrationHonorsActivityAndNullSemantics() {
        SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        AtomicBoolean active = new AtomicBoolean(true);
        SandboxLifecycleProvider.ManagedSandboxCoordinator coordinator =
                managedCoordinator("b1-registration", scope, active, id -> { });
        SandboxLifecycleProvider.ProviderGenerationContext ctx =
                new SandboxLifecycleProvider.ProviderGenerationContext("b1-registration", scope, coordinator);
        Runnable initial = () -> { };
        Runnable rejected = () -> { };

        coordinator.registerEvictionCleanup(ctx, initial);
        assertSame(initial, evictionCleanup(scope));

        coordinator.registerEvictionCleanup(null, rejected);
        coordinator.registerEvictionCleanup(
                new SandboxLifecycleProvider.ProviderGenerationContext("b1-registration", null, coordinator), rejected);
        coordinator.registerEvictionCleanup(
                new SandboxLifecycleProvider.ProviderGenerationContext("wrong-key", scope, coordinator), rejected);
        coordinator.registerEvictionCleanup(
                new SandboxLifecycleProvider.ProviderGenerationContext(
                        "b1-registration", new SandboxLifecycleProvider.GenerationScope(), coordinator), rejected);
        active.set(false);
        coordinator.registerEvictionCleanup(ctx, rejected);
        coordinator.registerEvictionCleanup(ctx, null);
        assertSame(initial, evictionCleanup(scope),
                "Null, mismatched and inactive registration must preserve the prior hook");

        active.set(true);
        coordinator.registerEvictionCleanup(ctx, null);
        assertNull(evictionCleanup(scope), "Active null registration must clear the prior hook");
    }

    private JiuwenBoxScopeCoordinator.AcquireRequest sameIdRecreateRequest(
            String flightKey, long observedPublishEpoch, AtomicInteger creates) {
        return new JiuwenBoxScopeCoordinator.AcquireRequest(
                flightKey,
                null,
                "pin-P",
                5_000L,
                null,
                () -> coordinator.getDirectSandboxId(flightKey),
                () -> {
                    creates.incrementAndGet();
                    return new JiuwenBoxScopeCoordinator.CreateCandidate("pin-P", true);
                },
                candidate -> {
                    coordinator.putDirectSandboxId(flightKey, candidate.sandboxId());
                    return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
                },
                null,
                null,
                true,
                observedPublishEpoch);
    }

    private static SandboxLifecycleProvider.ManagedSandboxCoordinator managedCoordinator(
            String isolationKey,
            SandboxLifecycleProvider.GenerationScope scope) {
        return managedCoordinator(isolationKey, scope, id -> { });
    }

    private static SandboxLifecycleProvider.ManagedSandboxCoordinator managedCoordinator(
            String isolationKey,
            SandboxLifecycleProvider.GenerationScope scope,
            Consumer<String> afterLocalCommit) {
        return managedCoordinator(isolationKey, scope, new AtomicBoolean(true), afterLocalCommit);
    }

    private static SandboxLifecycleProvider.ManagedSandboxCoordinator managedCoordinator(
            String isolationKey,
            SandboxLifecycleProvider.GenerationScope scope,
            AtomicBoolean active,
            Consumer<String> afterLocalCommit) {
        return new SandboxLifecycleProvider.ManagedSandboxCoordinator() {
            @Override
            public SandboxLifecycleProvider.PublishOutcome publish(
                    SandboxLifecycleProvider.ProviderGenerationContext ctx,
                    String newSandboxId,
                    boolean isNewlyCreatedDynamic,
                    Runnable localMemoryCommit) {
                assertTrue(isGenerationActive(ctx), "Synthetic publish requires a fully active context");
                assertEquals(isolationKey, ctx.isolationKey());
                assertSame(scope, ctx.generationScope());
                setAuthoritativeSandboxId(scope, newSandboxId);
                if (localMemoryCommit != null) {
                    localMemoryCommit.run();
                }
                afterLocalCommit.accept(newSandboxId);
                return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
            }

            @Override
            public boolean isGenerationActive(SandboxLifecycleProvider.ProviderGenerationContext ctx) {
                return ctx != null
                        && active.get()
                        && Objects.equals(isolationKey, ctx.isolationKey())
                        && scope == ctx.generationScope()
                        && !scope.isInvalidated();
            }
        };
    }

    private static void setAuthoritativeSandboxId(
            SandboxLifecycleProvider.GenerationScope scope,
            String sandboxId) {
        try {
            Field field = SandboxLifecycleProvider.GenerationScope.class
                    .getDeclaredField("authoritativeSandboxId");
            field.setAccessible(true);
            field.set(scope, sandboxId);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to prepare authoritative sandbox fixture", failure);
        }
    }

    private static Runnable evictionCleanup(SandboxLifecycleProvider.GenerationScope scope) {
        try {
            Field field = SandboxLifecycleProvider.GenerationScope.class.getDeclaredField("evictionCleanup");
            field.setAccessible(true);
            return (Runnable) field.get(scope);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to inspect eviction cleanup fixture", failure);
        }
    }

    private static int resolveRecreateRetries(JiuwenBoxProviderSupport.ProviderState state) {
        return state.resolveRecreateRetries();
    }

    private static void awaitReaderBarrier(CyclicBarrier readers) {
        try {
            readers.await(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("Environment readers did not meet at the instance-isolation barrier", failure);
        }
    }

    private void awaitTimeoutSlotRefCount(String baseUrl, int expectedMinRefs) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (coordinator.timeoutSlotRefCount(baseUrl) < expectedMinRefs && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(coordinator.timeoutSlotRefCount(baseUrl) >= expectedMinRefs,
                "Timed out waiting for timeout slot refCount >= " + expectedMinRefs);
    }

    private void awaitSlotRefCount(Object flightKey, int expectedMinRefs) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (coordinator.slotRefCount(flightKey) < expectedMinRefs && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(coordinator.slotRefCount(flightKey) >= expectedMinRefs,
                "Timed out waiting for slot refCount >= " + expectedMinRefs);
    }

    private void awaitCompletionOrSlotRefCount(Future<?> future, Object flightKey, int expectedMinRefs) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone()
                && coordinator.slotRefCount(flightKey) < expectedMinRefs
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(future.isDone() || coordinator.slotRefCount(flightKey) >= expectedMinRefs,
                "Pinned recreation neither completed independently nor joined the old shared flight");
    }

    private SandboxGatewayConfig config(
            String isolationKey,
            HttpClient httpClient,
            Map<String, Object> extraParams,
            Map<String, Object> customParams) {
        PreDeployLauncherConfig launcher = new PreDeployLauncherConfig(BASE_URL);
        launcher.setSandboxType("jiuwenbox");
        launcher.setExtraParams(new LinkedHashMap<>(extraParams));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        params.put("_ojw_http_client", httpClient);
        params.put(JiuwenBoxProviderSupport.SCOPE_COORDINATOR_PARAM, coordinator);
        params.put(JiuwenBoxProviderSupport.RECREATE_RETRY_DELAY_MILLIS_PARAM, 0L);
        params.putAll(customParams);
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcher)
                .timeoutSeconds(30)
                .params(params)
                .build();
    }

    @FunctionalInterface
    private interface HttpHandler {
        HttpResponse<String> handle(HttpRequest request) throws Exception;
    }

    private static String readBody(HttpRequest request) throws InterruptedException {
        if (request.bodyPublisher().isEmpty()) {
            return "";
        }
        StringBuilder body = new StringBuilder();
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                body.append(new String(bytes, StandardCharsets.UTF_8));
            }

            @Override
            public void onError(Throwable throwable) {
                failure.set(throwable);
                completed.countDown();
            }

            @Override
            public void onComplete() {
                completed.countDown();
            }
        });
        assertTrue(completed.await(5, TimeUnit.SECONDS), "Timed out reading the HTTP request body");
        if (failure.get() != null) {
            throw new AssertionError("Unable to read the HTTP request body", failure.get());
        }
        return body.toString();
    }

    private static HttpClient mockHttp(HttpHandler handler) throws Exception {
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
    private static HttpResponse<String> mockResp(int statusCode, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        return response;
    }
}

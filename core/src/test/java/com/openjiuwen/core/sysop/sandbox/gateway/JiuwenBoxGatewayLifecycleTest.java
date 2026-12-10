/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.GatewayInvokeRequest;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.PreDeploymentLauncher;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;
import com.openjiuwen.extensions.sys_operation.sandbox.JiuwenBoxSandboxProfile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Verifies the JiuwenBox gateway lifecycle without binding a local HTTP port.
 */
class JiuwenBoxGatewayLifecycleTest {
    private static final String BASE_URL = "http://jiuwenbox.mock:8321";

    private final InMemorySandboxStore store = new InMemorySandboxStore();
    private final SandboxGateway gateway = new SandboxGateway(null, store);
    private final Set<String> isolationKeys = new LinkedHashSet<>();

    @AfterEach
    void releaseTestSandboxes() {
        for (String isolationKey : isolationKeys) {
            if (store.get(isolationKey).isPresent()) {
                assertEquals(StatusCode.SUCCESS.getCode(),
                        gateway.releaseSandbox(isolationKey, "delete").join().code());
            }
        }
        SandboxRegistry.registerLauncher("pre_deploy", PreDeploymentLauncher.class);
        PauseAwarePreDeployLauncher.reset();
    }

    @Test
    void gatewayUsesPhysicalIdsWithinEachIsolationScope() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls));

        gateway.handleRequest(config, shellRequest("session:jiuwenbox:first")).join();
        gateway.handleRequest(config, shellRequest("session:jiuwenbox:first")).join();
        gateway.handleRequest(config, codeRequest("session:jiuwenbox:first")).join();
        gateway.handleRequest(config, shellRequest("session:jiuwenbox:second")).join();
        GatewayResponse released = gateway.releaseSandbox("session:jiuwenbox:first", "delete").join();

        assertEquals(2, createCalls.get());
        assertEquals(
                List.of(
                        "/api/v1/sandboxes/physical-1/exec",
                        "/api/v1/sandboxes/physical-1/exec",
                        "/api/v1/sandboxes/physical-1/exec",
                        "/api/v1/sandboxes/physical-2/exec"),
                pathsForMethod(requests, "POST", "/exec"));
        assertEquals(List.of("/api/v1/sandboxes/physical-1"), pathsForMethod(requests, "DELETE", null));
        assertEquals(StatusCode.SUCCESS.getCode(), released.code());
        assertTrue(requests.stream().noneMatch(request -> request.uri().getPath().contains("session:jiuwenbox")));
    }

    @Test
    void idleEvictionDeletesTheResolvedPhysicalId() throws IOException, InterruptedException {
        List<HttpRequest> requests = new CopyOnWriteArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls));
        config.getLauncherConfig().setIdleTtlSeconds(-1);

        gateway.handleRequest(config, shellRequest("session:idle:first")).join();
        gateway.handleRequest(config, shellRequest("session:idle:second")).join();
        GatewayResponse released = gateway.releaseSandbox("session:idle:second", "delete").join();

        assertEquals(2, createCalls.get());
        assertTrue(awaitDeletePaths(requests, 2, 5, TimeUnit.SECONDS),
                "TTL and the explicit release must both issue their DELETE: "
                        + pathsForMethod(requests, "DELETE", null));
        List<String> deletePaths = pathsForMethod(requests, "DELETE", null);
        assertEquals(2, deletePaths.size(), "each generation must be deleted exactly once: " + deletePaths);
        assertTrue(deletePaths.contains("/api/v1/sandboxes/physical-1"),
                "TTL must delete the first resolved physical id: " + deletePaths);
        assertTrue(deletePaths.contains("/api/v1/sandboxes/physical-2"),
                "the explicit release must delete the second resolved physical id: " + deletePaths);
        assertEquals(StatusCode.SUCCESS.getCode(), released.code());
    }

    @Test
    void configuredSandboxIdSkipsDynamicCreation() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(
                BASE_URL,
                Map.of("sandbox_id", "configured-physical-id"));
        config.getParams().put("_ojw_http_client", mockHttpClient(requests, createCalls));

        GatewayResponse response = gateway.handleRequest(
                config,
                shellRequest("session:configured")).join();

        assertEquals(StatusCode.SUCCESS.getCode(), response.code());
        assertEquals(0, createCalls.get());
        assertEquals(
                List.of("/api/v1/sandboxes/configured-physical-id/exec"),
                pathsForMethod(requests, "POST", "/exec"));
    }

    @Test
    void interruptedDeleteReportsFailureAndCanBeRetried() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls, new AtomicBoolean(true)));
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(config, shellRequest("session:interrupted")).join().code());

        GatewayResponse interrupted = gateway.releaseSandbox("session:interrupted", "delete").join();

        assertEquals(StatusCode.ERROR.getCode(), interrupted.code());
        assertEquals(Boolean.FALSE, interrupted.data());
        assertEquals("mock delete interrupted", interrupted.message());
        assertEquals("physical-1", store.get("session:interrupted").orElseThrow().getSandboxId());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox("session:interrupted", "delete").join().code());
        assertEquals(1, createCalls.get());
        assertEquals(List.of("/api/v1/sandboxes/physical-1", "/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null));
        assertTrue(store.get("session:interrupted").isEmpty());
    }

    @Test
    void pauseThenDeleteUsesRetainedProviderDeleter() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls));
        String isolationKey = "session:pause-delete";
        isolationKeys.add(isolationKey);

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(config, shellRequest(isolationKey)).join().code());
        assertTrue(pathsForMethod(requests, "DELETE", null).isEmpty());

        GatewayResponse paused = gateway.releaseSandbox(isolationKey, "pause").join();
        assertEquals(StatusCode.SUCCESS.getCode(), paused.code());
        assertEquals(Boolean.TRUE, paused.data());
        assertTrue(pathsForMethod(requests, "DELETE", null).isEmpty(),
                "a successful pause must not issue a physical DELETE");
        assertEquals(SandboxStatus.PAUSED, store.get(isolationKey).orElseThrow().getStatus());

        GatewayResponse deleted = gateway.releaseSandbox(isolationKey, "delete").join();
        assertEquals(StatusCode.SUCCESS.getCode(), deleted.code());
        assertEquals(Boolean.TRUE, deleted.data());
        assertEquals(List.of("/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null),
                "delete without resume must use the retained provider capability for physical-1");
        assertTrue(store.get(isolationKey).isEmpty());
    }

    @Test
    void pauseThenTtlUsesRetainedProviderDeleter() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls));
        String isolationKey = "session:pause-ttl";
        isolationKeys.add(isolationKey);

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(config, shellRequest(isolationKey)).join().code());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(isolationKey, "pause").join().code());
        SandboxRecord record = store.get(isolationKey).orElseThrow();
        record.setLastUsedTs(0);
        store.set(isolationKey, record);
        config.getLauncherConfig().setIdleTtlSeconds(1);

        gateway.evictIdle(System.currentTimeMillis() / 1000.0, config).join();

        assertEquals(List.of("/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null),
                "TTL after pause must use the retained provider capability for physical-1");
        assertTrue(store.get(isolationKey).isEmpty());
    }

    @Test
    void endpointOnlyResumeThenDeleteUsesOriginalDeleter() throws IOException, InterruptedException {
        SandboxRegistry.registerLauncher("pre_deploy", PauseAwarePreDeployLauncher.class);
        PauseAwarePreDeployLauncher.reset();
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls));
        String isolationKey = "session:endpoint-resume-delete";
        isolationKeys.add(isolationKey);

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(config, shellRequest(isolationKey)).join().code());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(isolationKey, "pause").join().code());
        assertTrue(PauseAwarePreDeployLauncher.pausedSandboxIds.contains("physical-1"));

        SandboxEndpoint resumed = gateway.getEndpoint(config, isolationKey).join();

        assertEquals("physical-1", resumed.sandboxId());
        assertTrue(PauseAwarePreDeployLauncher.resumedSandboxIds.contains("physical-1"),
                "getEndpoint must resume the paused physical sandbox");
        assertEquals(1, createCalls.get(), "endpoint-only resume must not construct a new provider/sandbox");
        assertEquals(SandboxStatus.RUNNING, store.get(isolationKey).orElseThrow().getStatus());

        GatewayResponse deleted = gateway.releaseSandbox(isolationKey, "delete").join();
        assertEquals(StatusCode.SUCCESS.getCode(), deleted.code());
        assertEquals(List.of("/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null),
                "the retained deleter must survive an endpoint-only resume without a new provider");
        assertTrue(store.get(isolationKey).isEmpty());
    }

    @Test
    void normalRequestAfterPauseResumesAndBuildsNewProvider() throws IOException, InterruptedException {
        SandboxRegistry.registerLauncher("pre_deploy", PauseAwarePreDeployLauncher.class);
        PauseAwarePreDeployLauncher.reset();
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, createCalls));
        String isolationKey = "session:request-resume";
        isolationKeys.add(isolationKey);

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(config, shellRequest(isolationKey)).join().code());
        Object oldProvider = gateway.getOrCreateProvider(config, isolationKey, "shell").join();
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(isolationKey, "pause").join().code());

        Object newProvider = gateway.getOrCreateProvider(config, isolationKey, "shell").join();

        assertNotSame(oldProvider, newProvider,
                "a normal request must not reuse the provider cached before pause");
        assertTrue(PauseAwarePreDeployLauncher.resumedSandboxIds.contains("physical-1"),
                "a normal request must go through the PAUSED -> resume path");
        GatewayResponse response = gateway.handleRequest(config, shellRequest(isolationKey)).join();
        assertEquals(StatusCode.SUCCESS.getCode(), response.code());
        assertEquals(List.of(
                        "/api/v1/sandboxes/physical-1/exec",
                        "/api/v1/sandboxes/physical-1/exec"),
                pathsForMethod(requests, "POST", "/exec"));
    }

    @Test
    void failedDeleteAfterPauseRestoresRecordAndRetainedDeleterForRetry()
            throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger createCalls = new AtomicInteger();
        AtomicBoolean interruptNextDelete = new AtomicBoolean(true);
        SandboxGatewayConfig config = gatewayConfig(
                mockHttpClient(requests, createCalls, interruptNextDelete));
        String isolationKey = "session:pause-delete-retry";
        isolationKeys.add(isolationKey);

        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.handleRequest(config, shellRequest(isolationKey)).join().code());
        assertEquals(StatusCode.SUCCESS.getCode(),
                gateway.releaseSandbox(isolationKey, "pause").join().code());

        GatewayResponse failed = gateway.releaseSandbox(isolationKey, "delete").join();
        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertTrue(store.get(isolationKey).isPresent(),
                "a failed delete must keep the record for retry");
        assertEquals(SandboxStatus.PAUSED, store.get(isolationKey).orElseThrow().getStatus());

        GatewayResponse retried = gateway.releaseSandbox(isolationKey, "delete").join();
        assertEquals(StatusCode.SUCCESS.getCode(), retried.code());
        assertEquals(Boolean.TRUE, retried.data());
        assertEquals(List.of("/api/v1/sandboxes/physical-1", "/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null),
                "the retained deleter must be restored with the record after the failure");
        assertTrue(store.get(isolationKey).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void managedCleanupAfterConfirmedPublicDeleteDoesNotNeedAnotherDeleter(boolean evict)
            throws IOException, InterruptedException {
        List<HttpRequest> requests = new CopyOnWriteArrayList<>();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, new AtomicInteger()));
        String key = "session:public-then-managed:" + evict;
        gateway.handleRequest(config, shellRequest(key)).join();
        SandboxRecord record = store.get(key).orElseThrow();
        gateway.deleteSandbox(record).join();
        assertTrue(store.get(key).isPresent(), "the public helper leaves the managed record in place");

        if (evict) {
            record.setLastUsedTs(0);
            store.set(key, record);
            config.getLauncherConfig().setIdleTtlSeconds(1);
            gateway.evictIdle(System.currentTimeMillis() / 1000.0, config).join();
        } else {
            assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());
        }
        assertTrue(store.get(key).isEmpty());
        assertEquals(List.of("/api/v1/sandboxes/physical-1"), pathsForMethod(requests, "DELETE", null));
    }

    @Test
    void publicDeleteLetsEachUnchangedAliasFinishItsManagedRelease() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(BASE_URL, Map.of("sandbox_id", "shared-pin"));
        config.getParams().put("_ojw_http_client", mockHttpClient(requests, new AtomicInteger()));
        String first = "session:public-alias-one";
        String second = "session:public-alias-two";
        gateway.handleRequest(config, shellRequest(first)).join();
        gateway.handleRequest(config, shellRequest(second)).join();

        gateway.deleteSandbox(store.get(first).orElseThrow()).join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(first, "delete").join().data());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(second, "delete").join().data());
        assertTrue(store.get(first).isEmpty());
        assertTrue(store.get(second).isEmpty());
        assertEquals(List.of("/api/v1/sandboxes/shared-pin"), pathsForMethod(requests, "DELETE", null));
    }

    @Test
    void sameSweepExpiresTwoJiuwenBoxAliasesWithOneWireDelete() throws IOException, InterruptedException {
        List<HttpRequest> requests = new CopyOnWriteArrayList<>();
        AtomicInteger deletes = new AtomicInteger();
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(BASE_URL, Map.of("sandbox_id", "ttl-pin"));
        config.getParams().put("_ojw_http_client", mockHttpClient(
                requests, new AtomicInteger(), () -> deletes.incrementAndGet() > 1));
        List<String> keys = List.of("session:ttl-first", "session:ttl-second");
        for (String key : keys) {
            assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest(key)).join().code());
        }
        for (String key : keys) {
            store.get(key).orElseThrow().setLastUsedTs(0);
        }
        config.getLauncherConfig().setIdleTtlSeconds(1);

        gateway.evictIdle(System.currentTimeMillis() / 1000.0, config).join();

        assertEquals(List.of("/api/v1/sandboxes/ttl-pin"), pathsForMethod(requests, "DELETE", null));
        for (String key : keys) {
            assertTrue(store.get(key).isEmpty(), key);
        }
    }

    @Test
    void releaseAfterExternalRemovalDropsTheExecutableProviderAndReacquiresARecord()
            throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger creates = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, creates));
        String key = "session:absent-with-provider";
        gateway.handleRequest(config, shellRequest(key)).join();
        Object oldProvider = gateway.getOrCreateProvider(config, key, "shell").join();
        assertEquals("physical-1", store.hdel(key).orElseThrow().getSandboxId());

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());
        assertTrue(pathsForMethod(requests, "DELETE", null).isEmpty());
        gateway.handleRequest(config, shellRequest(key)).join();

        assertNotSame(oldProvider, gateway.getOrCreateProvider(config, key, "shell").join());
        assertEquals("physical-2", store.get(key).orElseThrow().getSandboxId());
        assertEquals(List.of("/api/v1/sandboxes/physical-1/exec", "/api/v1/sandboxes/physical-2/exec"),
                pathsForMethod(requests, "POST", "/exec"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepPreservesThePhysicalIdWithoutReusingTheDetachedProvider(boolean pauseFirst)
            throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger creates = new AtomicInteger();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, creates));
        String key = "session:kept-sandbox";
        gateway.handleRequest(config, shellRequest(key)).join();
        Object oldProvider = gateway.getOrCreateProvider(config, key, "shell").join();

        if (pauseFirst) {
            assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "pause").join().data());
        }
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "keep").join().data());
        assertTrue(store.get(key).isEmpty());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "keep").join().data());
        gateway.handleRequest(config, shellRequest(key)).join();

        assertNotSame(oldProvider, gateway.getOrCreateProvider(config, key, "shell").join());
        assertEquals(1, creates.get());
        assertEquals("physical-1", store.get(key).orElseThrow().getSandboxId());
        assertEquals(List.of("/api/v1/sandboxes/physical-1/exec", "/api/v1/sandboxes/physical-1/exec"),
                pathsForMethod(requests, "POST", "/exec"));
        assertTrue(pathsForMethod(requests, "DELETE", null).isEmpty());
    }

    @Test
    void absentKeepAfterFailedPublicDeleteDoesNotPreserveStaleId() throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        AtomicInteger creates = new AtomicInteger();
        String key = "session:absent-keep-lost-provider";
        AtomicBoolean removeOnDelete = new AtomicBoolean(true);
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, creates,
                () -> removeOnDelete.getAndSet(false) && store.hdel(key).isPresent()));
        gateway.handleRequest(config, shellRequest(key)).join();
        SandboxRecord original = store.get(key).orElseThrow();

        assertThrows(CompletionException.class, () -> gateway.deleteSandbox(original).join());
        assertTrue(store.get(key).isEmpty());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "keep").join().data());
        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest(key)).join().code());

        assertEquals("physical-2", store.get(key).orElseThrow().getSandboxId());
        assertEquals(2, creates.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"keep", "pause"})
    void savedIdDoesNotOverrideAReplacementEndpoint(String mode) throws IOException, InterruptedException {
        List<HttpRequest> requests = new ArrayList<>();
        SandboxGatewayConfig config = gatewayConfig(mockHttpClient(requests, new AtomicInteger()));
        String key = "session:replacement-after-" + mode;
        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest(key)).join().code());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, mode).join().data());
        SandboxRecord replacement = store.get(key).orElseGet(() -> new SandboxRecord(
                "replacement", BASE_URL, SandboxStatus.RUNNING, "pre_deploy", "jiuwenbox", "hash"));
        // A pause keeps the same record object: witness alone does not prove that the ID is unchanged.
        replacement.setSandboxId("replacement");
        replacement.setStatus(SandboxStatus.RUNNING);
        store.set(key, replacement);

        assertEquals(StatusCode.SUCCESS.getCode(), gateway.handleRequest(config, shellRequest(key)).join().code());
        assertEquals(List.of("/api/v1/sandboxes/physical-1/exec", "/api/v1/sandboxes/replacement/exec"),
                pathsForMethod(requests, "POST", "/exec"));
        assertEquals("replacement", store.get(key).orElseThrow().getSandboxId());
    }

    @Test
    void copiedPauseRecordKeepsDeletionCapabilityAcrossFailureAndRetry() throws IOException, InterruptedException {
        AbstractSandboxStore copies = new CopyingStore();
        SandboxGateway copyingGateway = new SandboxGateway(null, copies);
        List<HttpRequest> requests = new ArrayList<>();
        SandboxGatewayConfig config = gatewayConfig(
                mockHttpClient(requests, new AtomicInteger(), new AtomicBoolean(true)));
        String key = "session:copied-pause";
        copyingGateway.handleRequest(config, shellRequest(key)).join();
        assertEquals(Boolean.TRUE, copyingGateway.releaseSandbox(key, "pause").join().data());

        GatewayResponse first = copyingGateway.releaseSandbox(key, "delete").join();
        assertEquals(Boolean.FALSE, first.data());
        assertEquals("mock delete interrupted", first.message(), "the retained deleter must reach the service");
        assertEquals(SandboxStatus.PAUSED, copies.get(key).orElseThrow().getStatus());
        assertEquals(Boolean.TRUE, copyingGateway.releaseSandbox(key, "delete").join().data());
        assertTrue(copies.get(key).isEmpty());
        assertEquals(List.of("/api/v1/sandboxes/physical-1", "/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null));
    }

    @Test
    void failedPublicDeleteRestoresTheProviderWhenTheStoreReturnsCopies() throws IOException, InterruptedException {
        AbstractSandboxStore copies = new CopyingStore();
        SandboxGateway copyingGateway = new SandboxGateway(null, copies);
        List<HttpRequest> requests = new ArrayList<>();
        SandboxGatewayConfig config = gatewayConfig(
                mockHttpClient(requests, new AtomicInteger(), new AtomicBoolean(true)));
        String key = "session:copied-public-delete";
        copyingGateway.handleRequest(config, shellRequest(key)).join();
        SandboxRecord snapshot = copies.get(key).orElseThrow();

        assertThrows(CompletionException.class, () -> copyingGateway.deleteSandbox(snapshot).join());
        copyingGateway.deleteSandbox(snapshot).join();
        assertEquals(Boolean.TRUE, copyingGateway.releaseSandbox(key, "delete").join().data());
        assertTrue(copies.get(key).isEmpty());
        assertEquals(List.of("/api/v1/sandboxes/physical-1", "/api/v1/sandboxes/physical-1"),
                pathsForMethod(requests, "DELETE", null));
    }

    /** Models a store which serializes on write and deserializes on read. */
    private static final class CopyingStore extends AbstractSandboxStore {
        private final InMemorySandboxStore records = new InMemorySandboxStore();

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return records.get(key).map(CopyingStore::copy);
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.set(key, copy(record));
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return records.hdel(key).map(CopyingStore::copy);
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            return records.flushdb().stream().map(CopyingStore::copy).toList();
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int ttl, double now) {
            return evictExpired(ttl, now, key -> true);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int ttl, double now, Predicate<String> mayEvict) {
            return records.evictExpired(ttl, now, mayEvict).stream().map(CopyingStore::copy).toList();
        }

        private static SandboxRecord copy(SandboxRecord record) {
            return new SandboxRecord(record.getSandboxId(), record.getBaseUrl(), record.getStatus(),
                    record.getLauncherType(), record.getSandboxType(), record.getContainerConfigHash(),
                    record.getCreatedTs(), record.getLastUsedTs(), record.getMetadata());
        }
    }

    private static SandboxGatewayConfig gatewayConfig(HttpClient httpClient) {
        SandboxGatewayConfig config = JiuwenBoxSandboxProfile.config(BASE_URL);
        config.getParams().put("_ojw_http_client", httpClient);
        return config;
    }

    private GatewayInvokeRequest shellRequest(String isolationKey) {
        isolationKeys.add(isolationKey);
        return GatewayInvokeRequest.builder()
                .opType("shell")
                .method("executeCmd")
                .params(Map.of("command", "echo sandbox-id"))
                .isolationKey(isolationKey)
                .build();
    }

    private GatewayInvokeRequest codeRequest(String isolationKey) {
        isolationKeys.add(isolationKey);
        return GatewayInvokeRequest.builder()
                .opType("code")
                .method("executeCode")
                .params(Map.of("code", "print('shared')", "language", "python"))
                .isolationKey(isolationKey)
                .build();
    }

    private static HttpClient mockHttpClient(List<HttpRequest> requests, AtomicInteger createCalls)
            throws IOException, InterruptedException {
        return mockHttpClient(requests, createCalls, new AtomicBoolean(false));
    }

    private static HttpClient mockHttpClient(List<HttpRequest> requests, AtomicInteger createCalls,
            AtomicBoolean shouldInterruptDelete) throws IOException, InterruptedException {
        return mockHttpClient(requests, createCalls, () -> shouldInterruptDelete.getAndSet(false));
    }

    private static HttpClient mockHttpClient(List<HttpRequest> requests, AtomicInteger createCalls,
            BooleanSupplier shouldInterruptDelete) throws IOException, InterruptedException {
        HttpClient httpClient = mock(HttpClient.class);
        when(httpClient.send(any(HttpRequest.class), any())).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            requests.add(request);
            String path = request.uri().getPath();
            int statusCode = 200;
            String body = "";
            if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path)) {
                int sandboxNumber = createCalls.incrementAndGet();
                statusCode = 201;
                body = "{\"id\":\"physical-" + sandboxNumber + "\"}";
            } else if ("POST".equals(request.method()) && path.endsWith("/exec")) {
                body = "{\"stdout\":\"ok\\n\",\"stderr\":\"\",\"exit_code\":0}";
            } else if ("DELETE".equals(request.method())) {
                if (shouldInterruptDelete.getAsBoolean()) {
                    throw new InterruptedException("mock delete interrupted");
                }
                statusCode = 204;
            } else if ("PUT".equals(request.method()) && "/api/v1/timeout".equals(path)) {
                body = "{}";
            } else {
                throw new AssertionError("Unexpected sandbox request: " + request.method() + " " + path);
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

    private static boolean awaitDeletePaths(
            List<HttpRequest> requests, int expected, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (pathsForMethod(requests, "DELETE", null).size() >= expected) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return pathsForMethod(requests, "DELETE", null).size() >= expected;
            }
        }
        return pathsForMethod(requests, "DELETE", null).size() >= expected;
    }

    private static List<String> pathsForMethod(List<HttpRequest> requests, String method, String pathSuffix) {
        return requests.stream()
                .filter(request -> method.equals(request.method()))
                .map(request -> request.uri().getPath())
                .filter(path -> pathSuffix == null || path.endsWith(pathSuffix))
                .toList();
    }

    /**
     * Pre-deploy launcher that models a real paused state and an observable resume. Launch only
     * resolves the configured service URL; the JiuwenBox provider performs the physical creation.
     */
    public static final class PauseAwarePreDeployLauncher extends SandboxLauncher {
        private static final Set<String> pausedSandboxIds = ConcurrentHashMap.newKeySet();
        private static final List<String> resumedSandboxIds = new CopyOnWriteArrayList<>();

        static void reset() {
            pausedSandboxIds.clear();
            resumedSandboxIds.clear();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            String baseUrl = config.getBaseUrl() != null && !config.getBaseUrl().isBlank()
                    ? config.getBaseUrl()
                    : config.getGatewayUrl();
            return CompletableFuture.completedFuture(new LaunchedSandbox(baseUrl));
        }

        @Override
        public CompletableFuture<Void> pause(String sandboxId) {
            pausedSandboxIds.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> resume(String sandboxId) {
            resumedSandboxIds.add(sandboxId);
            pausedSandboxIds.remove(sandboxId);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            return CompletableFuture.completedFuture(
                    pausedSandboxIds.contains(sandboxId) ? SandboxStatus.PAUSED : SandboxStatus.RUNNING);
        }
    }
}

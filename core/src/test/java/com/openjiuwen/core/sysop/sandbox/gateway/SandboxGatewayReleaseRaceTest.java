/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.PreDeploymentLauncher;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Regressions for the gateway release/create interleaving.
 *
 * <p>A release detaches the known record and deletes it asynchronously. A create that was already
 * on the wire when the release started must not publish its late sandbox afterwards: that would
 * resurrect the generation the caller released. The create must discard the late sandbox and
 * resolve a fresh generation after the release settles, while creates started after the release
 * stay legitimate.</p>
 */
class SandboxGatewayReleaseRaceTest {

    private static final String LAUNCHER = "release-race-launcher";
    private static final String NO_DELETE_LAUNCHER = "release-race-no-delete-launcher";
    private static final String TTL_LAUNCHER = "release-race-ttl-launcher";
    private static final String ENDPOINT_ONLY_LAUNCHER = "release-race-endpoint-only-launcher";
    private static final String RECORDING_LAUNCHER = "release-race-recording-launcher";
    private static final String COHORT_TTL_LAUNCHER = "release-race-cohort-ttl-launcher";
    private static final String SANDBOX_TYPE = "release-race-sandbox";
    private static final String PROVIDER_SANDBOX_TYPE = "release-race-provider-sandbox";
    private static final String MANAGED_DELETION_COHORT_METADATA =
            "_ojw_sandbox_managed_deletion_cohort";
    private static final String PROVIDER_PUBLISHED_ID_METADATA =
            "_ojw_provider_published_sandbox_id";

    private final ThreadPoolExecutor callerExecutor = newCallerExecutor();

    @AfterEach
    void cleanup() {
        callerExecutor.shutdownNow();
        SandboxRegistry.unregisterLauncher(LAUNCHER);
        SandboxRegistry.unregisterLauncher(NO_DELETE_LAUNCHER);
        SandboxRegistry.unregisterLauncher(TTL_LAUNCHER);
        SandboxRegistry.unregisterLauncher(ENDPOINT_ONLY_LAUNCHER);
        SandboxRegistry.unregisterLauncher(RECORDING_LAUNCHER);
        SandboxRegistry.unregisterLauncher(COHORT_TTL_LAUNCHER);
        SandboxRegistry.unregisterProvider(PROVIDER_SANDBOX_TYPE, "shell");
        SandboxRegistry.unregisterProvider(SANDBOX_TYPE, "shell");
        SandboxRegistry.registerLauncher("pre_deploy", PreDeploymentLauncher.class);
        RaceLauncher.reset();
        StatusDetachLauncher.reset();
        SamePinPreDeployLauncher.reset();
        TtlLauncher.reset();
        EndpointOnlyLauncher.reset();
        RecordingDeleteLauncher.reset();
        CohortReleaseLauncher.reset();
        CohortTtlLauncher.reset();
        PreDeployPinLauncher.reset();
        CountingLifecycleProvider.reset();
        GatedLifecycleProvider.reset();
        ThrowingGetterProvider.reset();
        GatedConstructProvider.reset();
        ConstructCountingProvider.reset();
    }

    @Test
    void releaseRejectsLateCreateAndAllowsFreshGeneration() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("race", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdNextLaunch();
        CompletableFuture<LaunchedSandbox> lateCreate = startCreate(gateway, "race");
        assertTrue(RaceLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS),
                "the late create must be in flight before the release starts");

        GatewayResponse release = gateway.releaseSandbox("race", "delete").join();
        assertEquals(Boolean.TRUE, release.data());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("known-A"),
                "the known generation must be released");

        // Let the in-flight launch(B) return after the release has already completed.
        RaceLauncher.releaseHeldLaunch();
        LaunchedSandbox adopted = lateCreate.get(10, TimeUnit.SECONDS);

        assertEquals("sb-2", adopted.sandboxId(),
                "the late create must be discarded and replaced by a fresh generation");
        assertEquals("sb-2", store.get("race").orElseThrow().getSandboxId(),
                "only the fresh generation may be published");
        assertTrue(RaceLauncher.deletedSandboxIds.contains("sb-1"),
                "the discarded late sandbox must be deleted when the launcher supports it");
        assertFalse(RaceLauncher.deletedSandboxIds.contains("sb-2"),
                "the fresh generation must not be deleted");
        assertEquals(2, RaceLauncher.launchCount.get());

        SandboxEndpoint endpoint = gateway.getEndpoint(gatewayConfig(), "race").join();
        assertEquals("sb-2", endpoint.sandboxId(), "later acquisition must reuse the fresh generation");
        assertEquals(2, RaceLauncher.launchCount.get(), "a completed release must not block later reuse");
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty(),
                "the release epoch must be reclaimed after the last in-flight operation");
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty(),
                "completed create attempts must not retain bookkeeping");
    }

    @Test
    void pendingReleaseKeepsLateCreateOutUntilItFinishes() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("pending", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdNextLaunch();
        CompletableFuture<LaunchedSandbox> lateCreate = startCreate(gateway, "pending");
        assertTrue(RaceLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS));

        RaceLauncher.holdDeleteOf("known-A");
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox("pending", "delete");
        assertFalse(release.isDone(), "the release must stay pending until its physical delete finishes");

        RaceLauncher.releaseHeldLaunch();
        assertTrue(RaceLauncher.awaitLateCreateDeleted(5, TimeUnit.SECONDS),
                "the late sandbox must be discarded while the release is still pending");
        assertFalse(lateCreate.isDone(), "the create must wait for the pending release before rebuilding");
        assertTrue(store.get("pending").isEmpty(), "the late sandbox must not publish a record");

        RaceLauncher.releaseHeldDelete();
        assertEquals(Boolean.TRUE, release.join().data());
        LaunchedSandbox adopted = lateCreate.get(10, TimeUnit.SECONDS);

        assertEquals("sb-2", adopted.sandboxId(), "a fresh generation is created after the release");
        assertEquals("sb-2", store.get("pending").orElseThrow().getSandboxId());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("sb-1"));
        assertFalse(RaceLauncher.deletedSandboxIds.contains("sb-2"));
    }

    @Test
    void concurrentColdPinnedPreDeployCreatesDoNotDeleteTheSharedPin() throws Exception {
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        // Register after constructing the gateway: its constructor installs builtin launchers.
        SandboxRegistry.registerLauncher("pre_deploy", SamePinPreDeployLauncher.class);
        SamePinPreDeployLauncher.reset();

        CompletableFuture<SandboxEndpoint> first =
                startEndpoint(gateway, "pin", pinnedPreDeployConfig());
        CompletableFuture<SandboxEndpoint> second =
                startEndpoint(gateway, "pin", pinnedPreDeployConfig());
        assertTrue(SamePinPreDeployLauncher.awaitBothLaunches(5, TimeUnit.SECONDS),
                "both cold endpoints must reach the pinned launcher before either publishes");

        SamePinPreDeployLauncher.releaseLaunches();
        SandboxEndpoint firstEndpoint = first.get(10, TimeUnit.SECONDS);
        SandboxEndpoint secondEndpoint = second.get(10, TimeUnit.SECONDS);

        assertEquals("pinned-X", firstEndpoint.sandboxId());
        assertEquals("pinned-X", secondEndpoint.sandboxId());
        assertEquals("pinned-X", store.get("pin").orElseThrow().getSandboxId());
        assertEquals(2, SamePinPreDeployLauncher.launchCount.get());
        assertEquals(List.of(), SamePinPreDeployLauncher.deletedSandboxIds,
                "a pre-existing record alone must never make a concurrent pinned create delete the shared pin");
    }

    @Test
    void staleCheckStatusCannotWriteBackReleasedRecord() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("status", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.PAUSED, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdCheckStatus(SandboxStatus.RUNNING);
        CompletableFuture<SandboxEndpoint> endpoint = startEndpoint(gateway, "status", gatewayConfig());
        assertTrue(RaceLauncher.awaitStatusEntered(5, TimeUnit.SECONDS));
        assertFalse(endpoint.isDone(), "getEndpoint must wait for the asynchronous status check");

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("status", "delete").join().data());
        RaceLauncher.releaseCheckStatus();

        SandboxEndpoint resolved = endpoint.get(10, TimeUnit.SECONDS);
        assertEquals("sb-1", resolved.sandboxId(),
                "a status result that crosses a release must not write the old record back");
        assertEquals("sb-1", store.get("status").orElseThrow().getSandboxId());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("known-A"));
    }

    @Test
    void staleResumeCannotWriteBackReleasedRecord() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("resume", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.PAUSED, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdCheckStatus(SandboxStatus.PAUSED);
        RaceLauncher.holdResume();
        CompletableFuture<SandboxEndpoint> endpoint = startEndpoint(gateway, "resume", gatewayConfig());
        assertTrue(RaceLauncher.awaitStatusEntered(5, TimeUnit.SECONDS));
        RaceLauncher.releaseCheckStatus();
        assertTrue(RaceLauncher.awaitResumeEntered(5, TimeUnit.SECONDS));

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("resume", "delete").join().data());
        RaceLauncher.releaseResume();

        SandboxEndpoint resolved = endpoint.get(10, TimeUnit.SECONDS);
        assertEquals("sb-1", resolved.sandboxId(),
                "a resume result that crosses a release must not write the old record back");
        assertEquals("sb-1", store.get("resume").orElseThrow().getSandboxId());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("known-A"));
    }

    @Test
    void statusBranchCanDetachPreDeployRecordWithoutPhysicalId() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("no-id", new SandboxRecord(
                null, "http://sandbox", SandboxStatus.PAUSED, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdCheckStatus(SandboxStatus.KILLED);
        CompletableFuture<SandboxEndpoint> endpoint = startEndpoint(gateway, "no-id", gatewayConfig());
        assertTrue(RaceLauncher.awaitStatusEntered(5, TimeUnit.SECONDS));
        RaceLauncher.releaseCheckStatus();

        SandboxEndpoint resolved = endpoint.get(10, TimeUnit.SECONDS);
        assertEquals("sb-1", resolved.sandboxId(),
                "a stale record without a physical id must still be detached and replaced");
        assertEquals("sb-1", store.get("no-id").orElseThrow().getSandboxId());
        assertEquals(1, RaceLauncher.launchCount.get());
    }

    @Test
    void cancellingStatusPathDoesNotLeakOperationBookkeeping() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("cancel", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.PAUSED, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdCheckStatus(SandboxStatus.RUNNING);
        CompletableFuture<SandboxEndpoint> endpoint = gateway.getEndpoint(gatewayConfig(), "cancel");
        assertTrue(RaceLauncher.awaitStatusEntered(5, TimeUnit.SECONDS));
        assertFalse(endpoint.isDone());
        assertTrue(endpoint.cancel(false), "the returned stage must remain independently cancellable");

        RaceLauncher.releaseCheckStatus();
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS),
                "cancelling the returned stage must not leak activeOperations: "
                        + gatewayMap(gateway, "activeOperations"));
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty(),
                "cancelling the returned stage must not leak releaseEpochs");
        assertEquals(SandboxStatus.RUNNING, store.get("cancel").orElseThrow().getStatus(),
                "the internal cleanup stage must still complete the status transition");
    }

    @Test
    void staleStatusCannotDeleteOrOverwriteANewerRecord() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("replaced", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.PAUSED, LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdCheckStatus(SandboxStatus.KILLED);
        CompletableFuture<SandboxEndpoint> endpoint = startEndpoint(gateway, "replaced", gatewayConfig());
        assertTrue(RaceLauncher.awaitStatusEntered(5, TimeUnit.SECONDS));

        SandboxRecord replacement = new SandboxRecord(
                "new-B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash");
        store.set("replaced", replacement);
        RaceLauncher.releaseCheckStatus();

        SandboxEndpoint resolved = endpoint.get(10, TimeUnit.SECONDS);
        assertEquals("new-B", resolved.sandboxId(), "a stale status result must not create over a newer record");
        assertEquals("new-B", store.get("replaced").orElseThrow().getSandboxId(),
                "a stale status result must not delete or overwrite the newer record");
        assertEquals(0, RaceLauncher.launchCount.get(), "the newer record must be reused, not recreated");
    }

    @Test
    void statusDetachAdvancesEpochAndPreventsStaleProviderInstallation() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, StatusDetachLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ConstructCountingProvider.class);
        StatusDetachLauncher.reset();
        ConstructCountingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "status-detach-provider-race";
        store.set(key, new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.PAUSED, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);

        CompletableFuture<Object> firstProvider = CompletableFuture.supplyAsync(
                        () -> {
                            StatusDetachLauncher.markFirstStatusCaller();
                            return gateway.getOrCreateProvider(config, key, "shell");
                        }, callerExecutor)
                .thenCompose(future -> future);
        CompletableFuture<SandboxEndpoint> secondEndpoint = CompletableFuture.supplyAsync(
                        () -> {
                            StatusDetachLauncher.markSecondStatusCaller();
                            return gateway.getEndpoint(config, key);
                        }, callerExecutor)
                .thenCompose(future -> future);
        assertTrue(StatusDetachLauncher.awaitBothStatusChecks(5, TimeUnit.SECONDS),
                "both operations must snapshot PAUSED A before either status result completes");

        StatusDetachLauncher.completeFirstStatus(SandboxStatus.RUNNING);
        assertTrue(StatusDetachLauncher.awaitFirstValidation(5, TimeUnit.SECONDS),
                "T1 must pass the real RUNNING validation before its provider scope is resolved");
        assertFalse(firstProvider.isDone(), "T1 must remain gated before provider construction");
        StatusDetachLauncher.completeSecondStatus(SandboxStatus.KILLED);
        SandboxEndpoint replacement = secondEndpoint.get(10, TimeUnit.SECONDS);

        assertEquals("B", replacement.sandboxId(), "T2 must detach A and publish B");
        assertEquals("B", store.get(key).orElseThrow().getSandboxId());
        assertTrue(gatewayMap(gateway, "providerCache").isEmpty(),
                "T2 endpoint-only replacement must not fill T1's provider slot");

        StatusDetachLauncher.releaseFirstProviderResolution();
        Object resolved = firstProvider.get(10, TimeUnit.SECONDS);

        assertEquals("B", ((SandboxLifecycleProvider) resolved).getSandboxId(),
                "T1 must discard its stale A endpoint and resolve a provider for B");
        assertSame(resolved, gateway.getOrCreateProvider(config, key, "shell").join(),
                "the stale A provider must never remain installed over B's provider");
        assertEquals("B", store.get(key).orElseThrow().getSandboxId(),
                "T1 must not overwrite B's record");
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "releaseEpochs", 5, TimeUnit.SECONDS),
                "the detach epoch must be reclaimed after both tracked operations finish");
    }

    @Test
    void createStartedAfterReleaseIsPublishedNormally() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("after", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash"));

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("after", "delete").join().data());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("known-A"));

        SandboxEndpoint endpoint = gateway.getEndpoint(gatewayConfig(), "after").join();

        assertEquals("sb-1", endpoint.sandboxId(), "a create started after release is a new generation");
        assertEquals("sb-1", store.get("after").orElseThrow().getSandboxId());
        assertEquals(1, RaceLauncher.launchCount.get());
        assertFalse(RaceLauncher.deletedSandboxIds.contains("sb-1"));
    }

    @Test
    void pauseReleaseRestoresOriginalRecordAndDiscardsLateCreate() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash");
        store.set("paused", original);

        RaceLauncher.holdNextLaunch();
        CompletableFuture<LaunchedSandbox> lateCreate = startCreate(gateway, "paused");
        assertTrue(RaceLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("paused", "pause").join().data());

        RaceLauncher.releaseHeldLaunch();
        LaunchedSandbox adopted = lateCreate.get(10, TimeUnit.SECONDS);

        assertEquals("known-A", adopted.sandboxId(),
                "the paused release must resolve the original generation, not the late create");
        assertEquals("known-A", store.get("paused").orElseThrow().getSandboxId());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("sb-1"),
                "the late create must be discarded even when the release only pauses");
        assertFalse(RaceLauncher.deletedSandboxIds.contains("known-A"));
    }

    @Test
    void lateCreateIsNotAdoptedWhenLauncherCannotDeleteIt() throws Exception {
        SandboxRegistry.registerLauncher(NO_DELETE_LAUNCHER, NoDeleteRaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("leak", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, NO_DELETE_LAUNCHER, SANDBOX_TYPE, "hash"));

        RaceLauncher.holdNextLaunch();
        CompletableFuture<LaunchedSandbox> lateCreate =
                startCreate(gateway, "leak", gatewayConfig(NO_DELETE_LAUNCHER));
        assertTrue(RaceLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS));
        // The known record cannot be physically deleted without a lifecycle provider or launcher
        // capability; a keep release is an explicit local boundary and still must not adopt the
        // late sandbox created meanwhile.
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("leak", "keep").join().data());

        RaceLauncher.releaseHeldLaunch();
        LaunchedSandbox adopted = lateCreate.get(10, TimeUnit.SECONDS);

        assertEquals("sb-2", adopted.sandboxId(),
                "a launcher without delete capability must still not resurrect the late create");
        assertEquals("sb-2", store.get("leak").orElseThrow().getSandboxId());
        assertEquals(2, RaceLauncher.launchCount.get());
    }

    @Test
    void preDeployLateCreateIsNeverPhysicallyDiscardedAcrossRelease() throws Exception {
        for (String onStop : List.of("pause", "keep", "delete")) {
            InMemorySandboxStore store = new InMemorySandboxStore();
            SandboxGateway gateway = new SandboxGateway(null, store);
            SandboxRegistry.registerLauncher("pre_deploy", PinnedPreDeployLauncher.class);
            PinnedPreDeployLauncher.reset();
            PinnedPreDeployLauncher.holdNextLaunch();
            store.set("pin-release", new SandboxRecord(
                    "known-A", "http://sandbox", SandboxStatus.RUNNING, "pre_deploy", SANDBOX_TYPE, "hash"));

            CompletableFuture<LaunchedSandbox> lateCreate =
                    startCreate(gateway, "pin-release", pinnedPreDeployConfig());
            assertTrue(PinnedPreDeployLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS),
                    "the pre_deploy launch must be in flight before " + onStop + " release");
            assertEquals(Boolean.TRUE, gateway.releaseSandbox("pin-release", onStop).join().data());
            PinnedPreDeployLauncher.releaseLaunch();

            LaunchedSandbox adopted = lateCreate.get(10, TimeUnit.SECONDS);
            if ("pause".equals(onStop)) {
                assertEquals("known-A", adopted.sandboxId(), "pause must resolve the restored record");
            } else {
                assertEquals("pinned-X", adopted.sandboxId());
            }
            if ("delete".equals(onStop)) {
                assertEquals(List.of("known-A"), PinnedPreDeployLauncher.deletedSandboxIds,
                        "delete may delete only the record release itself owned, never the late pin");
            } else {
                assertEquals(List.of(), PinnedPreDeployLauncher.deletedSandboxIds,
                        onStop + " must not physically delete the pre_deploy pin");
            }
        }
    }

    @Test
    void releaseWithoutKnownRecordRemainsAnExplicitBoundary() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);

        // First create without any persisted ID: the create is still an active operation, so the
        // release must remain an explicit failure and never be mistaken for an idempotent success.
        // The late create remains the only generation.
        RaceLauncher.holdNextLaunch();
        CompletableFuture<LaunchedSandbox> firstCreate = startCreate(gateway, "fresh");
        assertTrue(RaceLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS));

        GatewayResponse release = gateway.releaseSandbox("fresh", "delete").join();
        assertEquals(Boolean.FALSE, release.data());
        assertEquals("Sandbox record not found", release.message());

        RaceLauncher.releaseHeldLaunch();
        LaunchedSandbox adopted = firstCreate.get(10, TimeUnit.SECONDS);

        assertEquals("sb-1", adopted.sandboxId());
        assertEquals("sb-1", store.get("fresh").orElseThrow().getSandboxId(),
                "without a known record the late first create remains the only generation");
        assertEquals(List.of(), RaceLauncher.deletedSandboxIds);
    }

    @Test
    void ttlWithCompletedDeleteWaitsForAcceptedPeerPending() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("A", expiredRecord("A"));
        store.set("B", expiredRecord("B"));
        CompletableFuture<Void> heldBDelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("A", CompletableFuture.completedFuture(null));
        TtlLauncher.deleteFuture("B", heldBDelete);
        CountDownLatch aCallbackEntered = new CountDownLatch(1);
        AtomicReference<CompletableFuture<SandboxEndpoint>> bEndpointFuture = new AtomicReference<>();
        store.afterEviction(() -> {
            store.afterEviction(null);
            // Both keys were accepted and are pending here, before the handoff futures complete.
            // A's endpoint acquisition waits on its own pending; its synchronous continuation then
            // waits for B's real getEndpoint future, which is parked on B's pending barrier.
            CompletableFuture<SandboxEndpoint> aEndpoint = gateway.getEndpoint(ttlConfig(), "A");
            CompletableFuture<SandboxEndpoint> bEndpoint = gateway.getEndpoint(ttlConfig(), "B");
            bEndpointFuture.set(bEndpoint);
            aEndpoint.whenComplete((endpoint, error) -> {
                aCallbackEntered.countDown();
                bEndpoint.join();
            });
        });

        CompletableFuture<Void> eviction = gateway.evictIdle(System.currentTimeMillis() / 1000.0, ttlConfig());
        assertTrue(awaitDeleteCalls(2, 5, TimeUnit.SECONDS),
                "both accepted claims must reach their DELETE calls");
        assertTrue(aCallbackEntered.await(5, TimeUnit.SECONDS),
                "A's synchronous continuation must run on its settlement worker");
        assertNotNull(bEndpointFuture.get(), "B must expose the accepted pending acquisition future");
        assertFalse(bEndpointFuture.get().isDone(), "B must still be pending when A's callback waits");
        assertFalse(eviction.isDone(), "the batch must wait for the delayed peer");
        heldBDelete.complete(null);

        eviction.get(10, TimeUnit.SECONDS);
        assertTrue(bEndpointFuture.get().isDone(), "B's acquisition must finish after its DELETE");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(), "no pending release may remain");
    }

    @Test
    void ttlBatchFailureAfterCommittedClaimSettlesItAndReleasesSlotOnlyPeer() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        ThrowingSlotStore store = new ThrowingSlotStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("A", expiredRecord("A"));
        SandboxRecord freshB = expiredRecord("B");
        freshB.setLastUsedTs(System.currentTimeMillis() / 1000.0);
        store.set("B", freshB);
        store.beforeThrow(() -> assertTrue(
                awaitActiveWorkers(gateway, 2, 5, TimeUnit.SECONDS),
                "B must have been accepted into a worker slot before the batch throws"));

        CompletableFuture<Void> eviction = gateway.evictIdle(System.currentTimeMillis() / 1000.0, ttlConfig());

        CompletionException failure = assertThrows(CompletionException.class,
                () -> eviction.join());
        assertEquals("eviction batch exploded", failure.getCause().getMessage());
        assertTrue(store.get("A").isEmpty(), "the committed claim must still finish its DELETE");
        assertTrue(store.get("B").isPresent(), "the slot-only key must stay for the next sweep");
        assertEquals(List.of("A"), TtlLauncher.deleteCalls);
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "the slot-only key must not leave pending bookkeeping");

        ThreadPoolExecutor workers = (ThreadPoolExecutor) gatewayField(gateway, "evictionWorkers");
        workers.shutdown();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS),
                "the slot-only worker must leave after its empty handoff");
    }

    @Test
    void ttlSkipsKeysWhenExecutionSlotsAreFull() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("A", expiredRecord("A"));
        store.set("B", expiredRecord("B"));
        store.set("C", expiredRecord("C"));
        CompletableFuture<Void> heldA = new CompletableFuture<>();
        CompletableFuture<Void> heldB = new CompletableFuture<>();
        TtlLauncher.deleteFuture("A", heldA);
        TtlLauncher.deleteFuture("B", heldB);

        CompletableFuture<Void> eviction = gateway.evictIdle(System.currentTimeMillis() / 1000.0, ttlConfig());

        assertTrue(awaitDeleteCalls(2, 5, TimeUnit.SECONDS));
        assertFalse(eviction.isDone());
        assertEquals(2, TtlLauncher.deleteCalls.size(), "the third key must not be claimed without a slot");
        assertTrue(store.get("C").isPresent(), "an unaccepted key keeps its record for a later sweep");
        assertFalse(gatewayMap(gateway, "pendingReleases").containsKey("C"),
                "an unaccepted key must not register pending release bookkeeping");

        heldA.complete(null);
        heldB.complete(null);
        eviction.get(10, TimeUnit.SECONDS);
        assertTrue(store.get("A").isEmpty());
        assertTrue(store.get("B").isEmpty());
        assertTrue(store.get("C").isPresent());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void ttlSkipsAllKeysWhenExecutorIsClosed() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("closed", expiredRecord("closed"));
        ThreadPoolExecutor workers = (ThreadPoolExecutor) gatewayField(gateway, "evictionWorkers");
        workers.shutdown();

        gateway.evictIdle(System.currentTimeMillis() / 1000.0, ttlConfig()).join();

        assertTrue(store.get("closed").isPresent());
        assertTrue(TtlLauncher.deleteCalls.isEmpty(), "a rejected slot must not DELETE");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void ttlDeleteFailureDoesNotBlockOtherClaimOrUnrelatedColdCreate() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord failedA = expiredRecord("A");
        store.set("A", failedA);
        store.set("B", expiredRecord("B"));
        CompletableFuture<Void> heldADelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("A", heldADelete);
        TtlLauncher.deleteFuture("B", CompletableFuture.completedFuture(null));

        // No explicit eviction beforehand: this cold create's own sweep must accept A and start
        // its DELETE, but must not wait for that DELETE to finish.
        LaunchedSandbox cold = gateway.createNewSandbox("cold", now(), ttlConfig()).get(5, TimeUnit.SECONDS);
        assertNotNull(cold.sandboxId());
        assertEquals(cold.sandboxId(), store.get("cold").orElseThrow().getSandboxId());
        assertTrue(awaitDeleteCalls(2, 5, TimeUnit.SECONDS),
                "the cold create's sweep must accept and start DELETE for expired A and B");
        assertTrue(awaitPendingKey(gateway, "A", 5, TimeUnit.SECONDS),
                "A must still be pending after the cold create returned");
        assertFalse(heldADelete.isDone(), "the cold create must complete while A's DELETE is pending");

        heldADelete.completeExceptionally(new IllegalStateException("ttl delete failed"));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS),
                "A's failure settlement must clear both sweep pending barriers");
        assertSame(failedA, store.get("A").orElseThrow(),
                "a failed key must be restored for a later retry");
        assertTrue(store.get("B").isEmpty(), "the successful peer must still settle");

        TtlLauncher.deleteFuture("A", CompletableFuture.completedFuture(null));
        GatewayResponse retried = gateway.releaseSandbox("A", "delete").join();
        assertEquals(Boolean.TRUE, retried.data(),
                "the failed key must be retryable through an explicit release");
        assertTrue(store.get("A").isEmpty(), "the failed key must be retryable");
    }

    @Test
    void coldCreateRechecksOwnPendingBeforeLaunching() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("own", expiredRecord("old-own"));
        CompletableFuture<Void> heldDelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("old-own", heldDelete);

        CompletableFuture<LaunchedSandbox> creation = gateway.createNewSandbox("own", now(), ttlConfig());

        assertTrue(awaitPendingKey(gateway, "own", 5, TimeUnit.SECONDS),
                "the sweep must have claimed the expired own record");
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS));
        assertEquals(0, TtlLauncher.launchCount.get(),
                "the launcher must not start while the own-key release is still pending");

        heldDelete.complete(null);
        LaunchedSandbox launched = creation.get(10, TimeUnit.SECONDS);

        assertEquals("sb-ttl-1", launched.sandboxId());
        assertEquals("sb-ttl-1", store.get("own").orElseThrow().getSandboxId());
        assertEquals(1, TtlLauncher.launchCount.get());
    }

    @Test
    void releasePreparationFailureRestoresRecordProvidersAndPendingForRetry() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        RaceLauncher.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("prep-failure", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object originalProvider = gateway.getOrCreateProvider(config, "prep-failure", "shell").join();
        assertNotNull(originalProvider);
        ThrowingGetterProvider.throwOnce();

        GatewayResponse failed = gateway.releaseSandbox("prep-failure", "delete").join();

        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertSame(original, store.get("prep-failure").orElseThrow(),
                "a preparation failure must restore the original record");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "a preparation failure must not leave a pending barrier");
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty(),
                "a preparation failure must not leave a stale epoch");
        assertSame(originalProvider, gateway.getOrCreateProvider(config, "prep-failure", "shell").join(),
                "the detached provider must be restored as the same instance for retry");

        GatewayResponse retried = gateway.releaseSandbox("prep-failure", "delete").join();

        assertEquals(StatusCode.SUCCESS.getCode(), retried.code());
        assertEquals(Boolean.TRUE, retried.data());
        assertEquals(List.of("B"), ThrowingGetterProvider.deletedSandboxIds,
                "the retried release must use the restored provider capability");
        assertTrue(store.get("prep-failure").isEmpty());
    }

    @Test
    void releasePreparationFailureRestoresRetainedDeleter() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        RaceLauncher.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("retained-prep", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, "retained-prep", "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("retained-prep", "pause").join().data());
        Object retained = gatewayMap(gateway, "retainedDeleters").get("retained-prep");
        assertNotNull(retained, "pause must bind a retained deletion capability to the record");
        Object revivedProvider = gateway.getOrCreateProvider(config, "retained-prep", "shell").join();
        ThrowingGetterProvider.throwOnce();

        GatewayResponse failed = gateway.releaseSandbox("retained-prep", "delete").join();

        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertSame(original, store.get("retained-prep").orElseThrow(),
                "a preparation failure must restore the original record");
        assertSame(retained, gatewayMap(gateway, "retainedDeleters").get("retained-prep"),
                "the retained deletion capability must be restored by owner");
        assertSame(revivedProvider, gateway.getOrCreateProvider(config, "retained-prep", "shell").join(),
                "the detached provider must be restored as the same instance");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());
    }

    @Test
    void retainedWitnessFailureAfterDetachParksTargetInsteadOfCreatingPublicGap() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "retained-witness-after-detach";
        SandboxRecord original = providerRecord("A", "http://sandbox");
        store.set(key, original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "pause").join().data());
        assertNotNull(gatewayMap(gateway, "retainedDeleters").get(key));
        store.failNextGenerationRead();
        store.failNextSetFor(key);

        GatewayResponse failed = gateway.releaseSandbox(key, "delete").join();

        assertEquals(Boolean.FALSE, failed.data());
        assertTrue(store.get(key).isEmpty(), "the injected rollback write must fail before commit");
        assertPhysicalRetryParked(gateway, key);
        assertTrue(GatedLifecycleProvider.deleteCalls.isEmpty(),
                "a retained-witness failure before physical handoff must not issue DELETE");
        CompletionException publicFailure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(original).join());
        assertTrue(rootCause(publicFailure).getMessage().contains("already being deleted"),
                "the detached physical target must stay protected while rollback is unresolved");

        GatewayResponse retry = gateway.releaseSandbox(key, "delete").join();

        assertEquals(Boolean.TRUE, retry.data());
        assertTrue(GatedLifecycleProvider.deleteCalls.isEmpty(),
                "an unvalidated retained capability must never become the retry's trusted deleter");
        assertEquals(List.of("A"), RaceLauncher.deletedSandboxIds,
                "with no saved provider, the protected retry must fall back to launcher A exactly once");
        assertTrue(store.get(key).isEmpty());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void explicitRetryAfterWitnessAndRollbackFailuresDeletesOnlyFreshBackendB() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "explicit-retained-a-fresh-b";
        store.set(key, providerRecord("A", "http://backend-a"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "pause").join().data());
        assertNotNull(gatewayMap(gateway, "retainedDeleters").get(key));

        store.set(key, providerRecord("B", "http://backend-b"));
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextGenerationRead();
        store.failNextSetFor(key);

        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "delete").join().data());
        assertPhysicalRetryParked(gateway, key);
        assertEquals(1, store.generationReadFailures(),
                "the scenario must fail while validating the detached retained capability");
        assertTrue(GatedLifecycleProvider.deleteCalls.isEmpty());

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());

        assertEquals(List.of("B"), GatedLifecycleProvider.deleteCalls,
                "the retry must re-resolve saved backend B, never trust detached retained backend A");
        assertEquals(List.of("http://backend-b|B"), GatedLifecycleProvider.deleteTargets,
                "the B id must reach backend B, never retained backend A");
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void retryProviderCapabilityCannotFollowMutableAliasToBackendB() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "retry-frozen-provider-target";
        SandboxRecord mutableAlias = providerRecord("A", "http://backend-a");
        store.set(key, mutableAlias);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextGenerationRead();
        store.failNextSetFor(key);

        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "delete").join().data());
        assertPhysicalRetryParked(gateway, key);
        assertTrue(GatedLifecycleProvider.deleteCalls.isEmpty(),
                "the preparation failure must park A before any physical DELETE");

        mutableAlias.setSandboxId("B");
        mutableAlias.setBaseUrl("http://backend-b");
        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                new IllegalStateException("retry A DELETE failed")));

        GatewayResponse failedRetry = gateway.releaseSandbox(key, "delete").join();

        assertEquals(Boolean.FALSE, failedRetry.data());
        assertSame(mutableAlias, store.get(key).orElseThrow(),
                "the failed retry must restore the mutable alias now naming backend B");
        assertEquals(List.of("http://backend-a|A"), GatedLifecycleProvider.deleteTargets,
                "the retry itself must still send frozen A only to backend A");

        GatewayResponse nextRelease = gateway.releaseSandbox(key, "delete").join();

        assertEquals(Boolean.TRUE, nextRelease.data());
        assertEquals(List.of("http://backend-a|A"), GatedLifecycleProvider.deleteTargets,
                "no restored backend-A capability may send B to backend A");
        assertEquals(List.of("B"), RaceLauncher.deletedSandboxIds,
                "only a deletion capability valid for backend B may settle the moved record");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void ttlRetryAfterWitnessAndRollbackFailuresDeletesOnlyFreshBackendB() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        TtlLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "ttl-retained-a-fresh-b";
        store.set(key, new SandboxRecord("A", "http://backend-a", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, 1);
        gateway.getOrCreateProvider(config, key, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "pause").join().data());
        assertNotNull(gatewayMap(gateway, "retainedDeleters").get(key));

        SandboxRecord backendB = new SandboxRecord("B", "http://backend-b", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(key, backendB);
        gateway.getOrCreateProvider(config, key, "shell").join();
        backendB.setLastUsedTs(0);
        store.set(key, backendB);
        store.failNextGenerationRead();
        store.failNextSetFor(key);

        assertThrows(CompletionException.class, () -> gateway.evictIdle(now(), config).join());
        assertPhysicalRetryParked(gateway, key);
        assertEquals(1, store.generationReadFailures(),
                "the TTL scenario must fail while resolving its retained capability");
        assertTrue(GatedLifecycleProvider.deleteCalls.isEmpty());

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());

        assertEquals(List.of("B"), GatedLifecycleProvider.deleteCalls,
                "the TTL retry must re-resolve saved backend B, never trust retained backend A");
        assertEquals(List.of("http://backend-b|B"), GatedLifecycleProvider.deleteTargets,
                "the TTL retry must send B only to backend B");
        assertTrue(TtlLauncher.deleteCalls.isEmpty());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void ttlJoinedClaimWitnessFailureParksCoherentRetryInsteadOfDroppingClaim() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        TtlLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String ownerKey = "ttl-joined-witness-owner";
        String joinedKey = "ttl-joined-witness-follower";
        store.set(ownerKey, new SandboxRecord("X", "http://sandbox", SandboxStatus.RUNNING,
                TTL_LAUNCHER, SANDBOX_TYPE, "hash"));
        SandboxRecord joined = new SandboxRecord("X", "http://sandbox", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(joinedKey, joined);
        SandboxGatewayConfig config = config(TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, 1);
        gateway.getOrCreateProvider(config, joinedKey, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(joinedKey, "pause").join().data());
        joined.setLastUsedTs(0);
        store.set(joinedKey, joined);
        CompletableFuture<Void> ownerWire = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", ownerWire);
        CompletableFuture<GatewayResponse> ownerRelease = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(awaitCallCount(TtlLauncher.deleteCalls, 1, 5, TimeUnit.SECONDS));
        store.failNextGenerationRead();
        store.failNextSetFor(joinedKey);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), config);
        ownerWire.completeExceptionally(new IllegalStateException("shared DELETE failed"));

        assertEquals(Boolean.FALSE, ownerRelease.get(10, TimeUnit.SECONDS).data());
        assertThrows(CompletionException.class, eviction::join);
        assertEquals(1, store.generationReadFailures(),
                "the joined-claim retained validation must be the injected failure");
        assertPhysicalRetryParked(gateway, joinedKey);
        assertTrue(GatedLifecycleProvider.deleteCalls.isEmpty());

        TtlLauncher.deleteFuture("X", CompletableFuture.completedFuture(null));
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(joinedKey, "delete").join().data());

        assertEquals(List.of("X", "X"), TtlLauncher.deleteCalls,
                "the coherent retry must use its launcher fallback, not an unvalidated retained deleter");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void finishReleaseRestoreFailureStillClearsPendingAndNotifiesWaiters() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("restore-failure", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash"));
        store.failNextSet();
        RaceLauncher.holdPause();

        CompletableFuture<GatewayResponse> release = CompletableFuture.supplyAsync(
                        () -> gateway.releaseSandbox("restore-failure", "pause"), callerExecutor)
                .thenCompose(future -> future);
        assertTrue(RaceLauncher.awaitPauseEntered(5, TimeUnit.SECONDS),
                "the pause must be in flight so a real waiter can attach to the pending barrier");
        // Obtain the actual future from getEndpoint: because the release is already pending, the
        // returned dependent is parked on the release's pending barrier, not merely a task that
        // has not started yet.
        CompletableFuture<SandboxEndpoint> waiter =
                gateway.getEndpoint(gatewayConfig(), "restore-failure");
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey("restore-failure"),
                "the release must still own the pending barrier the waiter attaches to");
        assertFalse(waiter.isDone(),
                "the real waiter must be parked on the pending barrier before the restore write fails");

        RaceLauncher.releasePause();
        GatewayResponse failed = release.get(10, TimeUnit.SECONDS);

        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "a failed finish must still clear its owner pending barrier");
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty(),
                "a failed finish must still clear the applicable epoch");
        SandboxEndpoint recovered = waiter.get(10, TimeUnit.SECONDS);
        assertEquals("sb-1", recovered.sandboxId(),
                "the waiter parked on the failed release must be notified outside the store lock");
        assertEquals("sb-1", store.get("restore-failure").orElseThrow().getSandboxId(),
                "the notified waiter must resolve a fresh generation after the failed restore");

        GatewayResponse retried = gateway.releaseSandbox("restore-failure", "delete").join();
        assertEquals(StatusCode.SUCCESS.getCode(), retried.code());
        assertEquals(Boolean.TRUE, retried.data(),
                "the key must be re-enterable after the finish failure");
    }

    @Test
    void physicalDeleteRestoreFailureParksWaiterUntilFreshRetryDeletesFrozenTarget() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "physical-restore-failure";
        SandboxRecord original = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(key, original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        CompletableFuture<Void> firstDelete = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", firstDelete);

        CompletableFuture<GatewayResponse> firstRelease = gateway.releaseSandbox(key, "delete");
        CompletableFuture<SandboxEndpoint> waiter = gateway.getEndpoint(config, key);
        assertFalse(waiter.isDone(), "the endpoint waiter must attach to the first pending barrier");
        store.failNextSetFor(key);
        firstDelete.completeExceptionally(new IllegalStateException("first DELETE failed"));

        GatewayResponse failed = firstRelease.get(10, TimeUnit.SECONDS);
        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertTrue(store.get(key).isEmpty(), "a throw-before-commit restore must leave the record absent");
        assertPhysicalRetryParked(gateway, key);
        assertFalse(waiter.isDone(), "a failed physical restore must not wake the endpoint waiter");
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "keep").join().data(),
                "keep must not consume a physical retry plan");
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "pause").join().data(),
                "pause must not consume a physical retry plan");
        assertThrows(CompletionException.class, () -> gateway.deleteSandbox(original).join(),
                "public DELETE must not take the unresolved managed target");
        assertEquals(1, GatedLifecycleProvider.deleteCalls.size());

        CompletableFuture<Void> secondDelete = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", secondDelete);
        CompletableFuture<GatewayResponse> retry = gateway.releaseSandbox(key, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 2, 5, TimeUnit.SECONDS),
                "the healthy retry must reach a fresh physical DELETE for frozen A");
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls);
        assertFalse(retry.isDone(), "the retry must remain pending on its held second DELETE");
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "delete").join().data(),
                "an overlapping release without an available plan must not report success");
        assertEquals(0, RaceLauncher.launchCount.get(),
                "no replacement may be created before the physical retry succeeds");
        assertFalse(waiter.isDone());

        secondDelete.complete(null);

        assertEquals(Boolean.TRUE, retry.get(10, TimeUnit.SECONDS).data());
        SandboxEndpoint replacement = waiter.get(10, TimeUnit.SECONDS);
        assertEquals("sb-1", replacement.sandboxId());
        assertEquals("sb-1", store.get(key).orElseThrow().getSandboxId());
        assertEquals(1, RaceLauncher.launchCount.get(),
                "the single waiter must create exactly one replacement");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void providerGetterAndRollbackRestoreFailureExposeRetryOnlyAfterAbandon() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        RaceLauncher.reset();
        ThrowingGetterProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "rollback-restore-failure";
        store.set(key, new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object savedProvider = gateway.getOrCreateProvider(config, key, "shell").join();
        AtomicReference<CompletableFuture<SandboxEndpoint>> waiter = new AtomicReference<>();
        AtomicBoolean overlappingReleaseWasImmediatelyBusy = new AtomicBoolean();
        store.failNextSetFor(key);
        store.beforeNextFailedSet(() -> {
            waiter.set(gateway.getEndpoint(config, key));
            CompletableFuture<GatewayResponse> overlapping = gateway.releaseSandbox(key, "delete");
            overlappingReleaseWasImmediatelyBusy.set(overlapping.isDone()
                    && Boolean.FALSE.equals(overlapping.join().data()));
        });
        ThrowingGetterProvider.throwOnce();

        GatewayResponse failed = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);

        assertEquals(Boolean.FALSE, failed.data());
        assertTrue(overlappingReleaseWasImmediatelyBusy.get(),
                "the plan must stay hidden until the abandoned pre-wire outcome is published");
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty(),
                "the abandoned preparation and its overlap must issue zero wire DELETE");
        assertTrue(store.get(key).isEmpty());
        assertPhysicalRetryParked(gateway, key);
        assertNotNull(waiter.get());
        assertFalse(waiter.get().isDone(), "rollback restore failure must retain the same pending waiter");

        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);

        assertEquals(Boolean.TRUE, retry.data());
        assertEquals(List.of("B"), ThrowingGetterProvider.deletedSandboxIds,
                "the healthy retry must re-resolve and use the saved provider");
        assertEquals("sb-1", waiter.get().get(10, TimeUnit.SECONDS).sandboxId());
        assertEquals(1, RaceLauncher.launchCount.get());
        assertRecoveryBookkeepingDrained(gateway);
        assertNotNull(savedProvider, "the original provider fixture must have been cached before detachment");
    }

    @Test
    void ttlRestoreFailureFailsBatchAndFreesWorkerWithoutNotifyingParkedBarrier() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "ttl-restore-failure";
        store.set(key, expiredRecord("A"));
        CompletableFuture<Void> firstDelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("A", firstDelete);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitCallCount(TtlLauncher.deleteCalls, 1, 5, TimeUnit.SECONDS));
        CompletableFuture<SandboxEndpoint> waiter = gateway.getEndpoint(ttlConfig(), key);
        assertFalse(waiter.isDone());
        store.failNextSetFor(key);
        firstDelete.completeExceptionally(new IllegalStateException("TTL DELETE failed"));

        CompletionException batchFailure = assertThrows(CompletionException.class, eviction::join);
        assertEquals("TTL DELETE failed", batchFailure.getCause().getMessage());
        assertTrue(store.get(key).isEmpty());
        assertPhysicalRetryParked(gateway, key);
        assertFalse(waiter.isDone(), "TTL failure must not complete the parked pending barrier");
        assertTrue(awaitEvictionWorkersIdle(gateway, 5, TimeUnit.SECONDS),
                "the failed TTL claim must release its eviction worker");

        TtlLauncher.deleteFuture("A", CompletableFuture.completedFuture(null));
        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);

        assertEquals(Boolean.TRUE, retry.data());
        assertEquals(List.of("A", "A"), TtlLauncher.deleteCalls);
        assertEquals("sb-ttl-1", waiter.get(10, TimeUnit.SECONDS).sandboxId());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void repeatedPhysicalRestoreFailureReParksSameBarrierWithoutJoiningFailedAttempt() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "repeat-restore-failure";
        store.set(key, new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();

        for (int attempt = 1; attempt <= 2; attempt++) {
            store.failNextSetFor(key);
            GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                    new IllegalStateException("DELETE failed " + attempt)));
            GatewayResponse failed = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);
            assertEquals(Boolean.FALSE, failed.data());
            assertPhysicalRetryParked(gateway, key);
            assertEquals(attempt, GatedLifecycleProvider.deleteCalls.size(),
                    "each retry must register a fresh physical attempt");
        }
        CompletableFuture<?> parkedBarrier = (CompletableFuture<?>) gatewayMap(gateway, "pendingReleases").get(key);
        CompletableFuture<SandboxEndpoint> waiter = gateway.getEndpoint(config, key);
        assertFalse(waiter.isDone());

        store.failNextSetFor(key);
        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                new IllegalStateException("DELETE failed 3")));
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "delete").join().data());
        assertSame(parkedBarrier, gatewayMap(gateway, "pendingReleases").get(key),
                "a failed retry must re-park the exact original barrier");
        assertFalse(waiter.isDone());

        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.completedFuture(null));
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());
        assertEquals("sb-1", waiter.get(10, TimeUnit.SECONDS).sandboxId());
        assertEquals(4, GatedLifecycleProvider.deleteCalls.size());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void committedThenThrownRestoreIsDetachedByExactWitnessBeforeRetry() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "committed-restore-failure";
        SandboxRecord original = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(key, original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextSetAfterCommitFor(key);
        GatedLifecycleProvider.deleteFuture("A",
                CompletableFuture.failedFuture(new IllegalStateException("first DELETE failed")));

        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "delete").join().data());
        assertSame(original, store.get(key).orElseThrow(),
                "the custom store must really exercise write-before-throw");
        assertPhysicalRetryParked(gateway, key);
        CompletableFuture<SandboxEndpoint> waiter = gateway.getEndpoint(config, key);
        assertFalse(waiter.isDone(), "a resident record must remain behind the parked barrier");

        CompletableFuture<Void> secondDelete = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", secondDelete);
        CompletableFuture<GatewayResponse> retry = gateway.releaseSandbox(key, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 2, 5, TimeUnit.SECONDS));
        assertTrue(store.get(key).isEmpty(),
                "the retry must detach the exact restored witness before deleting A again");
        assertFalse(waiter.isDone());

        secondDelete.complete(null);

        assertEquals(Boolean.TRUE, retry.get(10, TimeUnit.SECONDS).data());
        assertEquals("sb-1", waiter.get(10, TimeUnit.SECONDS).sandboxId(),
                "a successful retry must never wake the waiter onto deleted resident A");
        assertEquals("sb-1", store.get(key).orElseThrow().getSandboxId());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void successfulPhysicalRetryStoreFailureReParksForLocalCleanupOnly() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "successful-retry-terminal-read-failure";
        store.set(key, new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextSetFor(key);
        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                new IllegalStateException("first DELETE failed")));
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(key, "delete").join().data());
        assertPhysicalRetryParked(gateway, key);
        CompletableFuture<SandboxEndpoint> waiter = gateway.getEndpoint(config, key);
        assertFalse(waiter.isDone());

        CompletableFuture<Void> successfulRetry = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", successfulRetry);
        CompletableFuture<GatewayResponse> retry = gateway.releaseSandbox(key, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 2, 5, TimeUnit.SECONDS));
        store.failNextGetFor(key);
        successfulRetry.complete(null);

        GatewayResponse terminalFailure = retry.get(10, TimeUnit.SECONDS);
        assertEquals(Boolean.FALSE, terminalFailure.data());
        assertEquals("get failed", terminalFailure.message());
        assertPhysicalRetryParked(gateway, key);
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls);
        assertFalse(waiter.isDone(), "a terminal read failure must not wake waiters onto deleted A");

        GatewayResponse localCleanup = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);

        assertEquals(Boolean.TRUE, localCleanup.data());
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls,
                "a confirmed physical success must retry only exact-resident local cleanup");
        assertEquals("sb-1", waiter.get(10, TimeUnit.SECONDS).sandboxId(),
                "the released waiter must resolve a fresh generation, never deleted A");
        assertEquals("sb-1", store.get(key).orElseThrow().getSandboxId());
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void parkedRetryJoinsLiveAliasAttemptWithoutAnotherDelete() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String ownerKey = "parked-retry-owner";
        String aliasKey = "parked-retry-alias";
        SandboxRecord shared = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(ownerKey, shared);
        store.set(aliasKey, shared);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, ownerKey, "shell").join();
        gateway.getOrCreateProvider(config, aliasKey, "shell").join();
        store.failNextSetFor(ownerKey);
        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                new IllegalStateException("owner DELETE failed")));
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(ownerKey, "delete").join().data());
        assertPhysicalRetryParked(gateway, ownerKey);

        CompletableFuture<Void> aliasWire = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", aliasWire);
        CompletableFuture<GatewayResponse> aliasRelease = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 2, 5, TimeUnit.SECONDS));
        CompletableFuture<GatewayResponse> parkedRetry = gateway.releaseSandbox(ownerKey, "delete");
        assertFalse(parkedRetry.isDone(), "the parked retry must observe the live alias outcome");
        assertEquals(2, GatedLifecycleProvider.deleteCalls.size(),
                "activating the parked retry must not overwrite or invoke the live alias attempt");

        aliasWire.complete(null);

        assertEquals(Boolean.TRUE, aliasRelease.get(10, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, parkedRetry.get(10, TimeUnit.SECONDS).data());
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls,
                "the failed owner and successful alias are the only physical invocations");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void retryActivationFailureAfterAliasSuccessPreservesLocalOnlyOutcome() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String ownerKey = "completed-alias-retry-owner";
        String aliasKey = "completed-alias-retry-alias";
        SandboxRecord shared = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(ownerKey, shared);
        store.set(aliasKey, shared);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, ownerKey, "shell").join();
        gateway.getOrCreateProvider(config, aliasKey, "shell").join();
        store.failNextSetFor(ownerKey);
        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                new IllegalStateException("owner DELETE failed")));
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(ownerKey, "delete").join().data());
        assertPhysicalRetryParked(gateway, ownerKey);

        CompletableFuture<Void> aliasWire = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", aliasWire);
        CompletableFuture<GatewayResponse> aliasRelease = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 2, 5, TimeUnit.SECONDS));
        Object aliasAttempt = managedDeletionValues(gateway).get(0);
        @SuppressWarnings("unchecked")
        CompletableFuture<Void> aliasOutcome =
                (CompletableFuture<Void>) invokeNoArg(aliasAttempt, "outcome");
        CountDownLatch aliasOutcomeObserved = new CountDownLatch(1);
        CountDownLatch allowAliasFinish = new CountDownLatch(1);
        aliasOutcome.whenComplete((unused, error) -> {
            aliasOutcomeObserved.countDown();
            try {
                if (!allowAliasFinish.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("alias completion was not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("alias completion interrupted", exception);
            }
        });
        CompletableFuture.runAsync(() -> aliasWire.complete(null), callerExecutor);
        assertTrue(aliasOutcomeObserved.await(5, TimeUnit.SECONDS),
                "the alias outcome must be successfully published while its registration is still live");
        assertTrue(aliasOutcome.isDone() && !aliasOutcome.isCompletedExceptionally());
        assertFalse(aliasRelease.isDone(), "the outcome callback must hold the alias before retirement");
        store.failNextGetFor(ownerKey);

        GatewayResponse failedActivation = gateway.releaseSandbox(ownerKey, "delete").join();

        assertEquals(Boolean.FALSE, failedActivation.data());
        assertEquals("get failed", failedActivation.message());
        Object parked = gatewayMap(gateway, "releaseRetryPlans").get(ownerKey);
        assertNotNull(parked);
        boolean preservedSuccess = (boolean) invokeNoArg(parked, "hasPhysicalDeletionSucceeded");
        allowAliasFinish.countDown();
        assertEquals(Boolean.TRUE, aliasRelease.get(10, TimeUnit.SECONDS).data());

        GatewayResponse localCleanup = gateway.releaseSandbox(ownerKey, "delete").join();

        assertEquals(Boolean.TRUE, localCleanup.data());
        assertTrue(preservedSuccess,
                "a read failure after joining a completed success must retain the success marker");
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls,
                "the next activation must perform local cleanup only, never a third DELETE");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void retryActivationFailureObservesAliasThatSucceedsAfterRetirement() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String ownerKey = "live-alias-activation-owner";
        String aliasKey = "live-alias-activation-alias";
        SandboxRecord shared = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(ownerKey, shared);
        store.set(aliasKey, shared);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, ownerKey, "shell").join();
        gateway.getOrCreateProvider(config, aliasKey, "shell").join();
        store.failNextSetFor(ownerKey);
        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.failedFuture(
                new IllegalStateException("owner DELETE failed")));
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(ownerKey, "delete").join().data());
        assertPhysicalRetryParked(gateway, ownerKey);

        CompletableFuture<Void> aliasWire = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", aliasWire);
        CompletableFuture<GatewayResponse> aliasRelease = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 2, 5, TimeUnit.SECONDS));
        store.failNextGetFor(ownerKey);

        GatewayResponse failedActivation = gateway.releaseSandbox(ownerKey, "delete").join();

        assertEquals(Boolean.FALSE, failedActivation.data());
        assertEquals("get failed", failedActivation.message());
        assertFalse(aliasWire.isDone(), "the joined alias outcome must still be live at activation failure");
        assertTrue(gatewayMap(gateway, "releaseRetryPlans").containsKey(ownerKey));
        assertEquals(1, gatewayMap(gateway, "managedDeletions").size(),
                "only the alias remains enrolled; the failed retry must not retain a ticket");

        Object savedOutcomePlan = takeReleaseRetryPlan(gateway, ownerKey);
        assertNotNull(savedOutcomePlan, "the failed activation must expose its saved alias outcome");
        aliasWire.complete(null);
        assertEquals(Boolean.TRUE, aliasRelease.get(10, TimeUnit.SECONDS).data());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS),
                "the alias must retire before the next parked retry");

        GatewayResponse localCleanup = releaseAfterSavedSuccessExposeWindow(
                gateway, ownerKey, savedOutcomePlan);

        assertEquals(Boolean.TRUE, localCleanup.data());
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls,
                "a completed saved success must be authoritative at expose and claim, never a third DELETE");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void initialRollbackFailureObservesJoinedAliasSuccessWithoutRetainedTicket() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String ownerKey = "live-alias-rollback-owner";
        String followerKey = "live-alias-rollback-follower";
        SandboxRecord shared = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(ownerKey, shared);
        store.set(followerKey, shared);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, ownerKey, "shell").join();
        gateway.getOrCreateProvider(config, followerKey, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(followerKey, "pause").join().data());
        assertNotNull(gatewayMap(gateway, "retainedDeleters").get(followerKey));

        CompletableFuture<Void> ownerWire = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", ownerWire);
        CompletableFuture<GatewayResponse> ownerRelease = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 1, 5, TimeUnit.SECONDS));
        store.failNextGenerationRead();
        store.failNextSetFor(followerKey);

        GatewayResponse failedFollower = gateway.releaseSandbox(followerKey, "delete").join();

        assertEquals(Boolean.FALSE, failedFollower.data());
        assertFalse(ownerWire.isDone(), "the owner's joined outcome must still be live");
        assertTrue(gatewayMap(gateway, "releaseRetryPlans").containsKey(followerKey));
        assertEquals(1, gatewayMap(gateway, "managedDeletions").size(),
                "rollback must retire only the follower registration, not the live owner");

        Object savedOutcomePlan = takeReleaseRetryPlan(gateway, followerKey);
        assertNotNull(savedOutcomePlan, "initial rollback must expose its saved joined outcome");
        ownerWire.complete(null);
        assertEquals(Boolean.TRUE, ownerRelease.get(10, TimeUnit.SECONDS).data());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));

        GatewayResponse localCleanup = releaseAfterSavedSuccessClaimWindow(
                gateway, followerKey, savedOutcomePlan);

        assertEquals(Boolean.TRUE, localCleanup.data());
        assertEquals(List.of("A"), GatedLifecycleProvider.deleteCalls,
                "initial rollback must claim the saved success locally without another provider DELETE");
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(),
                "initial rollback must not route a second physical DELETE through launcher fallback");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void initialRollbackFailureLiveObserverPublishesJoinedAliasSuccess() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String ownerKey = "live-alias-observer-owner";
        String followerKey = "live-alias-observer-follower";
        SandboxRecord shared = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(ownerKey, shared);
        store.set(followerKey, shared);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, ownerKey, "shell").join();
        gateway.getOrCreateProvider(config, followerKey, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(followerKey, "pause").join().data());
        assertNotNull(gatewayMap(gateway, "retainedDeleters").get(followerKey));

        CompletableFuture<Void> ownerWire = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", ownerWire);
        CompletableFuture<GatewayResponse> ownerRelease = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 1, 5, TimeUnit.SECONDS));
        store.failNextGenerationRead();
        store.failNextSetFor(followerKey);
        assertEquals(Boolean.FALSE, gateway.releaseSandbox(followerKey, "delete").join().data());
        Object parked = gatewayMap(gateway, "releaseRetryPlans").get(followerKey);
        assertNotNull(parked);
        assertFalse((boolean) invokeNoArg(parked, "hasPhysicalDeletionSucceeded"),
                "the still-live joined outcome must not be marked successful early");

        ownerWire.complete(null);
        assertEquals(Boolean.TRUE, ownerRelease.get(10, TimeUnit.SECONDS).data());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        Object observed = gatewayMap(gateway, "releaseRetryPlans").get(followerKey);
        assertNotNull(observed);
        assertTrue((boolean) invokeNoArg(observed, "hasPhysicalDeletionSucceeded"),
                "the live outcome observer must publish success while the plan remains parked");

        GatewayResponse localCleanup = gateway.releaseSandbox(followerKey, "delete").join();

        assertEquals(Boolean.TRUE, localCleanup.data());
        assertEquals(List.of("A"), GatedLifecycleProvider.deleteCalls);
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(),
                "the observed live success must settle locally without launcher fallback");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void witnessAndRollbackFailuresParkTargetWithSavedProvider() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "pre-wire-witness-rollback-failure";
        SandboxRecord original = providerRecord("A", "http://sandbox");
        store.set(key, original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        gateway.deleteSandbox(original).join();
        assertEquals(1, GatePublishingProvider.deleteCount("A"));
        gateway.getOrCreateProvider(config, key, "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "pause").join().data());
        assertNotNull(gatewayMap(gateway, "retainedDeleters").get(key));
        Object savedProvider = gateway.getOrCreateProvider(config, key, "shell").join();
        store.failGenerationReadAfter(1);
        store.failNextSetFor(key);

        GatewayResponse failed = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);

        assertEquals(Boolean.FALSE, failed.data());
        assertPhysicalRetryParked(gateway, key);
        assertEquals(1, store.generationReadFailures(),
                "the retained witness must fail after the proof-local ticket is registered");
        Object plan = gatewayMap(gateway, "releaseRetryPlans").get(key);
        assertTrue((boolean) invokeNoArg(plan, "hasPhysicalDeletionSucceeded"),
                "proof-local success must survive abandonment without a completed future");
        Map<?, ?> savedProviders = (Map<?, ?>) invokeNoArg(plan, "removedProviders");
        assertTrue(savedProviders.containsValue(savedProvider),
                "providers must be detached and saved before the fallible witness evaluation");
        CompletionException publicFailure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(original).join());
        assertTrue(rootCause(publicFailure).getMessage().contains("already being deleted"),
                "the parked pre-wire plan must keep its physical target reserved");
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "neither the abandoned preparation nor competing public DELETE may reach the wire");

        GatewayResponse localCleanup = gateway.releaseSandbox(key, "delete").join();

        assertEquals(Boolean.TRUE, localCleanup.data());
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "the proof-local ticket is known success even when abandonment never completes its future");
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void retryWithSavedDeleterSkipsFailingProviderGetter() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        RaceLauncher.reset();
        GatedLifecycleProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "retry-reuses-saved-deleter";
        store.set(key, new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        CompletableFuture<Void> firstWire = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("A", firstWire);
        CompletableFuture<GatewayResponse> firstRelease = gateway.releaseSandbox(key, "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 1, 5, TimeUnit.SECONDS));
        GatedLifecycleProvider.failNextGetter();
        store.failNextSetFor(key);
        firstWire.completeExceptionally(new IllegalStateException("first DELETE failed"));
        assertEquals(Boolean.FALSE, firstRelease.get(10, TimeUnit.SECONDS).data());
        assertPhysicalRetryParked(gateway, key);

        GatedLifecycleProvider.deleteFuture("A", CompletableFuture.completedFuture(null));
        GatewayResponse retry = gateway.releaseSandbox(key, "delete").get(10, TimeUnit.SECONDS);

        assertEquals(Boolean.TRUE, retry.data(),
                "a non-null plan deleter must be reused without re-entering saved-provider getters");
        assertEquals(List.of("A", "A"), GatedLifecycleProvider.deleteCalls);
        assertRecoveryBookkeepingDrained(gateway);
    }

    @Test
    void sameValueReplacementRecordDoesNotInheritRetainedProviderDeleter() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        RaceLauncher.reset();
        CountingLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("same-value", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        assertNotNull(gateway.getOrCreateProvider(config, "same-value", "shell").join());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("same-value", "pause").join().data());
        SandboxRecord paused = store.get("same-value").orElseThrow();

        // A new instance carrying exactly the same values (status, timestamps, metadata, ...) is
        // still a different generation: the capability is bound to the original instance, not to
        // equal field values.
        SandboxRecord replacement = new SandboxRecord(
                paused.getSandboxId(), paused.getBaseUrl(), paused.getStatus(),
                paused.getLauncherType(), paused.getSandboxType(), paused.getContainerConfigHash(),
                paused.getCreatedTs(), paused.getLastUsedTs(), new LinkedHashMap<>(paused.getMetadata()));
        assertNotSame(paused, replacement);
        assertEquals(paused.getSandboxId(), replacement.getSandboxId());
        assertEquals(paused.getBaseUrl(), replacement.getBaseUrl());
        assertEquals(paused.getStatus(), replacement.getStatus());
        assertEquals(paused.getLauncherType(), replacement.getLauncherType());
        assertEquals(paused.getSandboxType(), replacement.getSandboxType());
        assertEquals(paused.getContainerConfigHash(), replacement.getContainerConfigHash());
        assertEquals(paused.getCreatedTs(), replacement.getCreatedTs());
        assertEquals(paused.getLastUsedTs(), replacement.getLastUsedTs());
        assertEquals(paused.getMetadata(), replacement.getMetadata());
        store.set("same-value", replacement);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("same-value", "delete").join().data());

        assertTrue(CountingLifecycleProvider.deleteCalls.isEmpty(),
                "a new record instance with identical values must not inherit the old capability");
        assertEquals(List.of("B"), RaceLauncher.deletedSandboxIds,
                "the replacement record must be deleted through the launcher");
    }

    @Test
    void publicDeleteHelperDoesNotConsumeRetainedPauseDeleter() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        RaceLauncher.reset();
        CountingLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("helper-retained", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        assertNotNull(gateway.getOrCreateProvider(config, "helper-retained", "shell").join());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("helper-retained", "pause").join().data());

        gateway.deleteSandbox(original).join();

        assertTrue(CountingLifecycleProvider.deleteCalls.isEmpty(),
                "the public helper must not consume the managed retained capability");
        assertEquals(List.of("B"), RaceLauncher.deletedSandboxIds);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("helper-retained", "delete").join().data());
        assertEquals(List.of("B"), CountingLifecycleProvider.deleteCalls,
                "the managed release must still use the retained capability after the helper call");
        assertTrue(store.get("helper-retained").isEmpty());
    }

    @Test
    void releaseOfKnownIdWithoutDeleterFailsAndKeepsRecord() {
        SandboxRegistry.registerLauncher(NO_DELETE_LAUNCHER, NoDeleteRaceLauncher.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord record = new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, NO_DELETE_LAUNCHER, SANDBOX_TYPE, "hash");
        store.set("no-capability", record);

        GatewayResponse release = gateway.releaseSandbox("no-capability", "delete").join();

        assertEquals(StatusCode.ERROR.getCode(), release.code());
        assertEquals(Boolean.FALSE, release.data());
        assertTrue(String.valueOf(release.message()).contains("known-A"),
                "the failure must identify the physical id: " + release.message());
        assertTrue(String.valueOf(release.message()).contains("no-capability"),
                "the failure must identify the isolation key: " + release.message());
        assertSame(record, store.get("no-capability").orElseThrow(),
                "a known id without a real deleter must keep the record for retry");
    }

    @Test
    void successfulPauseDoesNotIssueDelete() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("pause-no-delete", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash"));

        GatewayResponse paused = gateway.releaseSandbox("pause-no-delete", "pause").join();

        assertEquals(Boolean.TRUE, paused.data());
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(), "pause must not call launcher delete");
        assertEquals(SandboxStatus.PAUSED, store.get("pause-no-delete").orElseThrow().getStatus());
    }

    @Test
    void keepDiscardsRetainedProviderDeleter() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        RaceLauncher.reset();
        CountingLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("retained-keep", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, null);
        assertNotNull(gateway.getOrCreateProvider(config, "retained-keep", "shell").join());

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("retained-keep", "pause").join().data());
        assertTrue(gatewayMap(gateway, "retainedDeleters").containsKey("retained-keep"),
                "pause must retain the provider deletion capability");
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("retained-keep", "keep").join().data());
        assertTrue(store.get("retained-keep").isEmpty());
        assertFalse(gatewayMap(gateway, "retainedDeleters").containsKey("retained-keep"),
                "keep must directly discard the retained provider capability");

        SandboxRecord sameGeneration = new SandboxRecord(
                original.getSandboxId(), original.getBaseUrl(), SandboxStatus.RUNNING,
                original.getLauncherType(), original.getSandboxType(), original.getContainerConfigHash(),
                original.getCreatedTs(), now(), Map.of());
        store.set("retained-keep", sameGeneration);
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("retained-keep", "delete").join().data());

        assertTrue(CountingLifecycleProvider.deleteCalls.isEmpty(),
                "keep must discard the paused provider capability, not restore it");
        assertEquals(List.of("B"), RaceLauncher.deletedSandboxIds,
                "the new identical record must be deleted through the launcher");
    }

    @Test
    void generationChangeDropsRetainedProviderDeleter() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        RaceLauncher.reset();
        CountingLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("retained-generation", new SandboxRecord(
                "B", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, null);
        assertNotNull(gateway.getOrCreateProvider(config, "retained-generation", "shell").join());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("retained-generation", "pause").join().data());

        SandboxRecord replacement = new SandboxRecord(
                "new-C", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("retained-generation", replacement);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("retained-generation", "delete").join().data());

        assertTrue(CountingLifecycleProvider.deleteCalls.isEmpty(),
                "an old paused capability must never act on a new record generation");
        assertEquals(List.of("new-C"), RaceLauncher.deletedSandboxIds);
        assertTrue(store.get("retained-generation").isEmpty());
    }

    @Test
    void publicDeleteCannotEvictProviderBetweenGateCheckAndPublication() throws Exception {
        SandboxRegistry.registerLauncher(RECORDING_LAUNCHER, RecordingDeleteLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        GatePublishingProvider.reset();
        RecordingDeleteLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord recordA = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, RECORDING_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("publish-delete", recordA);
        SandboxGatewayConfig config = config(RECORDING_LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, "publish-delete", "shell").join();
        assertEquals("A", ((SandboxLifecycleProvider) provider).getSandboxId());

        CompletableFuture<Boolean> publication = CompletableFuture.supplyAsync(
                () -> GatePublishingProvider.instance().publish("B"), callerExecutor);
        assertTrue(GatePublishingProvider.awaitPublishActionEntered(5, TimeUnit.SECONDS),
                "the publication gate must have validated the provider and entered publishAction");

        AtomicReference<Thread> publicDeleteThread = new AtomicReference<>();
        CompletableFuture<Void> publicDelete = CompletableFuture.runAsync(() -> {
            publicDeleteThread.set(Thread.currentThread());
            gateway.deleteSandbox(recordA).join();
        }, callerExecutor);
        assertTrue(awaitThreadBlocked(publicDeleteThread, 5, TimeUnit.SECONDS),
                "the public delete must be waiting for the publication gate's store critical section");
        assertFalse(GatePublishingProvider.awaitProviderDelete(300, TimeUnit.MILLISECONDS),
                "the public delete must not detach the provider between the gate check and publishAction");

        GatePublishingProvider.releasePublishAction();
        assertEquals(Boolean.TRUE, publication.get(10, TimeUnit.SECONDS));
        assertEquals("B", store.get("publish-delete").orElseThrow().getSandboxId());
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(provider),
                "the provider that published B must remain cached and capable of reclaiming it");
        publicDelete.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("A"), RecordingDeleteLauncher.deletedSandboxIds,
                "the public helper must submit the id captured on entry, never the published B");

        GatewayResponse released = gateway.releaseSandbox("publish-delete", "delete").join();
        assertEquals(Boolean.TRUE, released.data(),
                "release must still reclaim B through its cached provider: " + released.message());
        assertEquals(List.of("B"), GatePublishingProvider.deletedSandboxIds,
                "release must reclaim the published B through the provider that published it");
        assertEquals(List.of("A"), RecordingDeleteLauncher.deletedSandboxIds,
                "only the managed release may delete the newly published generation");
        assertTrue(store.get("publish-delete").isEmpty());
    }

    @Test
    void endpointOnlyLauncherExplicitReleaseWithBlankIdUsesLauncherDelete() {
        SandboxRegistry.registerLauncher(ENDPOINT_ONLY_LAUNCHER, EndpointOnlyLauncher.class);
        for (String sandboxId : new String[] {"", "   ", null}) {
            EndpointOnlyLauncher.reset();
            InMemorySandboxStore store = new InMemorySandboxStore();
            SandboxGateway gateway = new SandboxGateway(null, store);
            String key = "endpoint-blank-" + (sandboxId == null ? "null" : sandboxId.length());
            store.set(key, new SandboxRecord(
                    sandboxId, "http://sandbox", SandboxStatus.RUNNING,
                    ENDPOINT_ONLY_LAUNCHER, SANDBOX_TYPE, "hash"));

            GatewayResponse release = gateway.releaseSandbox(key, "delete").join();

            assertEquals(StatusCode.SUCCESS.getCode(), release.code(), "id=" + sandboxId);
            assertEquals(Boolean.TRUE, release.data(), "id=" + sandboxId);
            assertEquals(1, EndpointOnlyLauncher.deletedSandboxIds.size(),
                    "the baseline launcher.delete must be called for a blank id");
            assertEquals(sandboxId, EndpointOnlyLauncher.deletedSandboxIds.get(0),
                    "the launcher must receive the original null/blank id");
            assertTrue(store.get(key).isEmpty());
        }
    }

    @Test
    void endpointOnlyLauncherTtlWithBlankIdUsesLauncherDelete() {
        SandboxRegistry.registerLauncher(ENDPOINT_ONLY_LAUNCHER, EndpointOnlyLauncher.class);
        EndpointOnlyLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord record = new SandboxRecord(
                null, "http://sandbox", SandboxStatus.RUNNING,
                ENDPOINT_ONLY_LAUNCHER, SANDBOX_TYPE, "hash");
        record.setLastUsedTs(0);
        store.set("endpoint-ttl", record);

        gateway.evictIdle(now(), config(ENDPOINT_ONLY_LAUNCHER, SANDBOX_TYPE, 1)).join();

        assertEquals(1, EndpointOnlyLauncher.deletedSandboxIds.size(),
                "TTL must hand a blank id to the launcher's baseline delete");
        assertEquals(null, EndpointOnlyLauncher.deletedSandboxIds.get(0));
        assertTrue(store.get("endpoint-ttl").isEmpty());
    }

    @Test
    void releaseStoreExtractionFailureBecomesErrorResponseAndCanBeRetried() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        ExtractionFailingStore store = new ExtractionFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord record = new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash");
        store.set("extraction-failure", record);
        store.failNextHdel();

        GatewayResponse failed = gateway.releaseSandbox("extraction-failure", "delete").join();

        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertSame(record, store.get("extraction-failure").orElseThrow(),
                "an hdel failure must not synchronously escape or lose the record");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(),
                "no physical DELETE may be issued without a detached record");

        GatewayResponse retried = gateway.releaseSandbox("extraction-failure", "delete").join();
        assertEquals(Boolean.TRUE, retried.data());
        assertEquals(List.of("known-A"), RaceLauncher.deletedSandboxIds);
        assertTrue(store.get("extraction-failure").isEmpty());
    }

    @Test
    void ttlRemovalFailureBeforeStoreRemovalDoesNotDeleteOrLoseCapability() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        TtlLauncher.reset();
        CountingLifecycleProvider.reset();
        RemovalFailingStore store = new RemovalFailingStore(false);
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord record = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, TTL_LAUNCHER, SANDBOX_TYPE, "hash");
        store.set("ttl-removal", record);
        SandboxGatewayConfig config = config(TTL_LAUNCHER, SANDBOX_TYPE, 1);
        Object firstProvider = gateway.getOrCreateProvider(config, "ttl-removal", "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("ttl-removal", "pause").join().data());
        Object retained = gatewayMap(gateway, "retainedDeleters").get("ttl-removal");
        assertNotNull(retained, "pause must bind a retained deletion capability to the record");
        Object revivedProvider = gateway.getOrCreateProvider(config, "ttl-removal", "shell").join();
        assertNotSame(firstProvider, revivedProvider);
        SandboxRecord expired = store.get("ttl-removal").orElseThrow();
        expired.setLastUsedTs(0);
        store.set("ttl-removal", expired);
        store.failBeforeRemoval();

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), config);

        CompletionException failure = assertThrows(CompletionException.class, eviction::join);
        assertEquals("store removal failed", failure.getCause().getMessage());
        assertSame(expired, store.get("ttl-removal").orElseThrow(),
                "a record the store never removed must stay in the store");
        assertTrue(TtlLauncher.deleteCalls.isEmpty(),
                "no DELETE may be delivered for a resource the store still owns");
        assertTrue(CountingLifecycleProvider.deleteCalls.isEmpty(),
                "no provider DELETE may be delivered for a resource the store still owns");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "the uncommitted claim must clear its pending barrier");
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty(),
                "the uncommitted claim must keep the original (absent) release epoch");
        assertSame(retained, gatewayMap(gateway, "retainedDeleters").get("ttl-removal"),
                "the retained capability must be restored by owner");
        assertSame(revivedProvider, gateway.getOrCreateProvider(config, "ttl-removal", "shell").join(),
                "the detached provider must be restored by owner");
    }

    @Test
    void uncommittedTtlRemovalKeepsActiveEpochAndLegitimateCreate() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        RaceLauncher.reset();
        RemovalFailingStore store = new RemovalFailingStore(false);
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord stale = new SandboxRecord(
                "old-A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash");
        stale.setLastUsedTs(0);
        store.set("active-create", stale);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 1);
        // The create's own hygiene sweep must not claim the stale record first; the deterministic
        // uncommitted sweep is driven explicitly while the launcher is held.
        store.skipNextSweep();
        RaceLauncher.holdNextLaunch();

        CompletableFuture<LaunchedSandbox> creation = startCreate(gateway, "active-create", config);
        assertTrue(RaceLauncher.awaitLaunchEntered(5, TimeUnit.SECONDS),
                "the create must have captured its epoch and be held before the launcher returns");

        store.failBeforeRemoval();
        CompletableFuture<Void> eviction = gateway.evictIdle(now(), config);

        CompletionException failure = assertThrows(CompletionException.class, eviction::join);
        assertEquals("store removal failed", failure.getCause().getMessage());
        assertFalse(gatewayMap(gateway, "releaseEpochs").containsKey("active-create"),
                "an uncommitted claim must not advance the epoch captured by the active create");
        assertSame(stale, store.get("active-create").orElseThrow(),
                "the store still owns the record, so the claim must be rolled back");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "the rolled back claim must clear its pending barrier");
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(),
                "a rolled back claim must not submit any physical DELETE");

        RaceLauncher.releaseHeldLaunch();
        LaunchedSandbox launched = creation.get(10, TimeUnit.SECONDS);

        assertEquals("sb-1", launched.sandboxId(),
                "the legitimate create must publish its own generation, not be treated as stale");
        assertEquals("sb-1", store.get("active-create").orElseThrow().getSandboxId());
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(),
                "the create must not compensate-delete its own sandbox after the uncommitted claim");
        assertTrue(awaitMapEmpty(gateway, "releaseEpochs", 5, TimeUnit.SECONDS),
                "the epoch must be reclaimed after the active create finishes");
    }

    @Test
    void ttlClaimAcceptedBeforeShutdownStillSettles() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("shutdown-claim", expiredRecord("shutdown-claim"));
        CompletableFuture<Void> heldDelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("shutdown-claim", heldDelete);
        ThreadPoolExecutor workers = (ThreadPoolExecutor) gatewayField(gateway, "evictionWorkers");
        AtomicBoolean pendingAtShutdown = new AtomicBoolean();
        AtomicBoolean deleteStartedBeforeHandoff = new AtomicBoolean();
        store.afterEviction(() -> {
            store.afterEviction(null);
            // The sweep predicate has already accepted the claim, but evictIdle has not delivered
            // the handoff yet. Shut the pool down exactly in that window: no DELETE may have been
            // submitted, only an undelivered claim exists.
            pendingAtShutdown.set(
                    gatewayMapUnchecked(gateway, "pendingReleases").containsKey("shutdown-claim"));
            deleteStartedBeforeHandoff.set(!TtlLauncher.deleteCalls.isEmpty());
            workers.shutdown();
        });

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS),
                "the accepted claim must still reach its DELETE after the delayed handoff");
        assertTrue(pendingAtShutdown.get(),
                "the claim must already be pending when the shutdown happens");
        assertFalse(deleteStartedBeforeHandoff.get(),
                "shutdown must happen before the handoff delivers the DELETE");
        assertTrue(workers.isShutdown(), "the pool must be shut down while the claim is undelivered");
        assertFalse(eviction.isDone(), "the accepted claim must still be settling");

        heldDelete.complete(null);
        eviction.get(10, TimeUnit.SECONDS);

        assertTrue(store.get("shutdown-claim").isEmpty(),
                "shutdown must not drop a claim whose handoff was still undelivered");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS),
                "the accepted claim's worker must finish after shutdown");
    }

    @Test
    void providerAcquisitionReResolvesWhenOnlyTheReleaseEpochChanged() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ConstructCountingProvider.class);
        RaceLauncher.reset();
        ConstructCountingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("epoch-only", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.PAUSED,
                LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);

        RaceLauncher.holdCheckStatus(SandboxStatus.RUNNING);
        CompletableFuture<Object> acquisition = CompletableFuture.supplyAsync(
                        () -> gateway.getOrCreateProvider(config, "epoch-only", "shell"), callerExecutor)
                .thenCompose(future -> future);
        assertTrue(RaceLauncher.awaitStatusEntered(5, TimeUnit.SECONDS));

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("epoch-only", "delete").join().data());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "the release must have finished before the held status result returns");
        assertTrue(gatewayMap(gateway, "releaseEpochs").containsKey("epoch-only"),
                "only the epoch, not a pending release, marks the crossed endpoint resolution");

        RaceLauncher.releaseCheckStatus();
        Object provider = acquisition.get(10, TimeUnit.SECONDS);

        assertEquals(2, ConstructCountingProvider.constructCount.get(),
                "the provider constructed for the pre-release endpoint must be discarded and re-resolved");
        assertSame(provider, gateway.getOrCreateProvider(config, "epoch-only", "shell").join());
        assertEquals("sb-1", store.get("epoch-only").orElseThrow().getSandboxId(),
                "the re-resolved provider must belong to the post-release generation");
    }

    @Test
    void coldCreateReResolvesWhenOnlyEpochChangedBetweenSweepAndLaunch() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SweepHookGateway gateway = new SweepHookGateway(store);
        SandboxRecord own = new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING, TTL_LAUNCHER, SANDBOX_TYPE, "hash");
        own.setLastUsedTs(now());
        store.set("epoch-create", own);
        store.set("unrelated", expiredRecord("unrelated"));
        CompletableFuture<Void> heldUnrelated = new CompletableFuture<>();
        TtlLauncher.deleteFuture("unrelated", heldUnrelated);

        // Runs after the create's sweep (which accepted the unrelated expired key) and before
        // createNewSandbox rechecks pending/epoch. Its own release finishes here, while the
        // unrelated DELETE is still held, so only the epoch can mark the crossed generation.
        gateway.afterSweep(() -> {
            // Prove the unrelated DELETE actually entered before the create is allowed to
            // re-resolve, rather than only observing its pending key after the create completed.
            assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS),
                    "the unrelated DELETE must be submitted before the create rechecks pending");
            assertTrue(TtlLauncher.deleteCalls.contains("unrelated"),
                    "the first DELETE must belong to the unrelated expired sandbox");
            assertFalse(heldUnrelated.isDone(),
                    "the unrelated DELETE must still be held when the create rechecks pending");
            assertEquals(0, TtlLauncher.launchCount.get(),
                    "the original create must not start its launcher before the release resolves");
            GatewayResponse released = gateway.releaseSandbox("epoch-create", "delete").join();
            assertEquals(Boolean.TRUE, released.data(), released.message());
            assertFalse(gatewayMapUnchecked(gateway, "pendingReleases").containsKey("epoch-create"),
                    "the release must finish before the create rechecks pending and epoch");
            assertTrue(gatewayMapUnchecked(gateway, "releaseEpochs").containsKey("epoch-create"),
                    "only the epoch, not a pending release, must mark the crossed generation");
        });

        CompletableFuture<LaunchedSandbox> creation =
                gateway.createNewSandbox("epoch-create", now(), ttlConfig());
        LaunchedSandbox launched = creation.get(10, TimeUnit.SECONDS);

        assertEquals("sb-ttl-1", launched.sandboxId(),
                "only the post-release resolution may launch the new generation");
        assertEquals("sb-ttl-1", store.get("epoch-create").orElseThrow().getSandboxId());
        assertEquals(1, TtlLauncher.launchCount.get(),
                "the original create must re-resolve instead of launching under the old epoch");
        assertTrue(TtlLauncher.deleteCalls.contains("known-A"),
                "the release must delete the generation it detached");
        assertFalse(TtlLauncher.deleteCalls.contains("sb-ttl-1"),
                "the re-resolved generation must not be compensation-deleted");
        assertTrue(awaitPendingKey(gateway, "unrelated", 5, TimeUnit.SECONDS),
                "the unrelated DELETE must still be pending");
        assertFalse(heldUnrelated.isDone(),
                "the re-resolution must not wait for the unrelated pending release");
        assertFalse(gatewayMap(gateway, "releaseEpochs").containsKey("epoch-create"),
                "the create's epoch must be reclaimed after its operation finishes");

        heldUnrelated.complete(null);
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS),
                "the unrelated claim must settle once its DELETE finishes");
    }

    @Test
    void releaseDuringProviderConstructionDoesNotInstallTheCrossedProvider() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatedConstructProvider.class);
        RaceLauncher.reset();
        GatedConstructProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("construct-release", new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING,
                LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);

        CompletableFuture<Object> acquisition = CompletableFuture.supplyAsync(
                        () -> gateway.getOrCreateProvider(config, "construct-release", "shell"), callerExecutor)
                .thenCompose(future -> future);
        assertTrue(GatedConstructProvider.awaitFirstConstructionEntered(5, TimeUnit.SECONDS),
                "the first provider construction must be in flight");

        GatewayResponse release = gateway.releaseSandbox("construct-release", "delete").join();
        assertEquals(Boolean.TRUE, release.data());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty(),
                "the release must be complete before the held constructor returns");
        assertTrue(gatewayMap(gateway, "releaseEpochs").containsKey("construct-release"),
                "the in-flight acquisition keeps the epoch even without a pending release");

        GatedConstructProvider.releaseFirstConstruction();
        Object constructed = acquisition.get(10, TimeUnit.SECONDS);

        assertEquals(2, GatedConstructProvider.constructCount.get(),
                "the provider constructed across the release must be discarded and constructed again");
        assertNotSame(GatedConstructProvider.instances.get(0), constructed,
                "the pre-release provider instance must never be installed");
        assertSame(constructed, GatedConstructProvider.instances.get(1));
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(constructed));
        assertEquals("sb-1", store.get("construct-release").orElseThrow().getSandboxId());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("known-A"));
    }

    @Test
    void publicDeleteFailureKeepsReplacementProviderAndRestoresSiblingScopes() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("public-one", providerRecord("A", "http://sandbox"));
        store.set("public-two", providerRecord("A", "http://sandbox"));
        store.set("public-other", providerRecord("A", "http://other"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        GatePublishingProvider first = (GatePublishingProvider) gateway.getOrCreateProvider(
                config, "public-one", "shell").join();
        Object sibling = gateway.getOrCreateProvider(config, "public-two", "shell").join();
        Object otherTarget = gateway.getOrCreateProvider(config, "public-other", "shell").join();
        SandboxRecord target = store.get("public-one").orElseThrow();

        CompletableFuture<Void> deleteGate = GatePublishingProvider.holdNextDelete();
        CompletableFuture<Void> publicDelete = gateway.deleteSandbox(target);
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS),
                "the public delete must have detached the providers and entered the physical DELETE");

        assertFalse(first.publish("B"),
                "the detached provider must not pass the publication gate while the public delete is in flight");
        assertEquals("A", store.get("public-one").orElseThrow().getSandboxId());

        GatePublishingProvider replacement = (GatePublishingProvider) gateway.getOrCreateProvider(
                config, "public-one", "shell").join();
        assertNotSame(first, replacement, "a genuinely new provider must be able to win the freed slot");

        deleteGate.completeExceptionally(new IllegalStateException("physical delete failed"));
        assertThrows(CompletionException.class, publicDelete::join);

        Map<?, ?> cached = gatewayMap(gateway, "providerCache");
        assertTrue(cached.containsValue(replacement),
                "the failed delete must not overwrite the newer provider that won the slot");
        assertFalse(cached.containsValue(first),
                "the stale provider must not replace the newer provider in the same slot");
        assertTrue(cached.containsValue(sibling),
                "the other removed scope must restore its original provider instance");
        assertTrue(cached.containsValue(otherTarget),
                "providers of a different physical target must never be detached or restored");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS),
                "a failed public delete must reclaim every pinned operation");
        assertEquals("A", store.get("public-one").orElseThrow().getSandboxId(),
                "a failed physical delete must leave the record for a retry");
    }

    @Test
    void heldPublicDeleteRejectsOverlappingSettlementAndKeepsRetryability() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("held-target", providerRecord("A", "http://sandbox"));
        store.set("held-other", providerRecord("C", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object targetProvider = gateway.getOrCreateProvider(config, "held-target", "shell").join();
        gateway.getOrCreateProvider(config, "held-other", "shell").join();
        SandboxRecord target = store.get("held-target").orElseThrow();

        CompletableFuture<Void> deleteGate = GatePublishingProvider.holdNextDelete();
        CompletableFuture<Void> first = gateway.deleteSandbox(target);
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS),
                "the first public delete must be in flight");
        assertEquals(1, GatePublishingProvider.deleteCount("A"));

        CompletionException busy = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(target).join());
        assertTrue(String.valueOf(rootCause(busy).getMessage()).contains("already being deleted"),
                "an overlapping same-target public delete must fail busy: " + busy.getMessage());
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "an overlapping public delete must never reach the launcher or issue a second DELETE");

        GatewayResponse release = gateway.releaseSandbox("held-target", "delete").join();
        assertEquals(StatusCode.ERROR.getCode(), release.code());
        assertEquals(Boolean.FALSE, release.data());
        assertTrue(String.valueOf(release.message()).contains("already being deleted"),
                "a managed release of the same target must expose the in-flight delete: " + release.message());
        assertSame(target, store.get("held-target").orElseThrow(),
                "the busy release must not detach the record");

        target.setLastUsedTs(0);
        store.set("held-target", target);
        gateway.evictIdle(now(), config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 1)).join();
        assertSame(target, store.get("held-target").orElseThrow(),
                "the TTL sweep must skip a generation whose public DELETE is in flight");
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "the skipped TTL sweep must not duplicate the physical DELETE");

        gateway.deleteSandbox(store.get("held-other").orElseThrow()).join();
        assertTrue(GatePublishingProvider.deletedSandboxIds.contains("C"),
                "a public delete of another target must not be blocked by the held claim");

        deleteGate.completeExceptionally(new IllegalStateException("physical delete failed"));
        assertThrows(CompletionException.class, first::join);
        assertSame(target, store.get("held-target").orElseThrow(),
                "a failed physical delete must keep the record for a retry");
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(targetProvider),
                "a failed physical delete must restore the provider capability");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));

        gateway.deleteSandbox(target).join();
        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "after a failure the direct retry must issue a real physical DELETE");
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(targetProvider),
                "a successful retry must not restore the detached provider");
    }

    @Test
    void managedReleaseFirstBlocksSameTargetPublicDeleteAcrossScopesAndRetryDeletesOnce() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("managed-first", providerRecord("A", "http://sandbox"));
        store.set("managed-peer", providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object releasedProvider = gateway.getOrCreateProvider(config, "managed-first", "shell").join();
        Object peerProvider = gateway.getOrCreateProvider(config, "managed-peer", "shell").join();
        SandboxRecord releasedRecord = store.get("managed-first").orElseThrow();
        SandboxRecord peerRecord = store.get("managed-peer").orElseThrow();

        CompletableFuture<Void> deleteGate = GatePublishingProvider.holdNextDelete();
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox("managed-first", "delete");
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS),
                "the managed release must own the physical DELETE before any public check");
        assertFalse(release.isDone(), "the release must stay pending while its DELETE is held");
        assertEquals(1, GatePublishingProvider.deleteCount("A"));
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").containsKey("managed-first"),
                "a committed physical release must register its target for public DELETE");

        CompletionException sameKeyBusy = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(releasedRecord).join());
        assertTrue(String.valueOf(rootCause(sameKeyBusy).getMessage()).contains("already being deleted"),
                "a same-key public DELETE must observe the managed deletion: " + sameKeyBusy.getMessage());
        CompletionException otherKeyBusy = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(peerRecord).join());
        assertTrue(String.valueOf(rootCause(otherKeyBusy).getMessage()).contains("already being deleted"),
                "a same-target public DELETE through another isolation key must fail busy: "
                        + otherKeyBusy.getMessage());
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "the busy public DELETE must not issue another physical DELETE");
        assertTrue(RaceLauncher.deletedSandboxIds.isEmpty(),
                "the busy public DELETE must not fall back to the launcher");
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(peerProvider),
                "the busy public DELETE must not evict another scope's provider");
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(releasedProvider),
                "the release's provider must stay detached while its physical DELETE is held");
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey("managed-first"),
                "the busy public DELETE must not disturb the managed release");
        assertTrue(store.get("managed-first").isEmpty(),
                "the busy public DELETE must not restore the detached record");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());

        deleteGate.completeExceptionally(new IllegalStateException("managed delete failed"));

        GatewayResponse failed = release.get(10, TimeUnit.SECONDS);
        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertSame(releasedRecord, store.get("managed-first").orElseThrow(),
                "a failed managed release must restore the original record");
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(releasedProvider),
                "a failed managed release must restore the detached provider");
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty(),
                "the failed managed settlement must clear its target mapping");

        gateway.deleteSandbox(releasedRecord).join();

        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "after the failed release the public retry must issue exactly one real DELETE");
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(releasedProvider),
                "the successful retry must not restore the failed release's provider");
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(peerProvider),
                "every matched provider of the target must stay evicted after success");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty(),
                "no stale managed or public mapping may remain after the successful retry");
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));
    }

    @Test
    void managedReleaseTargetCanonicalizesTrailingSlashBaseUrlForPublicDelete() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("slash-managed", providerRecord("A", "http://box"));
        store.set("slash-peer", providerRecord("A", "http://box/"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, "slash-managed", "shell").join();
        Object peerProvider = gateway.getOrCreateProvider(config, "slash-peer", "shell").join();
        SandboxRecord releasedRecord = store.get("slash-managed").orElseThrow();
        SandboxRecord peerRecord = store.get("slash-peer").orElseThrow();

        CompletableFuture<Void> deleteGate = GatePublishingProvider.holdNextDelete();
        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox("slash-managed", "delete");
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS),
                "the managed release must own the physical DELETE before any public check");
        assertEquals(1, GatePublishingProvider.deleteCount("A"));
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").containsKey("slash-managed"),
                "a committed physical release must register its target for public DELETE");

        CompletionException busy = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(peerRecord).join());
        assertTrue(String.valueOf(rootCause(busy).getMessage()).contains("already being deleted"),
                "http://box/ and http://box must be the same physical target: " + busy.getMessage());
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "the busy public DELETE must not issue a second physical DELETE");
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(peerProvider),
                "the busy public DELETE must not evict the other scope's provider");

        deleteGate.completeExceptionally(new IllegalStateException("managed delete failed"));
        GatewayResponse failed = release.get(10, TimeUnit.SECONDS);
        assertEquals(StatusCode.ERROR.getCode(), failed.code());
        assertEquals(Boolean.FALSE, failed.data());
        assertSame(releasedRecord, store.get("slash-managed").orElseThrow(),
                "a failed managed release must restore the original record");
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty(),
                "the failed managed settlement must clear its target mapping");

        // The retry uses the opposite raw form of the same canonical target on purpose: the peer
        // provider is cached under http://box/ while the record says http://box.
        SandboxRecord retryRecord = new SandboxRecord(
                "A", "http://box", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        gateway.deleteSandbox(retryRecord).join();

        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "a normalized retry must issue exactly one real physical DELETE");
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(peerProvider),
                "the retry must evict the provider bound to the canonical target");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));
    }

    @Test
    void ttlFirstBlocksSameTargetPublicDeleteWhileUnrelatedProceeds() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord ttlRecord = expiredRecord("A");
        store.set("ttl-first", ttlRecord);
        CompletableFuture<Void> heldDelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("A", heldDelete);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitPendingKey(gateway, "ttl-first", 5, TimeUnit.SECONDS));
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").containsKey("ttl-first"),
                "a committed TTL claim must register its target for public DELETE");

        CompletionException busy = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(ttlRecord).join());
        assertTrue(String.valueOf(rootCause(busy).getMessage()).contains("already being deleted"),
                "a same-target public DELETE must observe the TTL deletion: " + busy.getMessage());
        assertEquals(1, TtlLauncher.deleteCalls.stream().filter("A"::equals).count(),
                "the busy public DELETE must not issue another physical DELETE");

        SandboxRecord unrelated = new SandboxRecord(
                "C", "http://sandbox", SandboxStatus.RUNNING, TTL_LAUNCHER, SANDBOX_TYPE, "hash");
        gateway.deleteSandbox(unrelated).join();
        assertTrue(TtlLauncher.deleteCalls.contains("C"),
                "an unrelated target must still proceed while the TTL deletion is held");

        heldDelete.completeExceptionally(new IllegalStateException("ttl delete failed"));
        assertThrows(CompletionException.class, eviction::join);
        assertSame(ttlRecord, store.get("ttl-first").orElseThrow(),
                "a failed TTL settlement must restore the original record for retry");
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty(),
                "a failed TTL settlement must clear its target mapping");

        TtlLauncher.deleteFuture("A", CompletableFuture.completedFuture(null));
        gateway.deleteSandbox(ttlRecord).join();
        assertEquals(2, TtlLauncher.deleteCalls.stream().filter("A"::equals).count(),
                "the failed TTL target must be retryable through a real public DELETE");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));

        store.set("ttl-success", expiredRecord("D"));
        gateway.evictIdle(now(), ttlConfig()).join();
        assertTrue(store.get("ttl-success").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty(),
                "a successful TTL settlement must clear its target mapping");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void publicDeletePreparationFailureDoesNotRestoreMatchedButNotRemovedProvider() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        GetFailingStore store = new GetFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("prep-matched", providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, "prep-matched", "shell").join();
        SandboxRecord record = store.get("prep-matched").orElseThrow();
        store.failNextGet("prep-matched");

        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(record).join());

        assertTrue(String.valueOf(rootCause(failure).getMessage()).contains("get failed"),
                "the store preparation failure must surface: " + failure.getMessage());
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(provider),
                "a provider matched but never removed must not be evicted or restored");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));
        assertTrue(GatePublishingProvider.deletedSandboxIds.isEmpty(),
                "no physical DELETE may run when preparation failed before eviction");
    }

    @Test
    void publicDeleteWitnessFailureRestoresDetachedProviderAndAllowsRetry() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        WitnessFailingCopyingStore store = new WitnessFailingCopyingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "public-delete-witness-failure";
        store.set(key, providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, key, "shell").join();
        SandboxRecord requested = store.get(key).orElseThrow();
        store.failNextMatchFor(requested);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(requested).join());

        assertEquals("requested generation witness failed", rootCause(failure).getMessage());
        assertEquals(0, GatePublishingProvider.deleteCount("A"),
                "a witness failure during preparation must not reach the wire");
        assertSame(provider, gateway.getOrCreateProvider(config, key, "shell").join(),
                "the preparation failure must restore the same detached provider identity");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty());
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());

        gateway.deleteSandbox(requested).join();

        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "a healthy retry must issue exactly one DELETE through the restored provider");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty());
    }

    @Test
    void publicDeleteFailureAfterClaimCrossesManagedReleaseDoesNotRestoreProvider() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("crossed-release", providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, "crossed-release", "shell").join();
        SandboxRecord target = store.get("crossed-release").orElseThrow();

        CompletableFuture<Void> deleteGate = GatePublishingProvider.holdNextDelete();
        CompletableFuture<Void> publicDelete = gateway.deleteSandbox(target);
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS));
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(provider),
                "the public delete must detach the provider before the physical DELETE");

        // Simulate a stale/expired claim so an already-running managed release can settle the
        // generation while the physical DELETE is still on the wire.
        gatewayRawMap(gateway, "publicDeleteClaims").clear();
        GatewayResponse release = gateway.releaseSandbox("crossed-release", "delete").join();
        assertEquals(Boolean.TRUE, release.data(), "the crossing release must succeed: " + release.message());
        assertTrue(store.get("crossed-release").isEmpty());
        assertTrue(RaceLauncher.deletedSandboxIds.contains("A"));

        deleteGate.completeExceptionally(new IllegalStateException("physical delete failed"));
        assertThrows(CompletionException.class, publicDelete::join);

        assertFalse(gatewayMap(gateway, "providerCache").containsValue(provider),
                "a delete that truly crossed a release must never restore its pre-release provider");
        assertTrue(store.get("crossed-release").isEmpty(),
                "a failed delete must not resurrect the released record");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS));
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty(),
                "the finished public delete must reclaim its pinned epoch");
    }

    @Test
    void publicDeleteRejectsNonEmptyIdWithoutCapabilityAndPassesBlankToLauncher() {
        SandboxRegistry.registerLauncher(NO_DELETE_LAUNCHER, NoDeleteRaceLauncher.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord record = new SandboxRecord(
                "known-A", "http://sandbox", SandboxStatus.RUNNING,
                NO_DELETE_LAUNCHER, SANDBOX_TYPE, "hash");
        store.set("no-public-capability", record);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(record).join());
        assertTrue(String.valueOf(rootCause(failure).getMessage()).contains("No deletion capability"),
                "a non-empty id without a real deleter must fail: " + failure.getMessage());
        assertTrue(String.valueOf(rootCause(failure).getMessage()).contains("known-A"),
                "the failure must identify the physical id: " + failure.getMessage());
        assertSame(record, store.get("no-public-capability").orElseThrow());
        assertTrue(gatewayMapUnchecked(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMapUnchecked(gateway, "activeOperations").isEmpty());

        SandboxRegistry.registerLauncher(ENDPOINT_ONLY_LAUNCHER, EndpointOnlyLauncher.class);
        for (String sandboxId : new String[] {"", "   ", null}) {
            EndpointOnlyLauncher.reset();
            InMemorySandboxStore blankStore = new InMemorySandboxStore();
            SandboxGateway blankGateway = new SandboxGateway(null, blankStore);
            String key = "public-blank-" + (sandboxId == null ? "null" : sandboxId.length());
            SandboxRecord blankRecord = new SandboxRecord(
                    sandboxId, "http://sandbox", SandboxStatus.RUNNING,
                    ENDPOINT_ONLY_LAUNCHER, SANDBOX_TYPE, "hash");
            blankStore.set(key, blankRecord);

            blankGateway.deleteSandbox(blankRecord).join();

            assertEquals(1, EndpointOnlyLauncher.deletedSandboxIds.size(), "id=" + sandboxId);
            assertEquals(sandboxId, EndpointOnlyLauncher.deletedSandboxIds.get(0),
                    "a blank public id must reach the launcher unchanged");
            assertTrue(gatewayMapUnchecked(blankGateway, "publicDeleteClaims").isEmpty(),
                    "a blank id must not leave a target claim");
        }

        // A pre-deploy placeholder release is a legitimate local boundary, but a later public
        // delete of a stale non-empty id must not treat the launcher's base no-op as a success.
        InMemorySandboxStore preDeployStore = new InMemorySandboxStore();
        SandboxGateway preDeployGateway = new SandboxGateway(null, preDeployStore);
        preDeployStore.set("pre-release", new SandboxRecord(
                null, "http://sandbox", SandboxStatus.RUNNING, "pre_deploy", SANDBOX_TYPE, "hash"));
        assertEquals(Boolean.TRUE, preDeployGateway.releaseSandbox("pre-release", "delete").join().data());
        CompletionException preDeployFailure = assertThrows(CompletionException.class,
                () -> preDeployGateway.deleteSandbox(new SandboxRecord(
                        "remote-A", "http://sandbox", SandboxStatus.RUNNING,
                        "pre_deploy", SANDBOX_TYPE, "hash")).join());
        assertTrue(String.valueOf(rootCause(preDeployFailure).getMessage()).contains("No deletion capability"),
                "a pre-deploy public delete without a cached provider must fail instead of no-op success: "
                        + preDeployFailure.getMessage());
    }

    @Test
    void cancelledPublicDeleteStillClearsClaimAndOperationBookkeeping() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("cancelled-delete", providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, "cancelled-delete", "shell").join();
        SandboxRecord record = store.get("cancelled-delete").orElseThrow();

        CompletableFuture<Void> deleteGate = GatePublishingProvider.holdNextDelete();
        CompletableFuture<Void> publicDelete = gateway.deleteSandbox(record);
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS));
        assertFalse(gatewayMap(gateway, "publicDeleteClaims").isEmpty(),
                "the in-flight public delete must own its target claim");

        assertTrue(publicDelete.cancel(false), "the returned stage must remain independently cancellable");
        deleteGate.complete(null);

        assertTrue(awaitMapEmpty(gateway, "publicDeleteClaims", 5, TimeUnit.SECONDS),
                "cancelling the caller stage must not leak the target claim");
        assertTrue(awaitMapEmpty(gateway, "activeOperations", 5, TimeUnit.SECONDS),
                "cancelling the caller stage must not leak the pinned operation");
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(provider),
                "the internal delete stage must still complete successfully after caller cancellation");

        gateway.getOrCreateProvider(config, "cancelled-delete", "shell").join();
        gateway.deleteSandbox(record).join();
        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "the target must remain retryable after a cancelled caller stage");
    }

    @Test
    void publicDeleteSynchronousProviderFailureRestoresProviderForRetry() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("sync-throw", providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, "sync-throw", "shell").join();
        SandboxRecord record = store.get("sync-throw").orElseThrow();

        GatePublishingProvider.failNextDeleteSynchronously();
        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(record).join());
        assertTrue(String.valueOf(rootCause(failure).getMessage()).contains("synchronous delete failed"));
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(provider),
                "a synchronous provider throw must restore the provider capability");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty());

        gateway.deleteSandbox(record).join();
        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "the restored provider must support a real retry after a synchronous throw");
    }

    @Test
    void publicProviderNullDeleteFutureDrainsClaimsAndAllowsRetryAndTtl() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "public-provider-null-future";
        store.set(key, providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, key, "shell").join();
        SandboxRecord record = store.get(key).orElseThrow();
        GatePublishingProvider.returnNullDeleteFutureOnce();

        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(record).join());

        assertEquals("Physical deletion returned a null future", rootCause(failure).getMessage());
        assertSame(provider, gateway.getOrCreateProvider(config, key, "shell").join(),
                "the failed public DELETE must restore the exact provider for retry");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty());
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());

        gateway.deleteSandbox(record).join();

        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "the healthy public retry must send exactly one successful DELETE after the null attempt");
        SandboxRecord expired = store.get(key).orElseThrow();
        expired.setLastUsedTs(0);
        store.set(key, expired);
        gateway.evictIdle(now(), config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 1)).join();
        assertTrue(store.get(key).isEmpty(), "TTL must not remain busy behind the failed public claim");
        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "the confirmed public retry must let TTL settle locally without another wire DELETE");
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void publicLauncherNullDeleteFutureDrainsClaimsAndAllowsReleaseAndRetry() throws Exception {
        SandboxRegistry.registerLauncher(RECORDING_LAUNCHER, RecordingDeleteLauncher.class);
        RecordingDeleteLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "public-launcher-null-future";
        SandboxRecord record = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, RECORDING_LAUNCHER, SANDBOX_TYPE, "hash");
        store.set(key, record);
        RecordingDeleteLauncher.returnNullDeleteFutureOnce();

        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.deleteSandbox(record).join());

        assertEquals("Physical deletion returned a null future", rootCause(failure).getMessage());
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty());
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "pause").join().data(),
                "a managed release must not stay busy behind the failed public claim");

        gateway.deleteSandbox(record).join();

        assertEquals(List.of("A", "A"), RecordingDeleteLauncher.deletedSandboxIds,
                "the healthy public retry must send exactly one successful DELETE after the null attempt");
        assertTrue(gatewayMap(gateway, "publicDeleteClaims").isEmpty());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void sameSweepAliasesElectTheRealDeleterAndShareOnePhysicalDelete() {
        SandboxRegistry.registerLauncher(NO_DELETE_LAUNCHER, NoDeleteRaceLauncher.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        TtlLauncher.reset();
        GatedLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord capabilityLess = expiredAliasRecord("X", NO_DELETE_LAUNCHER);
        capabilityLess.setBaseUrl("http://sandbox/");
        SandboxRecord capable = expiredAliasRecord("X", TTL_LAUNCHER);
        store.set("alias-capability-less", capabilityLess);
        store.set("alias-capable", capable);
        SandboxGatewayConfig config = config(TTL_LAUNCHER, SANDBOX_TYPE, 1);
        gateway.getOrCreateProvider(config, "alias-capable", "shell").join();
        // Provider acquisition touches last-used; expire the alias again for this sweep.
        capable.setLastUsedTs(0);

        gateway.evictIdle(now(), config).join();

        assertEquals(List.of("X"), GatedLifecycleProvider.deleteCalls,
                "the capable alias must be elected and issue exactly one physical DELETE");
        assertTrue(TtlLauncher.deleteCalls.isEmpty(),
                "the capability-less alias must never fall back to its launcher after losing election");
        assertTrue(store.get("alias-capability-less").isEmpty());
        assertTrue(store.get("alias-capable").isEmpty());
        assertTrue(gatewayMapUnchecked(gateway, "pendingReleases").isEmpty());
        assertTrue(gatewayMapUnchecked(gateway, "managedDeletions").isEmpty());
        assertTrue(gatewayMapUnchecked(gateway, "managedDeletionTargets").isEmpty());
    }

    @Test
    void sameSweepAliasesShareOnePhysicalFailureAndRestoreEachScope() throws Exception {
        SandboxRegistry.registerLauncher(NO_DELETE_LAUNCHER, NoDeleteRaceLauncher.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        TtlLauncher.reset();
        GatedLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord capabilityLess = expiredAliasRecord("X", NO_DELETE_LAUNCHER);
        SandboxRecord capable = expiredAliasRecord("X", TTL_LAUNCHER);
        store.set("alias-fail-less", capabilityLess);
        store.set("alias-fail-capable", capable);
        SandboxGatewayConfig config = config(TTL_LAUNCHER, SANDBOX_TYPE, 1);
        Object provider = gateway.getOrCreateProvider(config, "alias-fail-capable", "shell").join();
        capable.setLastUsedTs(0);
        CompletableFuture<Void> gate = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("X", gate);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), config);
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 1, 5, TimeUnit.SECONDS),
                "the elected alias must have started the only physical DELETE");
        assertTrue(awaitPendingKey(gateway, "alias-fail-less", 5, TimeUnit.SECONDS));
        assertTrue(awaitPendingKey(gateway, "alias-fail-capable", 5, TimeUnit.SECONDS));
        assertFalse(eviction.isDone(), "both settlements must wait for the shared physical outcome");
        assertEquals(1, GatedLifecycleProvider.deleteCalls.size(),
                "an alias must not start a second wire attempt while the owner is pending");

        gate.completeExceptionally(new IllegalStateException("shared alias delete failed"));

        CompletionException failure = assertThrows(CompletionException.class, eviction::join);
        assertEquals("shared alias delete failed", failure.getCause().getMessage());
        assertEquals(List.of("X"), GatedLifecycleProvider.deleteCalls,
                "a shared failure must not trigger a second wire attempt or a launcher fallback");
        assertTrue(TtlLauncher.deleteCalls.isEmpty(),
                "the capability-less alias must not fall back after the shared failure");
        assertSame(capabilityLess, store.get("alias-fail-less").orElseThrow(),
                "each alias must restore its own original record");
        assertSame(capable, store.get("alias-fail-capable").orElseThrow(),
                "each alias must restore its own original record");
        assertTrue(gatewayMap(gateway, "providerCache").containsValue(provider),
                "the capable alias must restore its own provider capability");
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletions").isEmpty());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void heldManagedReleaseAndTtlAliasShareOnePhysicalDelete() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        GatedLifecycleProvider.reset();
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("overlap-release", expiredAliasRecord("X", TTL_LAUNCHER));
        SandboxRecord ttlAlias = expiredAliasRecord("X", TTL_LAUNCHER);
        ttlAlias.setBaseUrl("http://sandbox/");
        store.set("overlap-ttl", ttlAlias);
        SandboxGatewayConfig providerConfig = config(TTL_LAUNCHER, SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(providerConfig, "overlap-release", "shell").join();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("X", gate);

        CompletableFuture<GatewayResponse> release = gateway.releaseSandbox("overlap-release", "delete");
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 1, 5, TimeUnit.SECONDS),
                "the explicit release must own the single physical DELETE");
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").containsKey("overlap-release"));

        SandboxGatewayConfig ttl = config(TTL_LAUNCHER, SANDBOX_TYPE, 1);
        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttl);
        assertTrue(awaitPendingKey(gateway, "overlap-ttl", 5, TimeUnit.SECONDS),
                "the TTL alias must enroll on the release's committed physical deletion");
        assertEquals(1, GatedLifecycleProvider.deleteCalls.size(),
                "the TTL alias must not issue a second physical DELETE");
        assertFalse(eviction.isDone(), "the TTL alias must wait for the release's physical outcome");

        gate.complete(null);

        assertEquals(Boolean.TRUE, release.get(10, TimeUnit.SECONDS).data());
        eviction.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("X"), GatedLifecycleProvider.deleteCalls,
                "release and TTL alias must produce exactly one physical invocation");
        assertTrue(TtlLauncher.deleteCalls.isEmpty(),
                "the TTL alias must not add a launcher fallback while it is a participant");
        assertTrue(store.get("overlap-release").isEmpty());
        assertTrue(store.get("overlap-ttl").isEmpty());
        assertFalse(gatewayMap(gateway, "providerCache").containsValue(provider));
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletions").isEmpty());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void heldTtlClaimAndLaterReleaseAliasShareOnePhysicalDelete() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("ttl-owner", expiredAliasRecord("X", TTL_LAUNCHER));
        SandboxRecord participant = expiredAliasRecord("X", TTL_LAUNCHER);
        participant.setLastUsedTs(now());
        store.set("release-participant", participant);
        CompletableFuture<Void> gate = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", gate);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitPendingKey(gateway, "ttl-owner", 5, TimeUnit.SECONDS));

        CompletableFuture<GatewayResponse> release =
                gateway.releaseSandbox("release-participant", "delete");
        assertTrue(awaitPendingKey(gateway, "release-participant", 5, TimeUnit.SECONDS),
                "the release must enroll on the committed TTL deletion");
        assertEquals(1, TtlLauncher.deleteCalls.size(),
                "the release must not issue a second physical DELETE");
        assertFalse(release.isDone(), "the release must wait for the TTL physical outcome");

        gate.complete(null);

        eviction.get(10, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, release.get(10, TimeUnit.SECONDS).data());
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "the TTL owner and release alias must produce exactly one physical invocation");
        assertTrue(store.get("ttl-owner").isEmpty());
        assertTrue(store.get("release-participant").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").isEmpty());
        assertTrue(gatewayMap(gateway, "managedDeletions").isEmpty());
        assertTrue(gatewayMap(gateway, "pendingReleases").isEmpty());
    }

    @Test
    void confirmedPublicDeleteProofDoesNotCoverSameValueReplacementRecord() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = providerRecord("A", "http://sandbox");
        store.set("proof-replaced", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, "proof-replaced", "shell").join();

        gateway.deleteSandbox(original).join();
        assertEquals(1, GatePublishingProvider.deleteCount("A"));

        SandboxRecord replacement = new SandboxRecord(
                original.getSandboxId(), original.getBaseUrl(), original.getStatus(),
                original.getLauncherType(), original.getSandboxType(), original.getContainerConfigHash(),
                original.getCreatedTs(), original.getLastUsedTs(), new LinkedHashMap<>(original.getMetadata()));
        assertNotSame(original, replacement);
        store.set("proof-replaced", replacement);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("proof-replaced", "delete").join().data());

        assertEquals(List.of("A"), RaceLauncher.deletedSandboxIds,
                "the replacement generation must be deleted through its own capability");
        assertEquals(1, GatePublishingProvider.deleteCount("A"),
                "the public-delete proof must not suppress the replacement's physical DELETE");
        assertTrue(store.get("proof-replaced").isEmpty());
    }

    @Test
    void confirmedPublicDeleteProofDoesNotSurviveAnAuthoritativeRepublication() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord original = providerRecord("A", "http://sandbox");
        store.set("proof-republished", original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, "proof-republished", "shell").join();

        gateway.deleteSandbox(original).join();
        assertEquals(1, GatePublishingProvider.deleteCount("A"));

        GatePublishingProvider publisher = (GatePublishingProvider) gateway.getOrCreateProvider(
                config, "proof-republished", "shell").join();
        CompletableFuture<Boolean> publication =
                CompletableFuture.supplyAsync(() -> publisher.publish("B"), callerExecutor);
        assertTrue(GatePublishingProvider.awaitPublishActionEntered(5, TimeUnit.SECONDS));
        GatePublishingProvider.releasePublishAction();
        assertTrue(publication.get(10, TimeUnit.SECONDS));
        assertEquals("B", store.get("proof-republished").orElseThrow().getSandboxId());

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("proof-republished", "delete").join().data());

        assertEquals(1, GatePublishingProvider.deleteCount("B"),
                "the republished generation must be deleted through its provider, not the stale proof");
        assertEquals(1, GatePublishingProvider.deleteCount("A"));
        assertTrue(store.get("proof-republished").isEmpty());
    }

    @Test
    void publicDeleteUsingStaleInputDoesNotGiveReplacementAReceipt() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "stale-public-input";
        SandboxRecord original = providerRecord("A", "http://sandbox");
        store.set(key, original);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.set(key, providerRecord("A", "http://sandbox"));

        gateway.deleteSandbox(original).join();
        assertEquals(1, GatePublishingProvider.deleteCount("A"), "public deletion still addresses the supplied target");
        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());
        assertEquals(List.of("A"), RaceLauncher.deletedSandboxIds,
                "the replacement must supply its own physical deletion");
        assertTrue(store.get(key).isEmpty());
    }

    @Test
    void sameIdRepublishedDuringPublicDeleteNeedsItsOwnDeletion() {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "in-flight-republication";
        SandboxRecord record = providerRecord("A", "http://sandbox");
        store.set(key, record);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        CompletableFuture<Void> held = GatePublishingProvider.holdNextDelete();
        CompletableFuture<Void> deletion = gateway.deleteSandbox(record);
        try {
            GatePublishingProvider replacement = (GatePublishingProvider) gateway.getOrCreateProvider(
                    config, key, "shell").join();
            GatePublishingProvider.releasePublishAction();
            assertTrue(replacement.publish("A"));
            assertFalse(deletion.isDone());
        } finally {
            held.complete(null);
        }
        deletion.join();

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(key, "delete").join().data());
        assertEquals(2, GatePublishingProvider.deleteCount("A"),
                "the old completion must not confirm the replacement's same-ID publication");
        assertTrue(store.get(key).isEmpty());
    }

    @Test
    void releaseDuringOwnerRollbackSharesTheCompletedPhysicalFailure() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("owner", expiredAliasRecord("X", TTL_LAUNCHER));
        store.set("late-alias", expiredAliasRecord("X", TTL_LAUNCHER));
        CompletableFuture<Void> physicalDelete = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", physicalDelete);
        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox("owner", "delete");
        AtomicReference<CompletableFuture<GatewayResponse>> alias = new AtomicReference<>();
        // Enter through the public release API as the store restores the owner's record.
        store.afterNextSet = () -> alias.set(gateway.releaseSandbox("late-alias", "delete"));
        physicalDelete.completeExceptionally(new IllegalStateException("shared failure"));

        assertEquals(Boolean.FALSE, owner.get(5, TimeUnit.SECONDS).data());
        assertNotNull(alias.get());
        assertEquals(Boolean.FALSE, alias.get().get(5, TimeUnit.SECONDS).data());
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "the finished wire result must remain joinable until local settlement finishes");
        assertTrue(store.get("owner").isPresent());
        assertTrue(store.get("late-alias").isPresent());
    }

    @Test
    void releaseCannotJoinReceiptOnlyEvictionOfAnotherGeneration() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord proven = new SandboxRecord("X", "http://sandbox", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set("proven", proven);
        gateway.getOrCreateProvider(config(TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, 60), "proven", "shell").join();
        gateway.deleteSandbox(proven).join();
        proven.setLastUsedTs(0);

        CompletableFuture<Void> eviction;
        CompletableFuture<GatewayResponse> release;
        synchronized (store) {
            // Hold off the worker's local finish until the replacement has registered its release.
            eviction = gateway.evictIdle(now(), ttlConfig());
            store.set("new-generation", expiredAliasRecord("X", TTL_LAUNCHER));
            release = gateway.releaseSandbox("new-generation", "delete");
        }
        eviction.get(5, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, release.get(5, TimeUnit.SECONDS).data());
        assertEquals(List.of("X"), CountingLifecycleProvider.deleteCalls);
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "a new generation needs its own DELETE even while the receipt is being settled");
        assertTrue(store.get("proven").isEmpty());
        assertTrue(store.get("new-generation").isEmpty());
    }

    @Test
    void completedReleaseSuccessIsNotReusedByANewPublishedIncarnation() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("cohort-owner", now(), config).join();
        assertEquals("X", store.get("cohort-owner").orElseThrow().getSandboxId());

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        AtomicReference<CompletableFuture<GatewayResponse>> recreated = new AtomicReference<>();

        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox("cohort-owner", "delete");
        // The hook runs when the owner's physical outcome has been published but before its local
        // settlement retires the attempt. A real gateway publication inside that window must mint
        // its own cohort instead of consuming the completed outcome of the old incarnation.
        whenManagedDeletionOutcomeCompletes(gateway, () -> {
            assertEquals("X", gateway.createNewSandbox("recreated-alias", now(), config).join().sandboxId(),
                    "the recreation window must publish through the real launcher path");
            recreated.set(gateway.releaseSandbox("recreated-alias", "delete"));
        });
        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertNotNull(recreated.get(), "the recreated publication must be released inside the owner's wire window");
        assertEquals(Boolean.TRUE, recreated.get().get(5, TimeUnit.SECONDS).data(),
                "the newly recreated target incarnation must settle on its own");
        assertEquals(List.of("X", "X"), CohortReleaseLauncher.deleteCalls(),
                "a new target incarnation must not consume the previous incarnation's completed success");
        assertTrue(store.get("cohort-owner").isEmpty());
        assertTrue(store.get("recreated-alias").isEmpty());
    }

    @Test
    void aFailedIncarnationAttemptDoesNotSuppressTheNextIncarnationsDelete() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("failed-owner", now(), config).join();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        AtomicReference<CompletableFuture<GatewayResponse>> next = new AtomicReference<>();

        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox("failed-owner", "delete");
        whenManagedDeletionOutcomeCompletes(gateway, () -> {
            assertEquals("X", gateway.createNewSandbox("next-alias", now(), config).join().sandboxId(),
                    "the next incarnation must be published through the real launcher path");
            next.set(gateway.releaseSandbox("next-alias", "delete"));
        });
        wire.completeExceptionally(new IllegalStateException("old incarnation failed"));

        assertEquals(Boolean.FALSE, owner.get(5, TimeUnit.SECONDS).data(),
                "the old incarnation's wire failure must fail its own release");
        assertNotNull(next.get());
        assertEquals(Boolean.TRUE, next.get().get(5, TimeUnit.SECONDS).data(),
                "the new incarnation must run its own DELETE instead of inheriting the old failure");
        assertEquals(List.of("X", "X"), CohortReleaseLauncher.deleteCalls(),
                "the new cohort may only start once the failed physical invocation has settled");
        assertTrue(store.get("failed-owner").isPresent(),
                "the failed old cohort restores only its own record");
        assertTrue(store.get("next-alias").isEmpty());
    }

    @Test
    void unchangedPreDeployPinPublishedDuringCompletedDeleteConsumesTheOldPhysicalOutcome()
            throws Exception {
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRegistry.registerLauncher("pre_deploy", PreDeployPinLauncher.class);
        PreDeployPinLauncher.reset();
        SandboxGatewayConfig config = pinnedPreDeployConfig();
        String ownerKey = "pre-deploy-window-owner";
        String aliasKey = "pre-deploy-window-alias";
        store.set(ownerKey, aliasRecord("X", "pre_deploy"));

        CompletableFuture<Void> wire = new CompletableFuture<>();
        PreDeployPinLauncher.holdFirstDelete(wire);
        AtomicReference<CompletableFuture<GatewayResponse>> alias = new AtomicReference<>();
        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox(ownerKey, "delete");
        // The legacy owner's outcome is already published but its attempt is still registered.
        // The pre-deployment launcher only resolves the configured pin, so resolving the same X
        // in this window is an alias of the existing incarnation, not a physical recreation.
        whenManagedDeletionOutcomeCompletes(gateway, () -> {
            assertEquals("X", gateway.createNewSandbox(aliasKey, now(), config).join().sandboxId(),
                    "the alias window must resolve the pin through the real launcher path");
            alias.set(gateway.releaseSandbox(aliasKey, "delete"));
        });
        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertNotNull(alias.get(), "the unchanged alias must be released inside the old attempt's window");
        assertEquals(Boolean.TRUE, alias.get().get(5, TimeUnit.SECONDS).data(),
                "the unchanged pin alias must consume the old attempt's completed success");
        assertEquals(List.of("start:X", "settled:X"), PreDeployPinLauncher.deleteEvents(),
                "an unchanged pin alias must not issue a second DELETE for the same physical sandbox");
        assertTrue(store.get(ownerKey).isEmpty());
        assertTrue(store.get(aliasKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void authoritativeProviderRepublicationInCompletedDeleteWindowIssuesItsOwnProviderDelete() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        String ownerKey = "provider-window-owner";
        String republishedKey = "provider-window-republished";
        store.set(ownerKey, aliasRecord("X", LAUNCHER));
        store.set(republishedKey, providerRecord("X", "http://sandbox"));
        gateway.getOrCreateProvider(config, republishedKey, "shell").join();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        AtomicReference<CompletableFuture<GatewayResponse>> republished = new AtomicReference<>();
        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox(ownerKey, "delete");
        // The authoritative provider publication is a new incarnation even though it resolves the
        // same id. It must not join the completed legacy attempt and must run its own DELETE.
        whenManagedDeletionOutcomeCompletes(gateway, () -> {
            GatePublishingProvider.releasePublishAction();
            assertTrue(GatePublishingProvider.instance().publish("X"),
                    "the authoritative provider publication must be accepted in the window");
            republished.set(gateway.releaseSandbox(republishedKey, "delete"));
        });
        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertNotNull(republished.get(), "the republication must be released inside the old attempt's window");
        assertEquals(Boolean.TRUE, republished.get().get(5, TimeUnit.SECONDS).data(),
                "the authoritative republication must settle on its own");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "only the old legacy incarnation may use the launcher DELETE");
        assertEquals(1, GatePublishingProvider.deleteCount("X"),
                "a same-ID authoritative publication must issue its own provider DELETE");
        assertTrue(store.get(ownerKey).isEmpty());
        assertTrue(store.get(republishedKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void unchangedLegacyAliasSharesTheAttemptCreatedBeforeANewPublication() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        store.set("legacy-owner", aliasRecord("X", LAUNCHER));
        store.set("legacy-alias", aliasRecord("X", LAUNCHER));
        // A new publication of the same physical target belongs to a new cohort, but it must not
        // change the cohort already carried by the raw legacy records or the attempt they share.
        gateway.createNewSandbox("new-incarnation", now(), config).join();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        AtomicReference<CompletableFuture<GatewayResponse>> alias = new AtomicReference<>();
        store.afterNextSet = () -> alias.set(gateway.releaseSandbox("legacy-alias", "delete"));

        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox("legacy-owner", "delete");
        whenManagedDeletionOutcomeCompletes(gateway,
                () -> store.set("legacy-alias", aliasRecord("X", LAUNCHER)));
        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(1, CohortReleaseLauncher.deleteCalls().size());
        assertNotNull(alias.get());
        assertEquals(Boolean.TRUE, alias.get().get(5, TimeUnit.SECONDS).data());
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "an unchanged legacy alias must consume the original attempt's successful outcome");
        assertTrue(store.get("legacy-owner").isEmpty());
        assertTrue(store.get("legacy-alias").isEmpty());
        assertEquals("X", store.get("new-incarnation").orElseThrow().getSandboxId());
    }

    @Test
    void ttlSettlesDistinctTargetCohortsWithoutOverlappingPhysicalRequests() throws Exception {
        SandboxRegistry.registerLauncher(COHORT_TTL_LAUNCHER, CohortTtlLauncher.class);
        CohortTtlLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(COHORT_TTL_LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("ttl-published", now(), config).join();
        store.get("ttl-published").orElseThrow().setLastUsedTs(0);
        store.set("ttl-legacy", expiredAliasRecord("X", COHORT_TTL_LAUNCHER));

        List<Thread> preexistingWorkers = gatewayEvictionThreads();
        CompletableFuture<Void> firstWire = new CompletableFuture<>();
        CohortTtlLauncher.holdFirstDelete(firstWire);
        CompletableFuture<Void> eviction = gateway.evictIdle(now(), config(COHORT_TTL_LAUNCHER, SANDBOX_TYPE, 1));
        // Both claims are committed and handed off before the sweep returns. Observe the two
        // accepted workers at their own settlement barrier first; only then is the single visible
        // DELETE meaningful, because a worker that never reached its barrier could otherwise race
        // the count sample without exposing the missing sequencing.
        boolean bothWorkersBlocked = awaitBothSettlementBlockedWorkers(
                preexistingWorkers, CohortTtlLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS);
        assertEquals(1, CohortTtlLauncher.deleteCalls().size(),
                "the second cohort must not start a DELETE before the first invocation settles");
        assertTrue(bothWorkersBlocked,
                "both accepted TTL workers must be blocked in settlement on their invocation barrier");
        assertEquals(2, gatewayMap(gateway, "managedDeletions").size(),
                "each accepted target cohort must own its managed attempt while both workers settle");
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey("ttl-published"),
                "the published cohort's claim must be installed while its worker settles");
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey("ttl-legacy"),
                "the legacy cohort's claim must be installed while its worker settles");

        firstWire.complete(null);
        assertTrue(awaitCallCount(CohortTtlLauncher.deleteCalls(), 2, 5, TimeUnit.SECONDS),
                "a distinct target cohort must not join the completed attempt of another cohort");
        eviction.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("X", "X"), CohortTtlLauncher.deleteCalls());
        assertEquals(List.of("start:X", "settled:X", "start:X", "settled:X"),
                CohortTtlLauncher.deleteEvents(),
                "the second cohort DELETE must start only after the first one settled");
        assertTrue(store.get("ttl-published").isEmpty());
        assertTrue(store.get("ttl-legacy").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
        assertEvictionWorkerDeleteThreads(CohortTtlLauncher.deleteThreads(), 2);
    }

    @Test
    void authoritativeSameIdRepublicationKeepsItsOwnCohortAcrossACopyingStore() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig ownerConfig = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("copied-owner", now(), ownerConfig).join();
        // Copy the exact published generation, including the store witness, so the alias would
        // resolve the owner's cohort unless the authoritative provider publication supersedes it.
        SandboxRecord copiedGeneration = store.get("copied-owner").orElseThrow();
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        store.set("copied-republished", copiedGeneration);
        gateway.getOrCreateProvider(providerConfig, "copied-republished", "shell").join();

        CompletableFuture<Void> ownerWire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(ownerWire);
        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox("copied-owner", "delete");
        GatePublishingProvider.releasePublishAction();
        assertTrue(GatePublishingProvider.instance().publish("X"));
        CompletableFuture<GatewayResponse> republished =
                gateway.releaseSandbox("copied-republished", "delete");
        ownerWire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, republished.get(5, TimeUnit.SECONDS).data(),
                "the same-ID authoritative republication must run its own physical deletion");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls());
        assertEquals(1, GatePublishingProvider.deleteCount("X"),
                "a copying store must preserve the published cohort instead of joining the old attempt");
        assertTrue(store.get("copied-owner").isEmpty());
        assertTrue(store.get("copied-republished").isEmpty());
    }

    @Test
    void publicDeleteReceiptDoesNotCoverFreshIncarnationCopiedOverItsAlias() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        String ownerKey = "receipt-copy-owner";
        String aliasKey = "receipt-copy-alias";
        store.set(ownerKey, providerRecord("X", "http://sandbox"));
        // Acquiring the provider stamps the exact published X generation onto the record; the alias
        // then receives a byte-for-byte copy of that same stored generation.
        gateway.getOrCreateProvider(providerConfig, ownerKey, "shell").join();
        store.set(aliasKey, store.get(ownerKey).orElseThrow());
        gateway.getOrCreateProvider(providerConfig, aliasKey, "shell").join();

        SandboxRecord aliasSnapshot = store.get(aliasKey).orElseThrow();
        gateway.deleteSandbox(aliasSnapshot).join();
        assertEquals(1, GatePublishingProvider.deleteCount("X"),
                "the provider-backed public DELETE must physically delete X exactly once");
        assertTrue(gatewayMap(gateway, "confirmedDeletions").containsKey(aliasKey),
                "the confirmed public DELETE must leave a receipt for the alias generation");

        // Recreate the same physical id authoritatively for the owner. The public DELETE detached
        // every matching provider, so the owner provider must be acquired again first.
        GatePublishingProvider publisher = (GatePublishingProvider) gateway.getOrCreateProvider(
                providerConfig, ownerKey, "shell").join();
        GatePublishingProvider.releasePublishAction();
        assertTrue(publisher.publish("X"),
                "the same-id authoritative publication must be accepted");
        assertEquals("X", store.get(ownerKey).orElseThrow().getSandboxId());

        // A copying store carries the generation witness with the metadata. Overwriting the alias
        // with the fresh incarnation would inherit the old witness unless the publication renews it.
        store.set(aliasKey, store.get(ownerKey).orElseThrow());

        GatewayResponse release = gateway.releaseSandbox(aliasKey, "delete").join();

        assertEquals(Boolean.TRUE, release.data(), "the fresh incarnation must settle its release");
        assertEquals(List.of("X"), RaceLauncher.deletedSandboxIds,
                "the stale receipt must not suppress the fresh incarnation's own physical DELETE");
        assertEquals(1, GatePublishingProvider.deleteCount("X"),
                "the receipt must not license a second provider DELETE for the fresh incarnation");
        assertTrue(store.get(aliasKey).isEmpty());
        assertEquals("X", store.get(ownerKey).orElseThrow().getSandboxId(),
                "the unrelated owner incarnation must stay resident");
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void pausedRetainedCapabilityDoesNotCoverFreshIncarnationCopiedOverItsAlias() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        RaceLauncher.reset();
        GatePublishingProvider.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        String ownerKey = "retained-copy-owner";
        String aliasKey = "retained-copy-alias";
        store.set(ownerKey, providerRecord("X", "http://sandbox"));
        gateway.getOrCreateProvider(providerConfig, ownerKey, "shell").join();
        store.set(aliasKey, store.get(ownerKey).orElseThrow());
        gateway.getOrCreateProvider(providerConfig, aliasKey, "shell").join();

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(aliasKey, "pause").join().data());
        assertTrue(gatewayMap(gateway, "retainedDeleters").containsKey(aliasKey),
                "pause must retain the provider capability bound to the old generation");
        assertEquals(SandboxStatus.PAUSED, store.get(aliasKey).orElseThrow().getStatus());

        GatePublishingProvider publisher = (GatePublishingProvider) gateway.getOrCreateProvider(
                providerConfig, ownerKey, "shell").join();
        GatePublishingProvider.releasePublishAction();
        assertTrue(publisher.publish("X"),
                "the same-id authoritative publication must be accepted");
        store.set(aliasKey, store.get(ownerKey).orElseThrow());

        GatewayResponse release = gateway.releaseSandbox(aliasKey, "delete").join();

        assertEquals(Boolean.TRUE, release.data(), "the fresh incarnation must settle its release");
        assertEquals(0, GatePublishingProvider.deleteCount("X"),
                "the old paused capability must not delete the fresh incarnation");
        assertEquals(List.of("X"), RaceLauncher.deletedSandboxIds,
                "the fresh incarnation must supply its own legitimate physical DELETE exactly once");
        assertTrue(store.get(aliasKey).isEmpty());
        assertFalse(gatewayMap(gateway, "retainedDeleters").containsKey(aliasKey),
                "a physical release must retire the stale retained capability");
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void sameInMemoryRecordAliasSharesTheCompletedPublishedCohortOutcome() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("completed-alias-owner", now(), config).join();
        SandboxRecord published = store.get("completed-alias-owner").orElseThrow();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        AtomicReference<CompletableFuture<GatewayResponse>> alias = new AtomicReference<>();
        CompletableFuture<GatewayResponse> owner =
                gateway.releaseSandbox("completed-alias-owner", "delete");
        // The hook runs when the owner's physical outcome is already published but before its
        // settlement retires the attempt. The same stored record object then appears under a
        // second key and must consume that live cohort outcome instead of starting another DELETE.
        whenManagedDeletionOutcomeCompletes(gateway, () -> {
            store.set("completed-record-alias", published);
            alias.set(gateway.releaseSandbox("completed-record-alias", "delete"));
        });
        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertNotNull(alias.get(), "the alias must be released inside the owner's outcome window");
        assertEquals(Boolean.TRUE, alias.get().get(5, TimeUnit.SECONDS).data(),
                "the same published generation under another key must share the owner's success");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "a completed cohort success must not issue a second physical DELETE for its alias");
        assertTrue(store.get("completed-alias-owner").isEmpty());
        assertTrue(store.get("completed-record-alias").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void sameInMemoryRecordAliasObservesTheInFlightFailedOutcomeForBothKeys() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("failed-alias-owner", now(), config).join();
        SandboxRecord published = store.get("failed-alias-owner").orElseThrow();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> owner =
                gateway.releaseSandbox("failed-alias-owner", "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the owner must have started the only physical DELETE");

        store.set("failed-record-alias", published);
        CompletableFuture<GatewayResponse> alias =
                gateway.releaseSandbox("failed-record-alias", "delete");
        assertTrue(awaitPendingKey(gateway, "failed-record-alias", 5, TimeUnit.SECONDS),
                "the alias must enroll on the in-flight attempt of its published generation");
        assertFalse(alias.isDone(), "the alias must wait for the shared physical outcome");
        assertEquals(1, CohortReleaseLauncher.deleteCalls().size(),
                "the alias must not start a second DELETE while the owner is pending");

        wire.completeExceptionally(new IllegalStateException("shared same-record failure"));

        assertEquals(Boolean.FALSE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.FALSE, alias.get(5, TimeUnit.SECONDS).data(),
                "the alias must observe the same failure instead of starting a later successful DELETE");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "the shared failure must not trigger a second physical DELETE");
        assertSame(published, store.get("failed-alias-owner").orElseThrow(),
                "the owner must restore its own record");
        assertSame(published, store.get("failed-record-alias").orElseThrow(),
                "the alias must restore its own record");
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void copiedPublishedRecordAliasSharesOnePhysicalSuccessAcrossKeys() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("copied-alias-owner", now(), config).join();
        SandboxRecord published = store.get("copied-alias-owner").orElseThrow();
        store.set("copied-alias-peer", published);

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> owner =
                gateway.releaseSandbox("copied-alias-owner", "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the owner must have started the only physical DELETE");
        CompletableFuture<GatewayResponse> alias =
                gateway.releaseSandbox("copied-alias-peer", "delete");
        assertTrue(awaitPendingKey(gateway, "copied-alias-peer", 5, TimeUnit.SECONDS),
                "the copied alias must enroll on the owner's active attempt");
        assertFalse(alias.isDone(), "the copied alias must wait for the shared physical outcome");
        assertEquals(1, CohortReleaseLauncher.deleteCalls().size(),
                "a copied alias of the same generation must not start a second DELETE");

        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, alias.get(5, TimeUnit.SECONDS).data(),
                "the copied alias must consume the owner's physical success");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "a copied alias must share exactly one physical DELETE");
        assertTrue(store.get("copied-alias-owner").isEmpty());
        assertTrue(store.get("copied-alias-peer").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void copiedPublishedRecordAliasSharesThePhysicalFailureAndRestoresBothKeys() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("copied-failed-owner", now(), config).join();
        SandboxRecord ownerSnapshot = store.get("copied-failed-owner").orElseThrow();
        store.set("copied-failed-peer", ownerSnapshot);
        SandboxRecord aliasSnapshot = store.get("copied-failed-peer").orElseThrow();
        assertEquals(ownerSnapshot.getMetadata(), aliasSnapshot.getMetadata(),
                "the copied alias must preserve the published generation witness");

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> owner =
                gateway.releaseSandbox("copied-failed-owner", "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the owner must have started the only physical DELETE");
        CompletableFuture<GatewayResponse> alias =
                gateway.releaseSandbox("copied-failed-peer", "delete");
        assertTrue(awaitPendingKey(gateway, "copied-failed-peer", 5, TimeUnit.SECONDS),
                "the copied alias must enroll on the owner's active attempt");

        wire.completeExceptionally(new IllegalStateException("shared copied failure"));

        assertEquals(Boolean.FALSE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.FALSE, alias.get(5, TimeUnit.SECONDS).data(),
                "the copied alias must observe the shared failure, not run its own later DELETE");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "the shared failure must produce exactly one physical DELETE");
        SandboxRecord restoredOwner = store.get("copied-failed-owner").orElseThrow();
        SandboxRecord restoredAlias = store.get("copied-failed-peer").orElseThrow();
        assertEquals(ownerSnapshot.getMetadata(), restoredOwner.getMetadata(),
                "the owner must restore its own generation");
        assertEquals(aliasSnapshot.getMetadata(), restoredAlias.getMetadata(),
                "the alias must restore its own generation");
        assertEquals(SandboxStatus.RUNNING, restoredOwner.getStatus());
        assertEquals(SandboxStatus.RUNNING, restoredAlias.getStatus());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void capabilityLessCopiedAliasJoinsThePublishedCohortOutcome() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerLauncher(NO_DELETE_LAUNCHER, NoDeleteRaceLauncher.class);
        CohortReleaseLauncher.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("capability-less-owner", now(), config).join();
        SandboxRecord capabilityLess = store.get("capability-less-owner").orElseThrow();
        // Keep the generation witness and canonical target but strip every deletion capability:
        // only a cohort lookup that finds the published binding can settle this alias.
        capabilityLess.setLauncherType(NO_DELETE_LAUNCHER);
        store.set("capability-less-alias", capabilityLess);

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> owner =
                gateway.releaseSandbox("capability-less-owner", "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the capable owner must start the only physical DELETE");
        CompletableFuture<GatewayResponse> alias =
                gateway.releaseSandbox("capability-less-alias", "delete");
        assertTrue(awaitPendingKey(gateway, "capability-less-alias", 5, TimeUnit.SECONDS),
                "the capability-less alias must enroll on the published cohort attempt");
        assertFalse(alias.isDone(), "the alias must wait for the owner's physical outcome");

        wire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, alias.get(5, TimeUnit.SECONDS).data(),
                "a capability-less alias of the same published generation must share the outcome");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "the capability-less alias must not attempt or fail its own physical DELETE");
        assertTrue(store.get("capability-less-owner").isEmpty());
        assertTrue(store.get("capability-less-alias").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void heldTtlOwnerAndFollowerWithThrowingGetterSharePhysicalSuccess() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        TtlLauncher.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("getter-follower", new SandboxRecord(
                "X", "http://sandbox", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxGatewayConfig providerConfig = config(TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(providerConfig, "getter-follower", "shell").join();
        store.get("getter-follower").orElseThrow().setLastUsedTs(now());
        ThrowingGetterProvider.throwOnce();
        store.set("getter-owner", expiredAliasRecord("X", TTL_LAUNCHER));
        CompletableFuture<Void> gate = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", gate);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitPendingKey(gateway, "getter-owner", 5, TimeUnit.SECONDS));

        CompletableFuture<GatewayResponse> follower =
                gateway.releaseSandbox("getter-follower", "delete");
        assertTrue(awaitPendingKey(gateway, "getter-follower", 5, TimeUnit.SECONDS),
                "the follower must join the committed TTL deletion without invoking its getter");
        assertFalse(follower.isDone(), "the follower must wait for the shared physical outcome");
        assertEquals(1, TtlLauncher.deleteCalls.size());

        gate.complete(null);

        eviction.get(10, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, follower.get(10, TimeUnit.SECONDS).data(),
                "the follower must consume the owner's physical success");
        assertTrue(store.get("getter-owner").isEmpty());
        assertTrue(store.get("getter-follower").isEmpty());
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "the follower must not issue a second wire attempt");
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty(),
                "the throwing getter must never be evaluated for a follower settlement");
    }

    @Test
    void followerContinuationWaitingForOwnerPendingEndpointDoesNotBlockSettlement() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("callback-owner", expiredAliasRecord("X", TTL_LAUNCHER));
        SandboxRecord followerRecord = expiredAliasRecord("X", TTL_LAUNCHER);
        followerRecord.setLastUsedTs(now());
        store.set("callback-follower", followerRecord);
        CompletableFuture<Void> gate = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", gate);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitPendingKey(gateway, "callback-owner", 5, TimeUnit.SECONDS));
        CompletableFuture<SandboxEndpoint> ownerEndpoint =
                gateway.getEndpoint(ttlConfig(), "callback-owner");
        assertFalse(ownerEndpoint.isDone(),
                "the owner endpoint must be parked on the accepted TTL pending barrier");

        CompletableFuture<GatewayResponse> release =
                gateway.releaseSandbox("callback-follower", "delete");
        AtomicReference<SandboxEndpoint> endpointRef = new AtomicReference<>();
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        CountDownLatch callbackDone = new CountDownLatch(1);
        release.whenComplete((response, error) -> {
            try {
                if (error != null) {
                    throw new CompletionException(error);
                }
                endpointRef.set(ownerEndpoint.get(5, TimeUnit.SECONDS));
            } catch (Throwable failure) {
                callbackFailure.set(failure);
            } finally {
                callbackDone.countDown();
            }
        });

        gate.complete(null);

        eviction.get(10, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, release.get(10, TimeUnit.SECONDS).data());
        assertTrue(callbackDone.await(10, TimeUnit.SECONDS),
                "the follower callback must finish after the owner pending barrier is notified");
        assertTrue(callbackFailure.get() == null,
                "the follower callback must not time out waiting for the owner pending: "
                        + callbackFailure.get());
        assertNotNull(endpointRef.get(), "the owner endpoint must resolve after its shared DELETE");
        assertEquals("sb-ttl-1", endpointRef.get().sandboxId());
    }

    @Test
    void queuedSuccessorInAnotherCohortCannotDeadlockTheReleaseThatUnblocksIt() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);

        store.set("queued-owner", aliasRecord("X", LAUNCHER));
        gateway.createNewSandbox("queued-successor", now(), config).join();
        assertEquals("X", store.get("queued-successor").orElseThrow().getSandboxId(),
                "the successor must name the same physical target as the raw legacy owner");

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> ownerRelease =
                gateway.releaseSandbox("queued-owner", "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the first cohort must own the held physical DELETE");
        CompletableFuture<SandboxEndpoint> ownerEndpoint =
                gateway.getEndpoint(config, "queued-owner");
        assertFalse(ownerEndpoint.isDone(),
                "the owner endpoint must be parked on the owner's pending barrier");

        CompletableFuture<GatewayResponse> successorRelease =
                gateway.releaseSandbox("queued-successor", "delete");
        assertTrue(awaitPendingKey(gateway, "queued-successor", 5, TimeUnit.SECONDS),
                "the successor must register its own managed deletion");
        assertFalse(successorRelease.isDone(),
                "the successor must wait for the held owner invocation");
        assertEquals(1, CohortReleaseLauncher.deleteCalls().size(),
                "the queued successor must not overlap the owner's physical DELETE");

        AtomicReference<SandboxEndpoint> endpointRef = new AtomicReference<>();
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        CountDownLatch callbackDone = new CountDownLatch(1);
        successorRelease.whenComplete((response, error) -> {
            try {
                if (error != null) {
                    throw new CompletionException(error);
                }
                assertEquals(Boolean.TRUE, response.data());
                endpointRef.set(ownerEndpoint.get(5, TimeUnit.SECONDS));
            } catch (Throwable failure) {
                callbackFailure.set(failure);
            } finally {
                callbackDone.countDown();
            }
        });

        wire.complete(null);

        assertEquals(Boolean.TRUE, ownerRelease.get(10, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, successorRelease.get(10, TimeUnit.SECONDS).data());
        assertTrue(callbackDone.await(10, TimeUnit.SECONDS),
                "the successor callback must finish after the owner barrier is notified");
        assertTrue(callbackFailure.get() == null,
                "the successor callback must not time out on the owner endpoint: " + callbackFailure.get());
        assertNotNull(endpointRef.get(), "the owner endpoint must resolve after the shared ordering");
        assertEquals("X", endpointRef.get().sandboxId());
        assertEquals(List.of("X", "X"), CohortReleaseLauncher.deleteCalls(),
                "each cohort must perform exactly one physical DELETE");
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletionTargets", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
        assertTrue(store.get("queued-successor").isEmpty());
        assertEquals("X", store.get("queued-owner").orElseThrow().getSandboxId(),
                "the owner endpoint acquisition must publish a fresh generation");
    }

    @Test
    void failedSuccessorPreparationDoesNotStrandTheRetriedTargetLane() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        TtlLauncher.reset();
        CohortReleaseLauncher.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig successorConfig = config(LAUNCHER, SANDBOX_TYPE, 60);

        store.set("lane-owner", aliasRecord("X", TTL_LAUNCHER));
        gateway.createNewSandbox("lane-successor", now(), successorConfig).join();
        assertEquals("X", store.get("lane-successor").orElseThrow().getSandboxId(),
                "the successor must name the same physical target as the raw legacy owner");
        SandboxGatewayConfig successorProviderConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(successorProviderConfig, "lane-successor", "shell").join();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", wire);
        CompletableFuture<GatewayResponse> ownerRelease =
                gateway.releaseSandbox("lane-owner", "delete");
        assertTrue(awaitCallCount(TtlLauncher.deleteCalls, 1, 5, TimeUnit.SECONDS),
                "the legacy owner must hold the target's physical DELETE");
        CompletableFuture<Void> ownerTail = currentTargetInvocationTail(gateway);
        assertFalse(ownerTail.isDone(),
                "the held owner invocation must keep its target lane tail unresolved");

        SandboxRecord successorRecord = store.get("lane-successor").orElseThrow();
        AtomicReference<CompletableFuture<Void>> abandonedTail = new AtomicReference<>();
        ThrowingGetterProvider.throwOnceObserving(
                () -> abandonedTail.set(currentTargetInvocationTailUnchecked(gateway)));
        GatewayResponse failed = gateway.releaseSandbox("lane-successor", "delete")
                .get(5, TimeUnit.SECONDS);

        assertEquals(Boolean.FALSE, failed.data(),
                "a getter failure during preparation must fail the successor's release");
        assertNotNull(abandonedTail.get(), "the failing attempt must be observable while registered");
        assertNotSame(ownerTail, abandonedTail.get(),
                "the failed attempt must install its own lane tail instead of reusing the owner's");
        assertFalse(abandonedTail.get().isDone(),
                "an abandoned owner must bridge its invocation tail to the still-live predecessor, "
                        + "never complete it before the wire settled");
        assertSame(successorRecord, store.get("lane-successor").orElseThrow(),
                "the failed preparation must restore the successor record for retry");
        assertSame(provider, gateway.getOrCreateProvider(
                successorProviderConfig, "lane-successor", "shell").join(),
                "the failed preparation must restore the detached provider capability");
        assertFalse(gatewayMapUnchecked(gateway, "pendingReleases").containsKey("lane-successor"),
                "the failed preparation must clear its own pending barrier");
        assertEquals(List.of("X"), TtlLauncher.deleteCalls);
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty());

        CompletableFuture<GatewayResponse> retry = gateway.releaseSandbox("lane-successor", "delete");
        assertTrue(awaitPendingKey(gateway, "lane-successor", 5, TimeUnit.SECONDS),
                "the retry must register a fresh managed deletion behind the held owner");
        Object retryDeletion = managedDeletionNotSettledWith(gateway, ownerTail);
        CompletableFuture<Void> retryPredecessor = managedDeletionPredecessor(retryDeletion);
        assertFalse(retryPredecessor.isDone(),
                "the retry must never be chained after a completed abandoned tail");
        assertTrue(retryPredecessor == abandonedTail.get() || retryPredecessor == ownerTail,
                "the retry must wait for the abandoned bridge or the live owner invocation");
        assertFalse(retry.isDone(), "the retry must stay queued behind the owner's held DELETE");
        assertEquals(List.of("X"), TtlLauncher.deleteCalls);
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty());

        ThrowingGetterProvider.requireSettledBeforeDelete(wire);
        wire.complete(null);

        assertEquals(Boolean.TRUE, ownerRelease.get(10, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, retry.get(10, TimeUnit.SECONDS).data(),
                "the retry must reach its provider DELETE instead of the abandoned first tail");
        assertEquals(Boolean.TRUE, ThrowingGetterProvider.deleteSawSettledRequirement(),
                "the retry provider DELETE must enter only after the owner wire settled");
        assertTrue(abandonedTail.get().isDone(),
                "the abandoned tail must resolve once its predecessor invocation settles");
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "the legacy owner must perform exactly one physical DELETE");
        assertEquals(List.of("X"), ThrowingGetterProvider.deletedSandboxIds,
                "the retried successor must perform exactly one provider DELETE");
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletionTargets", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
        assertTrue(store.get("lane-owner").isEmpty());
        assertTrue(store.get("lane-successor").isEmpty());
    }

    @Test
    void repeatedAbandonedPreparationsDoNotOverflowOrStrandTheTargetLane() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        TtlLauncher.reset();
        CohortReleaseLauncher.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig successorConfig = config(LAUNCHER, SANDBOX_TYPE, 60);
        SandboxGatewayConfig successorProviderConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);

        store.set("chain-owner", aliasRecord("X", TTL_LAUNCHER));
        gateway.createNewSandbox("chain-successor", now(), successorConfig).join();
        SandboxRecord successor = store.get("chain-successor").orElseThrow();
        assertEquals("X", successor.getSandboxId(),
                "the successor must name the same physical target as the raw legacy owner");
        Object provider = gateway.getOrCreateProvider(
                successorProviderConfig, "chain-successor", "shell").join();

        CompletableFuture<Void> ownerWire = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", ownerWire);
        CompletableFuture<GatewayResponse> ownerRelease =
                gateway.releaseSandbox("chain-owner", "delete");
        assertTrue(awaitCallCount(TtlLauncher.deleteCalls, 1, 5, TimeUnit.SECONDS),
                "the legacy owner must hold the target's physical DELETE");
        CompletableFuture<Void> ownerTail = currentTargetInvocationTail(gateway);
        assertFalse(ownerTail.isDone(),
                "the held owner invocation must keep its target lane tail unresolved");

        // The defect this covers bridged each abandoned attempt with a recursive whenComplete
        // chain that overflows a default 1 MB stack at roughly a thousand links, so this chain is
        // long enough to strand the newest tail without a smaller stack or a larger heap.
        final int abandonedPreparations = 2_000;
        CompletableFuture<Void> previousTail = ownerTail;
        for (int attempt = 0; attempt < abandonedPreparations; attempt++) {
            ThrowingGetterProvider.throwOnce();
            GatewayResponse failed = gateway.releaseSandbox("chain-successor", "delete")
                    .get(5, TimeUnit.SECONDS);

            assertEquals(StatusCode.ERROR.getCode(), failed.code(),
                    "attempt " + attempt + " must fail in preparation");
            assertEquals(Boolean.FALSE, failed.data(),
                    "attempt " + attempt + " must not report a false success");
            assertSame(successor, store.get("chain-successor").orElseThrow(),
                    "attempt " + attempt + " must restore the successor record for retry");
            assertSame(provider, gateway.getOrCreateProvider(
                    successorProviderConfig, "chain-successor", "shell").join(),
                    "attempt " + attempt + " must restore the provider capability");
            assertFalse(gatewayMap(gateway, "pendingReleases").containsKey("chain-successor"),
                    "attempt " + attempt + " must clear its own pending barrier");
            assertFalse(gatewayMap(gateway, "releaseEpochs").containsKey("chain-successor"),
                    "attempt " + attempt + " must clear its own release epoch");
            assertEquals(1, gatewayMap(gateway, "managedDeletions").size(),
                    "attempt " + attempt + " must retire from managedDeletions");
            assertEquals(1, gatewayMap(gateway, "managedDeletionTargets").size(),
                    "attempt " + attempt + " must retire its target registration");
            CompletableFuture<Void> abandonedTail = currentTargetInvocationTail(gateway);
            assertNotSame(previousTail, abandonedTail,
                    "attempt " + attempt + " must install a fresh abandoned tail");
            assertFalse(abandonedTail.isDone(),
                    "attempt " + attempt + " must keep its tail pending behind the owner wire");
            previousTail = abandonedTail;
        }
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "the owner must perform exactly one physical DELETE");
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty(),
                "no abandoned preparation may reach the provider DELETE");

        ThrowingGetterProvider.requireSettledBeforeDelete(ownerWire);
        CompletableFuture<GatewayResponse> retry = gateway.releaseSandbox("chain-successor", "delete");
        assertFalse(retry.isDone(), "the retry must stay queued behind the owner's held DELETE");
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty());

        ownerWire.complete(null);

        assertEquals(Boolean.TRUE, ownerRelease.get(10, TimeUnit.SECONDS).data(),
                "the owner must finish once its wire settles");
        assertTrue(previousTail.isDone(),
                "the newest abandoned tail must resolve once the owner invocation settles");
        assertEquals(Boolean.TRUE, retry.get(10, TimeUnit.SECONDS).data(),
                "the retry must reach its provider DELETE instead of a stranded tail");
        assertEquals(Boolean.TRUE, ThrowingGetterProvider.deleteSawSettledRequirement(),
                "the retry provider DELETE must enter only after the owner wire settled");
        assertEquals(List.of("X"), TtlLauncher.deleteCalls,
                "the legacy owner must perform exactly one physical DELETE");
        assertEquals(List.of("X"), ThrowingGetterProvider.deletedSandboxIds,
                "the retried successor must perform exactly one provider DELETE");
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletionTargets", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
        assertTrue(store.get("chain-owner").isEmpty());
        assertTrue(store.get("chain-successor").isEmpty());
    }

    @Test
    void reentrantAliasInsideFailedRollbackSharesTheAbandonedPreparationFailure() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        CohortReleaseLauncher.reset();
        ThrowingGetterProvider.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("reentrant-owner", now(), config).join();
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(
                providerConfig, "reentrant-owner", "shell").join();
        SandboxRecord published = store.get("reentrant-owner").orElseThrow();
        store.set("reentrant-alias", published);
        assertSame(published, store.get("reentrant-alias").orElseThrow(),
                "the alias must carry the exact same published generation and cohort marker");

        AtomicReference<CompletableFuture<GatewayResponse>> alias = new AtomicReference<>();
        AtomicBoolean aliasEnrolledWhileAbandonedAttemptIndexed = new AtomicBoolean();
        store.afterNextSet = () -> {
            aliasEnrolledWhileAbandonedAttemptIndexed.set(
                    gatewayMapUnchecked(gateway, "managedDeletions").size() == 1);
            alias.set(gateway.releaseSandbox("reentrant-alias", "delete"));
        };
        ThrowingGetterProvider.throwOnce();

        GatewayResponse failed = gateway.releaseSandbox("reentrant-owner", "delete")
                .get(5, TimeUnit.SECONDS);

        assertEquals(Boolean.FALSE, failed.data(),
                "the owner preparation failure must fail its release");
        assertTrue(aliasEnrolledWhileAbandonedAttemptIndexed.get(),
                "the alias must be released inside rollback while the abandoned attempt is indexed");
        assertNotNull(alias.get(), "the rollback hook must have released the reentrant alias");
        GatewayResponse aliasResult = alias.get().get(5, TimeUnit.SECONDS);
        assertEquals(Boolean.FALSE, aliasResult.data(),
                "the reentrant alias must terminate with the shared abandoned outcome");
        assertEquals(failed.message(), aliasResult.message(),
                "both the abandoned owner and its alias must observe the same preparation failure");

        assertSame(published, store.get("reentrant-owner").orElseThrow(),
                "the abandoned owner must restore its own record");
        assertSame(published, store.get("reentrant-alias").orElseThrow(),
                "the reentrant alias must restore its own record");
        assertSame(provider, gateway.getOrCreateProvider(
                providerConfig, "reentrant-owner", "shell").join(),
                "the abandoned owner rollback must restore its provider capability");
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty(),
                "the abandoned attempt and its alias must issue no physical DELETE");
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletionTargets", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void sameSweepUsableAliasSettlesWhilePeerGetterThrows() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(SANDBOX_TYPE, "shell", GatedLifecycleProvider.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        TtlLauncher.reset();
        GatedLifecycleProvider.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("mixed-throwing", new SandboxRecord(
                "X", "http://sandbox", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        SandboxRecord usable = expiredAliasRecord("X", TTL_LAUNCHER);
        store.set("mixed-usable", usable);
        gateway.getOrCreateProvider(
                config(TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, 60), "mixed-throwing", "shell").join();
        gateway.getOrCreateProvider(
                config(TTL_LAUNCHER, SANDBOX_TYPE, 60), "mixed-usable", "shell").join();
        store.get("mixed-throwing").orElseThrow().setLastUsedTs(0);
        usable.setLastUsedTs(0);
        ThrowingGetterProvider.failWithAssertionOnce();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        GatedLifecycleProvider.deleteFuture("X", gate);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitCallCount(GatedLifecycleProvider.deleteCalls, 1, 5, TimeUnit.SECONDS),
                "the usable alias must be elected despite the peer's broken getter");
        assertTrue(awaitPendingKey(gateway, "mixed-throwing", 5, TimeUnit.SECONDS),
                "the broken-getter alias must still enroll on the usable physical deletion");
        assertEquals(1, GatedLifecycleProvider.deleteCalls.size());
        assertFalse(eviction.isDone());

        gate.complete(null);

        eviction.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("X"), GatedLifecycleProvider.deleteCalls,
                "the usable alias must perform exactly one physical invocation");
        assertTrue(TtlLauncher.deleteCalls.isEmpty());
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty());
        assertTrue(store.get("mixed-throwing").isEmpty(),
                "the broken-getter peer must consume the shared success");
        assertTrue(store.get("mixed-usable").isEmpty());
    }

    @Test
    void singleGetterFailureRestoresRecordProviderAndPendingForRetry() {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", ThrowingGetterProvider.class);
        TtlLauncher.reset();
        ThrowingGetterProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord record = new SandboxRecord(
                "X", "http://sandbox", SandboxStatus.RUNNING,
                TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        record.setLastUsedTs(0);
        store.set("single-getter", record);
        gateway.getOrCreateProvider(
                config(TTL_LAUNCHER, PROVIDER_SANDBOX_TYPE, 60), "single-getter", "shell").join();
        record.setLastUsedTs(0);
        ThrowingGetterProvider.throwOnce();

        CompletionException failure = assertThrows(CompletionException.class,
                () -> gateway.evictIdle(now(), ttlConfig()).join());

        assertEquals("provider getter failed", failure.getCause().getMessage());
        assertSame(record, store.get("single-getter").orElseThrow(),
                "a single-key getter failure must restore the record for retry");
        assertTrue(TtlLauncher.deleteCalls.isEmpty());
        assertTrue(ThrowingGetterProvider.deletedSandboxIds.isEmpty());
        assertTrue(gatewayMapUnchecked(gateway, "pendingReleases").isEmpty());

        assertEquals(Boolean.TRUE, gateway.releaseSandbox("single-getter", "delete").join().data(),
                "the restored provider must support a retry after the getter failure");
        assertEquals(List.of("X"), ThrowingGetterProvider.deletedSandboxIds);
        assertTrue(store.get("single-getter").isEmpty());
    }

    @Test
    void failedJoinedReleaseRestoresRetainedDeleterForRetry() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, RaceLauncher.class);
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", CountingLifecycleProvider.class);
        RaceLauncher.reset();
        TtlLauncher.reset();
        CountingLifecycleProvider.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        store.set("joined-retained", new SandboxRecord(
                "X", "http://sandbox", SandboxStatus.RUNNING,
                LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash"));
        gateway.getOrCreateProvider(
                config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60), "joined-retained", "shell").join();
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("joined-retained", "pause").join().data());
        SandboxRecord paused = store.get("joined-retained").orElseThrow();
        store.set("joined-owner", expiredAliasRecord("X", TTL_LAUNCHER));
        CompletableFuture<Void> gate = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", gate);

        CompletableFuture<Void> eviction = gateway.evictIdle(now(), ttlConfig());
        assertTrue(awaitDeleteCalls(1, 5, TimeUnit.SECONDS));
        assertTrue(awaitPendingKey(gateway, "joined-owner", 5, TimeUnit.SECONDS));

        CompletableFuture<GatewayResponse> joined =
                gateway.releaseSandbox("joined-retained", "delete");
        assertTrue(awaitPendingKey(gateway, "joined-retained", 5, TimeUnit.SECONDS));
        gate.completeExceptionally(new IllegalStateException("shared retained delete failed"));
        assertThrows(CompletionException.class, eviction::join);
        assertEquals(Boolean.FALSE, joined.get(10, TimeUnit.SECONDS).data(),
                "the joined release must expose the shared physical failure");
        assertSame(paused, store.get("joined-retained").orElseThrow(),
                "the failed joined release must restore its own paused record");
        assertEquals(SandboxStatus.PAUSED, paused.getStatus());
        assertTrue(CountingLifecycleProvider.deleteCalls.isEmpty(),
                "the shared failure must not wire the follower's retained capability");

        TtlLauncher.deleteFuture("X", CompletableFuture.completedFuture(null));
        assertEquals(Boolean.TRUE, gateway.releaseSandbox("joined-retained", "delete").join().data(),
                "the retry must use the restored retained capability without provider getters");
        assertEquals(List.of("X"), CountingLifecycleProvider.deleteCalls);
        assertTrue(store.get("joined-retained").isEmpty());
    }

    @Test
    void launcherPublicationWriteFailureKeepsTheOldPublishedCohort() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        String ownerKey = "launch-write-owner";
        String aliasKey = "launch-write-alias";
        gateway.createNewSandbox(ownerKey, now(), config).join();
        SandboxRecord published = store.get(ownerKey).orElseThrow();
        Object publishedCohort = published.getMetadata().get(MANAGED_DELETION_COHORT_METADATA);
        assertNotNull(publishedCohort, "a launcher publication must mint a managed cohort marker");
        store.set(aliasKey, published);

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> alias = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the alias release must start the cohort's only physical DELETE");

        store.failNextSetFor(ownerKey);
        CompletableFuture<LaunchedSandbox> replacement = gateway.createNewSandbox(ownerKey, now(), config);
        CompletionException failure = assertThrows(CompletionException.class, replacement::join);
        assertEquals("restore failed", rootCause(failure).getMessage());
        SandboxRecord resident = store.get(ownerKey).orElseThrow();
        assertSame(published, resident,
                "a failed write must leave the previous record generation resident");
        assertEquals(publishedCohort,
                resident.getMetadata().get(MANAGED_DELETION_COHORT_METADATA),
                "a failed write must not replace the old owner's managed cohort");

        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(awaitPendingKey(gateway, ownerKey, 5, TimeUnit.SECONDS));
        assertFalse(owner.isDone(), "the old owner must join the alias cohort's physical outcome");
        assertEquals(1, CohortReleaseLauncher.deleteCalls().size(),
                "the failed replacement must not install a second cohort for the old record");

        wire.complete(null);

        assertEquals(Boolean.TRUE, alias.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data(),
                "the old owner must consume the alias cohort's success");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "the old owner and the alias must share one physical DELETE");
        assertTrue(store.get(ownerKey).isEmpty());
        assertTrue(store.get(aliasKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void launcherPublicationWriteFailureDiscardsDistinctUncommittedTarget() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        String key = "launch-write-distinct-target";
        gateway.createNewSandbox(key, now(), config).join();
        SandboxRecord resident = store.get(key).orElseThrow();
        assertEquals("X", resident.getSandboxId());
        CohortReleaseLauncher.nextLaunchId("Y");
        store.failNextSetFor(key);

        CompletableFuture<LaunchedSandbox> replacement = gateway.createNewSandbox(key, now(), config);
        CompletionException failure = assertThrows(CompletionException.class, replacement::join);

        assertEquals("restore failed", rootCause(failure).getMessage(),
                "best-effort cleanup must preserve the original publication failure");
        assertSame(resident, store.get(key).orElseThrow(),
                "the rejected write must leave the old record resident");
        assertEquals(List.of("Y"), CohortReleaseLauncher.deleteCalls(),
                "the successfully launched but uncommitted distinct target must be discarded once");
        assertTrue(gatewayMap(gateway, "activeOperations").isEmpty());
        assertTrue(gatewayMap(gateway, "releaseEpochs").isEmpty());
    }

    @Test
    void launcherCompensationClaimRejectsPublicDeleteAndSameTargetPublication() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        String key = "launcher-compensation-reservation";
        gateway.createNewSandbox(key, now(), config).join();
        SandboxRecord resident = store.get(key).orElseThrow();
        assertEquals("X", resident.getSandboxId());
        CohortReleaseLauncher.nextLaunchId("Y");
        CompletableFuture<Void> compensationWire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(compensationWire);
        store.failNextSetFor(key);

        CompletableFuture<LaunchedSandbox> failedPublication = gateway.createNewSandbox(key, now(), config);
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS));
        assertFalse(failedPublication.isDone(), "the original failure stays pending behind compensation");
        SandboxRecord uncommitted = new SandboxRecord(
                "Y", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, SANDBOX_TYPE, "hash");
        try {
            CompletionException publicFailure = assertThrows(CompletionException.class,
                    () -> gateway.deleteSandbox(uncommitted).join());
            assertTrue(rootCause(publicFailure).getMessage().contains("already being deleted"),
                    "public DELETE must observe the compensation reservation");
            CohortReleaseLauncher.nextLaunchId("Y");
            CompletableFuture<LaunchedSandbox> competingPublication =
                    gateway.createNewSandbox(key, now(), config);
            CompletionException publicationFailure = assertThrows(CompletionException.class,
                    competingPublication::join);
            assertTrue(rootCause(publicationFailure).getMessage().contains("already being deleted"),
                    "a new same-target launcher generation must not publish into active cleanup");
            assertSame(resident, store.get(key).orElseThrow());
            assertEquals("X", store.get(key).orElseThrow().getSandboxId());
            assertEquals(List.of("Y"), CohortReleaseLauncher.deleteCalls(),
                    "neither competitor may issue a second physical DELETE");
        } finally {
            compensationWire.complete(null);
        }

        CompletionException originalFailure = assertThrows(CompletionException.class, failedPublication::join);
        assertSame(store.lastSetFailure(), rootCause(originalFailure),
                "compensation must preserve the original publication exception");
        assertSame(resident, store.get(key).orElseThrow(),
                "same-target resident/protected state must remain untouched");
        assertTrue(awaitMapEmpty(gateway, "publicDeleteClaims", 5, TimeUnit.SECONDS),
                "settling cleanup must remove only its own reservation");
    }

    @Test
    void launcherBusyRejectionAfterFirstDeleteCompletesDoesNotCompensateAgain() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        String key = "launcher-busy-after-first-delete";
        gateway.createNewSandbox(key, now(), config).join();
        SandboxRecord resident = store.get(key).orElseThrow();
        CohortReleaseLauncher.nextLaunchId("Y");
        CompletableFuture<Void> firstDelete = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(firstDelete);
        store.failNextSetFor(key);
        CompletableFuture<LaunchedSandbox> failedPublication = gateway.createNewSandbox(key, now(), config);
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS));
        LaunchedSandbox secondLaunch = new LaunchedSandbox("http://sandbox", "Y");
        Method publish = SandboxGateway.class.getDeclaredMethod("publishLaunchRecord",
                String.class, LaunchedSandbox.class, SandboxLauncherConfig.class, double.class, long.class);
        publish.setAccessible(true);

        InvocationTargetException rejected = assertThrows(InvocationTargetException.class,
                () -> publish.invoke(gateway, key, secondLaunch, config.getLauncherConfig(), now(), 0L));
        Throwable rejection = rejected.getCause();
        assertTrue(rejection.getMessage().contains("already being deleted"));
        assertSame(resident, store.get(key).orElseThrow());

        firstDelete.complete(null);
        assertThrows(CompletionException.class, failedPublication::join);
        assertTrue(awaitMapEmpty(gateway, "publicDeleteClaims", 5, TimeUnit.SECONDS),
                "the first DELETE and its claim must finish before the generic catch is exercised");
        Method discard = SandboxGateway.class.getDeclaredMethod("discardUncommittedLaunch",
                String.class, LaunchedSandbox.class, SandboxGatewayConfig.class, Throwable.class);
        discard.setAccessible(true);
        @SuppressWarnings("unchecked")
        CompletableFuture<LaunchedSandbox> discarded = (CompletableFuture<LaunchedSandbox>) discard.invoke(
                gateway, key, secondLaunch, config, rejection);
        CompletionException failure = assertThrows(CompletionException.class, discarded::join);

        assertSame(rejection, rootCause(failure));
        assertEquals(List.of("Y"), CohortReleaseLauncher.deleteCalls(),
                "the typed busy rejection must bypass reserveUncommittedLaunchCleanup after the first DELETE");
        assertEquals("PublicationTargetBusyException", rejection.getClass().getSimpleName());
        assertSame(resident, store.get(key).orElseThrow());
    }

    @Test
    void providerPublicationCommitThenThrowRunsActionAndReturnsB() {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "provider-publication-committed";
        store.set(key, providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextSetAfterCommitFor(key);
        GatePublishingProvider.releasePublishAction();

        boolean published = assertDoesNotThrow(() -> GatePublishingProvider.instance().publish("B"),
                "an exact committed readback must finish publication normally");

        assertTrue(published);
        assertEquals(1, GatePublishingProvider.publishActionCount.get());
        assertEquals("B", GatePublishingProvider.instance().getSandboxId());
        assertEquals("B", store.get(key).orElseThrow().getSandboxId());
        assertEquals("B", gateway.getEndpoint(config, key).join().sandboxId());
        assertEquals(0, GatePublishingProvider.deleteCount("B"),
                "a committed authoritative B must never be compensation-deleted");
    }

    @Test
    void providerPublicationDefinitelyUncommittedRethrowsOriginalFailure() {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "provider-publication-definitely-uncommitted";
        SandboxRecord resident = providerRecord("A", "http://sandbox");
        store.set(key, resident);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextSetFor(key);
        GatePublishingProvider.releasePublishAction();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> GatePublishingProvider.instance().publish("B"));

        assertSame(store.lastSetFailure(), failure,
                "a definitely absent/different readback must preserve the original write failure");
        assertSame(resident, store.get(key).orElseThrow());
        assertEquals(0, GatePublishingProvider.publishActionCount.get());
        assertEquals("A", GatePublishingProvider.instance().getSandboxId());
        assertEquals("A", gateway.getEndpoint(config, key).join().sandboxId());
    }

    @Test
    void providerPublicationUnknownReadbackFailsWithoutCompensatingB() {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "provider-publication-readback-unknown";
        store.set(key, providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextSetAfterCommitFor(key);
        store.beforeNextFailedSet(() -> store.failNextGetFor(key));
        GatePublishingProvider.releasePublishAction();

        SandboxLifecycleProvider.PublicationCommitUnknownException failure = assertThrows(
                SandboxLifecycleProvider.PublicationCommitUnknownException.class,
                () -> GatePublishingProvider.instance().publish("B"));

        assertSame(store.lastSetFailure(), failure.getCause(),
                "the typed unknown-commit signal must retain the original publication cause");
        assertEquals(1, failure.getSuppressed().length);
        assertSame(store.lastGetFailure(), failure.getSuppressed()[0]);
        assertEquals(0, GatePublishingProvider.publishActionCount.get(),
                "an unknown commit must not expose B through the deferred publication action");
        assertEquals(0, GatePublishingProvider.deleteCount("B"),
                "an unknown commit must not physically compensate a possibly authoritative B");
        assertEquals("B", store.get(key).orElseThrow().getSandboxId());
        assertEquals("B", gateway.getEndpoint(config, key).join().sandboxId());
    }

    @Test
    void providerActionFailureAndRestoreFailureDoNotAuthorizeCompensatingB() {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "provider-action-restore-unknown";
        store.set(key, providerRecord("A", "http://sandbox"));
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        gateway.getOrCreateProvider(config, key, "shell").join();
        GatePublishingProvider.releasePublishAction();
        IllegalStateException actionFailure = new IllegalStateException("publish action failed");
        GatePublishingProvider.failNextPublishAction(actionFailure,
                () -> store.failNextSetFor(key));

        SandboxLifecycleProvider.PublicationCommitUnknownException failure = assertThrows(
                SandboxLifecycleProvider.PublicationCommitUnknownException.class,
                () -> GatePublishingProvider.instance().publish("B"));

        assertSame(actionFailure, failure.getCause(),
                "the original action failure must remain the primary cause");
        assertEquals(1, failure.getSuppressed().length);
        assertSame(store.lastSetFailure(), failure.getSuppressed()[0],
                "the failed restoration of A must remain observable");
        assertEquals("B", store.get(key).orElseThrow().getSandboxId(),
                "restore-before-commit failure leaves the newly committed B resident");
        assertEquals(1, GatePublishingProvider.publishActionCount.get());
        assertEquals(0, GatePublishingProvider.deleteCount("B"),
                "a may-be-authoritative B must not be compensation-deleted");
    }

    @Test
    void providerPublicationWriteFailureKeepsTheOldPublishedCohort() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig launcherConfig = config(LAUNCHER, SANDBOX_TYPE, 60);
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        String ownerKey = "provider-write-owner";
        String aliasKey = "provider-write-alias";
        gateway.createNewSandbox(ownerKey, now(), launcherConfig).join();
        SandboxRecord published = store.get(ownerKey).orElseThrow();
        Object publishedCohort = published.getMetadata().get(MANAGED_DELETION_COHORT_METADATA);
        assertNotNull(publishedCohort, "a launcher publication must mint a managed cohort marker");
        store.set(aliasKey, published);
        gateway.getOrCreateProvider(providerConfig, ownerKey, "shell").join();

        CompletableFuture<Void> wire = new CompletableFuture<>();
        CohortReleaseLauncher.holdFirstDelete(wire);
        CompletableFuture<GatewayResponse> alias = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitCallCount(CohortReleaseLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the alias release must start the cohort's only physical DELETE");

        store.failNextSetFor(ownerKey);
        GatePublishingProvider.releasePublishAction();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> GatePublishingProvider.instance().publish("X"));
        assertEquals("restore failed", failure.getMessage());
        SandboxRecord resident = store.get(ownerKey).orElseThrow();
        assertSame(published, resident,
                "a failed write must leave the previous record generation resident");
        assertEquals("X", resident.getSandboxId(),
                "a rejected same-ID publication must keep the resident id");
        assertEquals(publishedCohort,
                resident.getMetadata().get(MANAGED_DELETION_COHORT_METADATA),
                "a failed write must not replace the old owner's managed cohort");

        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(awaitPendingKey(gateway, ownerKey, 5, TimeUnit.SECONDS));
        assertFalse(owner.isDone(), "the old owner must join the alias cohort's physical outcome");
        assertEquals(1, CohortReleaseLauncher.deleteCalls().size(),
                "the failed replacement must not install a second cohort for the old record");
        assertEquals(0, GatePublishingProvider.deleteCount("X"),
                "the old owner must not start a second physical DELETE through a detached provider");

        wire.complete(null);

        assertEquals(Boolean.TRUE, alias.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data(),
                "the old owner must consume the alias cohort's success");
        assertEquals(List.of("X"), CohortReleaseLauncher.deleteCalls(),
                "the old owner and the alias must share one physical DELETE");
        assertEquals(0, GatePublishingProvider.deleteCount("X"),
                "the failed provider publication must not add a physical DELETE");
        assertTrue(store.get(ownerKey).isEmpty());
        assertTrue(store.get(aliasKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void rejectedProviderWriteDoesNotExposeBToPublishAction() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortReleaseLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        String key = "provider-write-action-isolation";
        SandboxRecord resident = new SandboxRecord(
                "A", "http://sandbox", SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
        store.set(key, resident);
        SandboxGatewayConfig config = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        Object provider = gateway.getOrCreateProvider(config, key, "shell").join();
        store.failNextSetFor(key);
        GatePublishingProvider.releasePublishAction();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> GatePublishingProvider.instance().publish("B"));

        assertEquals("restore failed", failure.getMessage());
        assertEquals(0, GatePublishingProvider.publishActionCount.get(),
                "a rejected COW write must finish before any local/shared publish callback exposes B");
        assertEquals("A", GatePublishingProvider.instance().getSandboxId(),
                "the provider's local view must not advance to B when the store rejects the write");
        assertSame(resident, store.get(key).orElseThrow());
        assertSame(provider, gateway.getOrCreateProvider(config, key, "shell").join());

        assertTrue(GatePublishingProvider.instance().publish("B"),
                "the next healthy write must still publish normally");

        assertEquals(1, GatePublishingProvider.publishActionCount.get());
        assertEquals("B", GatePublishingProvider.instance().getSandboxId());
        assertEquals("B", store.get(key).orElseThrow().getSandboxId());
    }

    @Test
    void unobservedCopiedAliasRetainsItsFreshCohortAfterOriginalKeep() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortTtlLauncher.class);
        CohortTtlLauncher.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        String ownerKey = "copied-cohort-owner";
        String aliasKey = "copied-cohort-alias";
        String legacyKey = "copied-cohort-legacy";
        gateway.createNewSandbox(ownerKey, now(), config).join();
        SandboxRecord published = store.get(ownerKey).orElseThrow();
        store.set(aliasKey, published);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ownerKey, "keep").join().data(),
                "the original publication must be detached by its keep release");
        assertTrue(store.get(ownerKey).isEmpty());

        CompletableFuture<Void> legacyWire = new CompletableFuture<>();
        CohortTtlLauncher.holdFirstDelete(legacyWire);
        store.set(legacyKey, aliasRecord("X", LAUNCHER));
        CompletableFuture<GatewayResponse> legacy =
                gateway.releaseSandbox(legacyKey, "delete");
        assertTrue(awaitCallCount(CohortTtlLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the raw legacy attempt must own the held physical DELETE");
        CompletableFuture<GatewayResponse> alias = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitPendingKey(gateway, aliasKey, 5, TimeUnit.SECONDS),
                "the copied alias must register its own managed deletion");
        assertFalse(alias.isDone(),
                "the copied alias must wait for the raw legacy invocation on the same target");
        assertEquals(1, CohortTtlLauncher.deleteCalls().size(),
                "the copied alias must not add a DELETE before the legacy invocation settles");
        legacyWire.complete(null);

        assertEquals(Boolean.TRUE, legacy.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, alias.get(5, TimeUnit.SECONDS).data(),
                "the copied alias must settle its own fresh cohort");
        assertEquals(List.of("X", "X"), CohortTtlLauncher.deleteCalls(),
                "the kept publication's copied alias must run its own physical DELETE");
        assertEquals(List.of("start:X", "settled:X", "start:X", "settled:X"),
                CohortTtlLauncher.deleteEvents(),
                "the legacy and fresh cohorts must not overlap on the target");
        assertTrue(store.get(aliasKey).isEmpty());
        assertTrue(store.get(legacyKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void unobservedSameRecordAliasRetainsItsFreshCohortAfterOriginalKeep() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortTtlLauncher.class);
        CohortTtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);
        String ownerKey = "same-record-cohort-owner";
        String aliasKey = "same-record-cohort-alias";
        String legacyKey = "same-record-cohort-legacy";
        gateway.createNewSandbox(ownerKey, now(), config).join();
        SandboxRecord published = store.get(ownerKey).orElseThrow();
        store.set(aliasKey, published);

        assertEquals(Boolean.TRUE, gateway.releaseSandbox(ownerKey, "keep").join().data(),
                "the original publication must be detached by its keep release");
        assertTrue(store.get(ownerKey).isEmpty());

        CompletableFuture<Void> legacyWire = new CompletableFuture<>();
        CohortTtlLauncher.holdFirstDelete(legacyWire);
        store.set(legacyKey, aliasRecord("X", LAUNCHER));
        CompletableFuture<GatewayResponse> legacy =
                gateway.releaseSandbox(legacyKey, "delete");
        assertTrue(awaitCallCount(CohortTtlLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the raw legacy attempt must own the held physical DELETE");
        CompletableFuture<GatewayResponse> alias = gateway.releaseSandbox(aliasKey, "delete");
        assertTrue(awaitPendingKey(gateway, aliasKey, 5, TimeUnit.SECONDS),
                "the same-object alias must register its own managed deletion");
        assertFalse(alias.isDone(),
                "the same-object alias must wait for the raw legacy invocation on the same target");
        assertEquals(1, CohortTtlLauncher.deleteCalls().size(),
                "the same-object alias must not add a DELETE before the legacy invocation settles");
        legacyWire.complete(null);

        assertEquals(Boolean.TRUE, legacy.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, alias.get(5, TimeUnit.SECONDS).data(),
                "the same-object alias must settle its own fresh cohort");
        assertEquals(List.of("X", "X"), CohortTtlLauncher.deleteCalls(),
                "the kept publication's same-object alias must run its own physical DELETE");
        assertEquals(List.of("start:X", "settled:X", "start:X", "settled:X"),
                CohortTtlLauncher.deleteEvents(),
                "the legacy and fresh cohorts must not overlap on the target");
        assertTrue(store.get(aliasKey).isEmpty());
        assertTrue(store.get(legacyKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void rejectedProviderRepublicationKeepsResidentRecordAndCohort() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortTtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortTtlLauncher.reset();
        GatePublishingProvider.reset();
        RestoreFailingStore store = new RestoreFailingStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig launcherConfig = config(LAUNCHER, SANDBOX_TYPE, 60);
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        String ownerKey = "rejected-republication-owner";
        String legacyKey = "rejected-republication-legacy";
        gateway.createNewSandbox(ownerKey, now(), launcherConfig).join();
        SandboxRecord published = store.get(ownerKey).orElseThrow();
        Object publishedCohort = published.getMetadata().get(MANAGED_DELETION_COHORT_METADATA);
        gateway.getOrCreateProvider(providerConfig, ownerKey, "shell").join();

        CompletableFuture<Void> legacyWire = new CompletableFuture<>();
        CohortTtlLauncher.holdFirstDelete(legacyWire);
        store.set(legacyKey, aliasRecord("X", LAUNCHER));
        CompletableFuture<GatewayResponse> legacy =
                gateway.releaseSandbox(legacyKey, "delete");
        assertTrue(awaitCallCount(CohortTtlLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS),
                "the raw legacy attempt must own the held physical DELETE");

        store.failNextSetFor(ownerKey);
        GatePublishingProvider.releasePublishAction();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> GatePublishingProvider.instance().publish("Y"));
        assertEquals("restore failed", failure.getMessage());

        assertSame(published, store.get(ownerKey).orElseThrow(),
                "a pre-commit write failure must leave the resident object untouched");
        assertEquals("X", published.getSandboxId(),
                "a rejected Y publication must not leak into the resident record");
        assertNotEquals("Y", published.getMetadata().get(PROVIDER_PUBLISHED_ID_METADATA),
                "a rejected Y publication must not publish authoritative metadata");
        assertNotNull(publishedCohort,
                "an ordinary launcher publication must mint a managed cohort marker");
        assertEquals(publishedCohort, published.getMetadata().get(MANAGED_DELETION_COHORT_METADATA),
                "the failed publication must preserve the prior managed cohort");

        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(awaitPendingKey(gateway, ownerKey, 5, TimeUnit.SECONDS),
                "the resident generation must register its own managed deletion");
        assertFalse(owner.isDone(),
                "the resident generation must wait for the raw legacy invocation on the same target");
        assertEquals(0, GatePublishingProvider.deleteCount("X"));
        assertEquals(0, GatePublishingProvider.deleteCount("Y"));

        legacyWire.complete(null);

        assertEquals(Boolean.TRUE, legacy.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data(),
                "the resident generation must settle its own cohort after the legacy invocation");
        assertEquals(List.of("X"), CohortTtlLauncher.deleteCalls(),
                "the legacy cohort must perform exactly one launcher DELETE");
        assertEquals(1, GatePublishingProvider.deleteCount("X"),
                "the resident generation must physically delete its own X through the provider");
        assertEquals(0, GatePublishingProvider.deleteCount("Y"),
                "the rejected Y publication must never be deleted as if it were resident");
        assertTrue(store.get(ownerKey).isEmpty());
        assertTrue(store.get(legacyKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void authoritativeRepublicationLeavesCopiedProviderAliasInItsOwnCohort() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortTtlLauncher.class);
        SandboxRegistry.registerProvider(PROVIDER_SANDBOX_TYPE, "shell", GatePublishingProvider.class);
        CohortTtlLauncher.reset();
        GatePublishingProvider.reset();
        CopyingRaceStore store = new CopyingRaceStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig launcherConfig = config(LAUNCHER, SANDBOX_TYPE, 60);
        SandboxGatewayConfig providerConfig = config(LAUNCHER, PROVIDER_SANDBOX_TYPE, 60);
        String ownerKey = "republication-provider-owner";
        String publishedKey = "republication-provider-published";
        gateway.createNewSandbox(ownerKey, now(), launcherConfig).join();
        store.set(publishedKey, store.get(ownerKey).orElseThrow());
        gateway.getOrCreateProvider(providerConfig, ownerKey, "shell").join();
        gateway.getOrCreateProvider(providerConfig, publishedKey, "shell").join();

        GatePublishingProvider.releasePublishAction();
        assertTrue(GatePublishingProvider.instance().publish("X"),
                "the authoritative same-ID publication must be accepted");

        CompletableFuture<Void> ownerWire = GatePublishingProvider.holdNextDelete();
        CompletableFuture<GatewayResponse> owner = gateway.releaseSandbox(ownerKey, "delete");
        assertTrue(GatePublishingProvider.awaitProviderDelete(5, TimeUnit.SECONDS),
                "the old provider alias must own the held physical DELETE");
        CompletableFuture<GatewayResponse> republished =
                gateway.releaseSandbox(publishedKey, "delete");
        assertTrue(awaitPendingKey(gateway, publishedKey, 5, TimeUnit.SECONDS),
                "the republished key must register its fresh managed deletion");
        assertFalse(republished.isDone(),
                "the fresh incarnation must wait for the old alias invocation");
        assertEquals(1, GatePublishingProvider.deleteCount("X"),
                "the fresh publication must not join the old alias outcome");
        ownerWire.complete(null);

        assertEquals(Boolean.TRUE, owner.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, republished.get(5, TimeUnit.SECONDS).data(),
                "the republished key must settle its own cohort");
        assertEquals(2, GatePublishingProvider.deleteCount("X"),
                "the fresh published key must run its own provider DELETE");
        assertTrue(store.get(ownerKey).isEmpty());
        assertTrue(store.get(publishedKey).isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void nullIsolationKeyPublicationAndAbsentReleaseAreNullSafe() throws Exception {
        SandboxRegistry.registerLauncher(LAUNCHER, CohortReleaseLauncher.class);
        CohortReleaseLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(LAUNCHER, SANDBOX_TYPE, 60);

        LaunchedSandbox first = gateway.createNewSandbox(null, now(), config).join();
        assertEquals("X", first.sandboxId());
        LaunchedSandbox second = gateway.createNewSandbox(null, now(), config).join();
        assertEquals("X", second.sandboxId(),
                "a repeated publication under a null isolation key must replace its record");
        assertEquals("X", store.get(null).orElseThrow().getSandboxId());

        // Simulate a store cleared independently of the gateway: a release for the missing null
        // key must still be idempotent and must not leak its pending barrier.
        assertTrue(store.hdel(null).isPresent());
        GatewayResponse release = gateway.releaseSandbox(null, "delete").join();
        assertEquals(StatusCode.SUCCESS.getCode(), release.code(),
                "an absent release must stay idempotent for a null isolation key");
        assertEquals(Boolean.TRUE, release.data());
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
    }

    @Test
    void queuedExplicitReleaseDeletesItsDetachedTargetAfterASharedRecordAliasMoves() throws Exception {
        SandboxRegistry.registerLauncher(TTL_LAUNCHER, TtlLauncher.class);
        TtlLauncher.reset();
        InMemorySandboxStore store = new InMemorySandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxRecord shared = aliasRecord("X", TTL_LAUNCHER);
        store.set("frozen-legacy", shared);
        store.set("frozen-fresh", shared);
        assertSame(shared, store.get("frozen-legacy").orElseThrow(),
                "both keys must expose the same mutable InMemory record object");
        assertSame(shared, store.get("frozen-fresh").orElseThrow());
        // Capture the reference the other key would hand out. Mutating it later bypasses every
        // copy-on-write publication path, so only a detach-time frozen deletion plan protects the
        // queued physical invocation from deleting the new target.
        SandboxRecord peerAlias = store.get("frozen-legacy").orElseThrow();

        CompletableFuture<Void> legacyWire = new CompletableFuture<>();
        TtlLauncher.deleteFuture("X", legacyWire);

        CompletableFuture<GatewayResponse> legacy = gateway.releaseSandbox("frozen-legacy", "delete");
        assertTrue(awaitCallCount(TtlLauncher.deleteCalls, 1, 5, TimeUnit.SECONDS),
                "the raw legacy release must own the held physical DELETE");
        assertEquals(List.of("X"), TtlLauncher.deleteCalls);

        // A fresh cohort of the same target queues behind the legacy attempt. Its marker keeps it
        // a separate incarnation while the detached record object stays shared with the peer key
        // that produced this mutation reference.
        shared.getMetadata().put(MANAGED_DELETION_COHORT_METADATA, "frozen-fresh-cohort");
        CompletableFuture<GatewayResponse> fresh = gateway.releaseSandbox("frozen-fresh", "delete");
        assertTrue(awaitPendingKey(gateway, "frozen-fresh", 5, TimeUnit.SECONDS),
                "the fresh cohort must register while the legacy wire is still held");
        assertEquals(2, gatewayMap(gateway, "managedDeletions").size(),
                "the fresh cohort must own an attempt queued behind the held legacy attempt");
        assertFalse(fresh.isDone(), "the fresh release must wait for the held predecessor");

        // Direct store-reference mutation of the still-shared original record. The queued attempt
        // must delete the target it detached, exactly like X's predecessor, never the mutated Y.
        peerAlias.setSandboxId("Y");
        assertEquals("Y", shared.getSandboxId(), "the shared record object must carry the moved target");

        legacyWire.complete(null);

        assertEquals(Boolean.TRUE, legacy.get(5, TimeUnit.SECONDS).data());
        assertEquals(Boolean.TRUE, fresh.get(5, TimeUnit.SECONDS).data(),
                "the queued release must settle with its frozen physical target");
        assertEquals(List.of("X", "X"), TtlLauncher.deleteCalls,
                "a queued X attempt must never DELETE the alias-mutated Y target");
        assertTrue(store.get("frozen-legacy").isEmpty());
        assertTrue(store.get("frozen-fresh").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "managedDeletionTargets", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
    }

    @Test
    void queuedTtlClaimDeletesItsDetachedTargetAfterASharedRecordAliasMoves() throws Exception {
        SandboxRegistry.registerLauncher(COHORT_TTL_LAUNCHER, CohortTtlLauncher.class);
        CohortTtlLauncher.reset();
        HookedSandboxStore store = new HookedSandboxStore();
        SandboxGateway gateway = new SandboxGateway(null, store);
        SandboxGatewayConfig config = config(COHORT_TTL_LAUNCHER, SANDBOX_TYPE, 60);
        gateway.createNewSandbox("frozen-ttl-published", now(), config).join();
        SandboxRecord published = store.get("frozen-ttl-published").orElseThrow();
        published.setLastUsedTs(0);
        SandboxRecord legacy = expiredAliasRecord("X", COHORT_TTL_LAUNCHER);
        store.set("frozen-ttl-legacy", legacy);
        assertEquals("X", published.getSandboxId());
        assertNotNull(published.getMetadata().get(MANAGED_DELETION_COHORT_METADATA),
                "the published record must carry its own cohort, distinct from the raw legacy target");

        List<Thread> preexistingWorkers = gatewayEvictionThreads();
        CompletableFuture<Void> firstWire = new CompletableFuture<>();
        CohortTtlLauncher.holdFirstDelete(firstWire);
        CompletableFuture<Void> eviction =
                gateway.evictIdle(now(), config(COHORT_TTL_LAUNCHER, SANDBOX_TYPE, 1));
        boolean bothWorkersBlocked = awaitBothSettlementBlockedWorkers(
                preexistingWorkers, CohortTtlLauncher.deleteCalls(), 1, 5, TimeUnit.SECONDS);
        assertTrue(bothWorkersBlocked,
                "both accepted TTL workers must reach their settlement barrier before the mutation");
        assertEquals(1, CohortTtlLauncher.deleteCalls().size(),
                "the queued cohort must not start a DELETE before the held invocation settles");
        assertEquals(2, gatewayMap(gateway, "managedDeletions").size(),
                "each detached cohort must own its attempt while the second waits on the first");
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey("frozen-ttl-published"));
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey("frozen-ttl-legacy"));

        // Mutate both original detached records through the references the store handed out. The
        // first invocation already captured X; the queued invocation must still use frozen X.
        published.setSandboxId("Y");
        legacy.setSandboxId("Y");

        firstWire.complete(null);

        assertTrue(awaitCallCount(CohortTtlLauncher.deleteCalls(), 2, 5, TimeUnit.SECONDS),
                "the queued TTL cohort must run its own physical DELETE");
        eviction.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("X", "X"), CohortTtlLauncher.deleteCalls(),
                "a queued TTL claim must delete its detached X target, never the alias-mutated Y");
        assertEquals(List.of("start:X", "settled:X", "start:X", "settled:X"),
                CohortTtlLauncher.deleteEvents(),
                "the frozen second DELETE must still be ordered after the first settlement");
        assertTrue(store.get("frozen-ttl-published").isEmpty());
        assertTrue(store.get("frozen-ttl-legacy").isEmpty());
        assertTrue(awaitMapEmpty(gateway, "managedDeletions", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "pendingReleases", 5, TimeUnit.SECONDS));
        assertTrue(awaitMapEmpty(gateway, "targetInvocationTails", 5, TimeUnit.SECONDS));
        assertEvictionWorkerDeleteThreads(CohortTtlLauncher.deleteThreads(), 2);
    }

    private static SandboxRecord aliasRecord(String sandboxId, String launcherType) {
        return new SandboxRecord(
                sandboxId, "http://sandbox", SandboxStatus.RUNNING, launcherType, SANDBOX_TYPE, "hash");
    }

    private static SandboxRecord providerRecord(String sandboxId, String baseUrl) {
        return new SandboxRecord(
                sandboxId, baseUrl, SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
    }

    private static SandboxRecord expiredAliasRecord(String sandboxId, String launcherType) {
        SandboxRecord record = new SandboxRecord(
                sandboxId, "http://sandbox", SandboxStatus.RUNNING, launcherType, SANDBOX_TYPE, "hash");
        record.setLastUsedTs(0);
        return record;
    }

    private static boolean awaitCallCount(List<String> calls, int expected, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (calls.size() >= expected) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return calls.size() >= expected;
            }
        }
        return calls.size() >= expected;
    }

    private static Throwable rootCause(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> gatewayRawMap(SandboxGateway gateway, String fieldName) throws Exception {
        Field field = SandboxGateway.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Object store = gatewayField(gateway, "store");
        synchronized (store) {
            return (Map<Object, Object>) field.get(gateway);
        }
    }

    private CompletableFuture<SandboxEndpoint> startEndpoint(
            SandboxGateway gateway, String key, SandboxGatewayConfig config) {
        return CompletableFuture.supplyAsync(
                        () -> gateway.getEndpoint(config, key), callerExecutor)
                .thenCompose(future -> future);
    }

    private CompletableFuture<LaunchedSandbox> startCreate(SandboxGateway gateway, String key) {
        return startCreate(gateway, key, gatewayConfig());
    }

    private CompletableFuture<LaunchedSandbox> startCreate(
            SandboxGateway gateway, String key, SandboxGatewayConfig config) {
        return CompletableFuture.supplyAsync(
                        () -> gateway.createNewSandbox(key, now(), config), callerExecutor)
                .thenCompose(future -> future);
    }

    private static ThreadPoolExecutor newCallerExecutor() {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "gateway-race-caller-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), threadFactory);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static Map<?, ?> gatewayMap(SandboxGateway gateway, String fieldName) throws Exception {
        Field field = SandboxGateway.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Object store = gatewayField(gateway, "store");
        // The gateway's bookkeeping maps are guarded by the store monitor. Every test read must
        // take the same lock; a plain iteration over a LinkedHashMap racing with the gateway can
        // throw or observe a torn state even when the test only wants a point-in-time snapshot.
        synchronized (store) {
            return new LinkedHashMap<>((Map<?, ?>) field.get(gateway));
        }
    }

    /**
     * Runs an action after the single registered managed attempt publishes its physical outcome
     * but before the owning settlement retires the attempt. This is the exact window in which a
     * new target incarnation must not reuse the old attempt's completed result.
     *
     * @param gateway gateway whose attempt outcome is observed
     * @param action action to run inside the outcome completion
     * @throws Exception when the attempt outcome cannot be reflected
     */
    @SuppressWarnings("unchecked")
    private static void whenManagedDeletionOutcomeCompletes(SandboxGateway gateway, Runnable action)
            throws Exception {
        Map<?, ?> deletions = gatewayMap(gateway, "managedDeletions");
        assertEquals(1, deletions.size());
        Object deletion = deletions.values().iterator().next();
        Method outcome = deletion.getClass().getDeclaredMethod("outcome");
        outcome.setAccessible(true);
        ((CompletableFuture<Void>) outcome.invoke(deletion))
                .whenComplete((unused, error) -> action.run());
    }

    /**
     * Reads the single visible target-lane future. While one claim owns a target this is that
     * attempt's invocationSettled future, which becomes the next attempt's predecessor.
     *
     * @param gateway gateway whose target lane is inspected
     * @return the currently installed target invocation tail
     * @throws Exception when the lane cannot be reflected
     */
    @SuppressWarnings("unchecked")
    private static CompletableFuture<Void> currentTargetInvocationTail(SandboxGateway gateway)
            throws Exception {
        Map<?, ?> tails = gatewayMap(gateway, "targetInvocationTails");
        assertEquals(1, tails.size(), "exactly one target invocation lane must be visible");
        return (CompletableFuture<Void>) tails.values().iterator().next();
    }

    private static CompletableFuture<Void> currentTargetInvocationTailUnchecked(SandboxGateway gateway) {
        try {
            return currentTargetInvocationTail(gateway);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static List<Object> managedDeletionValues(SandboxGateway gateway) throws Exception {
        return new ArrayList<>(gatewayMap(gateway, "managedDeletions").values());
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Void> managedDeletionInvocationSettled(Object deletion)
            throws Exception {
        return (CompletableFuture<Void>) invokeNoArg(deletion, "invocationSettled");
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Void> managedDeletionPredecessor(Object deletion)
            throws Exception {
        return (CompletableFuture<Void>) invokeNoArg(deletion, "predecessor");
    }

    @SuppressWarnings("unchecked")
    private static Object invokeNoArg(Object target, String methodName) throws Exception {
        Method method = target.getClass().getDeclaredMethod(methodName);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static Object takeReleaseRetryPlan(SandboxGateway gateway, String key) throws Exception {
        Map<?, ?> plans = (Map<?, ?>) gatewayField(gateway, "releaseRetryPlans");
        Object store = gatewayField(gateway, "store");
        synchronized (store) {
            return plans.remove(key);
        }
    }

    @SuppressWarnings("unchecked")
    private static void putReleaseRetryPlan(SandboxGateway gateway, String key, Object plan) throws Exception {
        Map<Object, Object> plans = (Map<Object, Object>) gatewayField(gateway, "releaseRetryPlans");
        Object store = gatewayField(gateway, "store");
        synchronized (store) {
            plans.put(key, plan);
        }
    }

    private static Object withPhysicalOutcome(Object plan, CompletableFuture<Void> outcome) throws Exception {
        Method withOutcome = plan.getClass().getDeclaredMethod("withPhysicalOutcome", CompletableFuture.class);
        withOutcome.setAccessible(true);
        return withOutcome.invoke(plan, outcome);
    }

    /**
     * Re-exposes a completed saved outcome while its old observer is deliberately stalled. A claim
     * can then enter only through the state published under the store lock, not through a later
     * callback that runs after the claim has removed the plan.
     */
    private GatewayResponse releaseAfterSavedSuccessExposeWindow(
            SandboxGateway gateway, String key, Object plan) throws Exception {
        ObserverBlockingCompletedFuture outcome = new ObserverBlockingCompletedFuture();
        Object savedPlan = withPhysicalOutcome(plan, outcome);
        CompletableFuture<Void> exposure = CompletableFuture.runAsync(
                () -> exposeReleaseRetryPlanUnchecked(gateway, savedPlan), callerExecutor);
        try {
            assertTrue(awaitObserverOrCompletion(outcome, exposure, 5, TimeUnit.SECONDS),
                    "expose must either reach its observer or finish through synchronous reconciliation");
            Object exposedPlan = gatewayMap(gateway, "releaseRetryPlans").get(key);
            assertNotNull(exposedPlan);
            assertTrue((boolean) invokeNoArg(exposedPlan, "hasPhysicalDeletionSucceeded"),
                    "expose must reconcile a completed saved success before releasing the store lock");
            return gateway.releaseSandbox(key, "delete").join();
        } finally {
            outcome.releaseObserver();
            exposure.get(10, TimeUnit.SECONDS);
        }
    }

    private GatewayResponse releaseAfterSavedSuccessClaimWindow(
            SandboxGateway gateway, String key, Object plan) throws Exception {
        ObserverBlockingCompletedFuture outcome = new ObserverBlockingCompletedFuture();
        Object savedPlan = withPhysicalOutcome(plan, outcome);
        putReleaseRetryPlan(gateway, key, savedPlan);
        CompletableFuture<Void> observer = CompletableFuture.runAsync(
                () -> observePhysicalOutcomeUnchecked(gateway, savedPlan), callerExecutor);
        try {
            assertTrue(outcome.awaitObserver(5, TimeUnit.SECONDS),
                    "the live-outcome observer must be held while the completed plan is claimed");
            return gateway.releaseSandbox(key, "delete").join();
        } finally {
            outcome.releaseObserver();
            observer.get(10, TimeUnit.SECONDS);
        }
    }

    private static void exposeReleaseRetryPlanUnchecked(SandboxGateway gateway, Object plan) {
        try {
            Method expose = SandboxGateway.class.getDeclaredMethod("exposeReleaseRetryPlan", plan.getClass());
            expose.setAccessible(true);
            expose.invoke(gateway, plan);
        } catch (InvocationTargetException exception) {
            throw new CompletionException(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot expose saved release outcome", exception);
        }
    }

    private static void observePhysicalOutcomeUnchecked(SandboxGateway gateway, Object plan) {
        try {
            Method observe = SandboxGateway.class.getDeclaredMethod("observePhysicalOutcome", plan.getClass());
            observe.setAccessible(true);
            observe.invoke(gateway, plan);
        } catch (InvocationTargetException exception) {
            throw new CompletionException(exception.getCause());
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot observe saved release outcome", exception);
        }
    }

    private static boolean awaitObserverOrCompletion(ObserverBlockingCompletedFuture outcome,
            CompletableFuture<?> exposure, long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (exposure.isDone() || outcome.awaitObserver(10, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return exposure.isDone() || outcome.hasEnteredObserver();
    }

    /**
     * Finds the only managed attempt whose own invocation tail is not the given already-registered
     * attempt. In the abandoned-prepare regressions this identifies the retried attempt and exposes
     * the real predecessor its physical invocation is chained after.
     *
     * @param gateway gateway whose shared attempts are inspected
     * @param invocationSettled tail of the earlier attempt that must be excluded
     * @return the other registered attempt
     * @throws Exception when the attempts cannot be reflected
     */
    private static Object managedDeletionNotSettledWith(SandboxGateway gateway,
            CompletableFuture<Void> invocationSettled) throws Exception {
        Object found = null;
        for (Object deletion : managedDeletionValues(gateway)) {
            if (managedDeletionInvocationSettled(deletion) != invocationSettled) {
                assertNull(found, "exactly one retried attempt must be visible");
                found = deletion;
            }
        }
        assertNotNull(found, "the retried attempt must be registered");
        return found;
    }

    private static void assertEvictionWorkerDeleteThreads(List<String> threads, int expected) {
        assertEquals(expected, threads.size(), "each physical TTL DELETE must be observed");
        for (String threadName : threads) {
            assertTrue(threadName.startsWith("sandbox-gateway-evict-"),
                    "a TTL DELETE must run on its admitted eviction worker, not the common pool: "
                            + threads);
        }
    }

    private static void assertPhysicalRetryParked(SandboxGateway gateway, String key) throws Exception {
        assertTrue(gatewayMap(gateway, "pendingReleases").containsKey(key),
                "the unresolved physical release must retain its pending barrier");
        assertTrue(gatewayMap(gateway, "managedDeletionTargets").containsKey(key),
                "the unresolved physical target must remain owned by the managed release");
        assertEquals(1, gatewayMap(gateway, "releaseRetryPlans").size(),
                "exactly one dormant retry plan must be available");
        assertTrue(gatewayMap(gateway, "managedDeletions").isEmpty(),
                "a dormant plan must not retain a live managed ticket");
    }

    private static void assertRecoveryBookkeepingDrained(SandboxGateway gateway) throws Exception {
        for (String fieldName : List.of(
                "releaseRetryPlans",
                "pendingReleases",
                "managedDeletionTargets",
                "managedDeletions",
                "targetInvocationTails",
                "activeOperations",
                "releaseEpochs",
                "retainedDeleters",
                "confirmedDeletions",
                "publicDeleteClaims")) {
            assertTrue(awaitMapEmpty(gateway, fieldName, 5, TimeUnit.SECONDS),
                    "release bookkeeping must drain: " + fieldName);
        }
    }

    private static boolean awaitEvictionWorkersIdle(
            SandboxGateway gateway, long timeout, TimeUnit unit) throws Exception {
        ThreadPoolExecutor workers = (ThreadPoolExecutor) gatewayField(gateway, "evictionWorkers");
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (workers.getActiveCount() == 0) {
                return true;
            }
            Thread.sleep(10);
        }
        return workers.getActiveCount() == 0;
    }

    private static boolean awaitMapEmpty(SandboxGateway gateway, String fieldName,
            long timeout, TimeUnit unit) throws Exception {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (gatewayMap(gateway, fieldName).isEmpty()) {
                return true;
            }
            Thread.sleep(10);
        }
        return gatewayMap(gateway, fieldName).isEmpty();
    }

    private static double now() {
        return System.currentTimeMillis() / 1000.0d;
    }

    private static SandboxGatewayConfig config(String launcherType, String sandboxType, Integer idleTtlSeconds) {
        SandboxLauncherConfig launcherConfig = new SandboxLauncherConfig();
        launcherConfig.setLauncherType(launcherType);
        launcherConfig.setSandboxType(sandboxType);
        launcherConfig.setIdleTtlSeconds(idleTtlSeconds);
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(30)
                .build();
    }

    private static SandboxGatewayConfig ttlConfig() {
        return config(TTL_LAUNCHER, SANDBOX_TYPE, 1);
    }

    private static SandboxRecord expiredRecord(String sandboxId) {
        SandboxRecord record = new SandboxRecord(
                sandboxId, "http://sandbox", SandboxStatus.RUNNING, TTL_LAUNCHER, SANDBOX_TYPE, "hash");
        record.setLastUsedTs(0);
        return record;
    }

    private static Object gatewayField(SandboxGateway gateway, String fieldName) throws Exception {
        Field field = SandboxGateway.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(gateway);
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> gatewayMapUnchecked(SandboxGateway gateway, String fieldName) {
        try {
            return gatewayMap(gateway, fieldName);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static boolean awaitThreadBlocked(
            AtomicReference<Thread> threadReference, long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            Thread thread = threadReference.get();
            if (thread != null && thread.getState() == Thread.State.BLOCKED) {
                return true;
            }
            if (thread != null && !thread.isAlive()) {
                return false;
            }
            Thread.sleep(5);
        }
        Thread thread = threadReference.get();
        return thread != null && thread.getState() == Thread.State.BLOCKED;
    }

    /**
     * Snapshots every live gateway eviction worker so a test can distinguish the workers created
     * for its own sweep from keep-alive workers left behind by earlier gateways.
     *
     * @return live eviction worker threads at call time
     */
    private static List<Thread> gatewayEvictionThreads() {
        List<Thread> workers = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("sandbox-gateway-evict-")) {
                workers.add(thread);
            }
        }
        return workers;
    }

    /**
     * Returns whether one eviction worker is parked inside a managed claim's settlement while
     * waiting for its own physical DELETE result. The predecessor wait runs inside
     * {@code runManagedDeletion} and must not satisfy this check, so an unqueued first claim is
     * distinguishable from a claim that is still behind a live target invocation.
     *
     * @param worker eviction worker to inspect
     * @return {@code true} when the worker is waiting in {@code settleEvictionClaim} on the wire
     */
    private static boolean isBlockedOnSettlementPhysicalFuture(Thread worker) {
        return isWaitingIn(worker, "settleEvictionClaim")
                && !isWaitingIn(worker, "runManagedDeletion")
                && isWaitingInCompletableFutureJoin(worker);
    }

    /**
     * Returns whether one eviction worker is parked in {@code runManagedDeletion} waiting for the
     * previous invocation of its target. This is the actual admission gate for a queued TTL claim;
     * a generic worker join or the handoff wait cannot satisfy it.
     *
     * @param worker eviction worker to inspect
     * @return {@code true} when the worker is waiting for its predecessor invocation
     */
    private static boolean isBlockedWaitingForPredecessor(Thread worker) {
        return isWaitingIn(worker, "runManagedDeletion")
                && isWaitingInCompletableFutureJoin(worker);
    }

    private static boolean isWaitingIn(Thread worker, String gatewayMethod) {
        if (!worker.isAlive() || worker.getState() != Thread.State.WAITING) {
            return false;
        }
        for (StackTraceElement frame : worker.getStackTrace()) {
            if (frame.getClassName().equals(SandboxGateway.class.getName())
                    && frame.getMethodName().equals(gatewayMethod)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWaitingInCompletableFutureJoin(Thread worker) {
        for (StackTraceElement frame : worker.getStackTrace()) {
            if (frame.getClassName().equals(CompletableFuture.class.getName())
                    && frame.getMethodName().equals("join")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Waits until both workers created for the current sweep reached their real gates: the owning
     * worker is parked on its physical invocation result, while the queued worker is parked on the
     * predecessor invocation inside {@code runManagedDeletion}. Exactly the expected number of
     * physical DELETE calls must be visible. A further DELETE proves the cohorts overlapped; it
     * fails the wait immediately so the test never relies on a scheduler delay to observe it.
     *
     * @param preexistingWorkers eviction workers that existed before the sweep
     * @param deleteCalls physical DELETE calls observed by the launcher
     * @param expectedDeleteCalls number of calls allowed while both workers are blocked
     * @param timeout maximum time to wait for the barrier
     * @param unit timeout unit
     * @return {@code true} when one current worker waits on the wire and the other on its
     *         predecessor, with exactly the expected number of physical DELETE calls visible
     */
    private static boolean awaitBothSettlementBlockedWorkers(List<Thread> preexistingWorkers,
            List<String> deleteCalls, int expectedDeleteCalls, long timeout, TimeUnit unit) {
        List<Thread> observedWorkers = new ArrayList<>();
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (deleteCalls.size() > expectedDeleteCalls) {
                return false;
            }
            for (Thread thread : gatewayEvictionThreads()) {
                if (!preexistingWorkers.contains(thread) && !observedWorkers.contains(thread)) {
                    observedWorkers.add(thread);
                }
            }
            Thread physicalWaiter = null;
            Thread predecessorWaiter = null;
            for (Thread worker : observedWorkers) {
                if (isBlockedOnSettlementPhysicalFuture(worker)) {
                    physicalWaiter = worker;
                } else if (isBlockedWaitingForPredecessor(worker)) {
                    predecessorWaiter = worker;
                }
            }
            if (physicalWaiter != null && predecessorWaiter != null
                    && physicalWaiter != predecessorWaiter
                    && deleteCalls.size() == expectedDeleteCalls) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    private static boolean awaitDeleteCalls(int expectedSize, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (TtlLauncher.deleteCalls.size() >= expectedSize) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return TtlLauncher.deleteCalls.size() >= expectedSize;
            }
        }
        return TtlLauncher.deleteCalls.size() >= expectedSize;
    }

    private static boolean awaitPendingKey(SandboxGateway gateway, String key, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (gatewayMapUnchecked(gateway, "pendingReleases").containsKey(key)) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return gatewayMapUnchecked(gateway, "pendingReleases").containsKey(key);
            }
        }
        return gatewayMapUnchecked(gateway, "pendingReleases").containsKey(key);
    }

    private static boolean awaitActiveWorkers(
            SandboxGateway gateway, int expected, long timeout, TimeUnit unit) {
        ThreadPoolExecutor workers;
        try {
            workers = (ThreadPoolExecutor) gatewayField(gateway, "evictionWorkers");
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            if (workers.getActiveCount() >= expected) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return workers.getActiveCount() >= expected;
            }
        }
        return workers.getActiveCount() >= expected;
    }

    private static SandboxGatewayConfig pinnedPreDeployConfig() {
        SandboxLauncherConfig launcherConfig = new SandboxLauncherConfig();
        launcherConfig.setLauncherType("pre_deploy");
        launcherConfig.setSandboxType("pin-test-sandbox");
        launcherConfig.setBaseUrl("http://sandbox");
        launcherConfig.setExtraParams(new LinkedHashMap<>(Map.of("sandbox_id", "pinned-X")));
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(30)
                .build();
    }

    private static SandboxGatewayConfig gatewayConfig() {
        return gatewayConfig(LAUNCHER);
    }

    private static SandboxGatewayConfig gatewayConfig(String launcherType) {
        SandboxLauncherConfig launcherConfig = new SandboxLauncherConfig();
        launcherConfig.setLauncherType(launcherType);
        launcherConfig.setSandboxType(SANDBOX_TYPE);
        launcherConfig.setIdleTtlSeconds(60);
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcherConfig)
                .timeoutSeconds(30)
                .build();
    }

    /**
     * Launcher whose first launch can be held to simulate a create that is on the wire while a
     * release detaches and deletes the known generation.
     */
    public static final class RaceLauncher extends SandboxLauncher {

        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static volatile CountDownLatch launchEntered;
        private static volatile CountDownLatch launchRelease;
        private static volatile CountDownLatch lateCreateDeleted;
        private static volatile boolean holdNextLaunch;
        private static volatile String heldDeleteSandboxId;
        private static volatile CompletableFuture<Void> heldDelete;
        private static volatile CountDownLatch statusEntered;
        private static volatile CompletableFuture<SandboxStatus> heldStatus;
        private static volatile CountDownLatch resumeEntered;
        private static volatile CountDownLatch resumeRelease;
        private static volatile CountDownLatch pauseEntered;
        private static volatile CountDownLatch pauseRelease;
        private static volatile SandboxStatus statusResult = SandboxStatus.RUNNING;

        static void reset() {
            launchCount.set(0);
            deletedSandboxIds.clear();
            launchEntered = null;
            launchRelease = null;
            lateCreateDeleted = null;
            holdNextLaunch = false;
            heldDeleteSandboxId = null;
            heldDelete = null;
            statusEntered = null;
            heldStatus = null;
            resumeEntered = null;
            resumeRelease = null;
            pauseEntered = null;
            pauseRelease = null;
            statusResult = SandboxStatus.RUNNING;
        }

        static void holdCheckStatus(SandboxStatus result) {
            statusResult = result;
            statusEntered = new CountDownLatch(1);
            heldStatus = new CompletableFuture<>();
        }

        static boolean awaitStatusEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return statusEntered.await(timeout, unit);
        }

        static void releaseCheckStatus() {
            CompletableFuture<SandboxStatus> status = heldStatus;
            if (status != null) {
                // Complete off the test thread: the dependent resume() may block and must not
                // block the test thread that is about to release it.
                status.completeAsync(() -> statusResult);
            }
        }

        static void holdResume() {
            resumeEntered = new CountDownLatch(1);
            resumeRelease = new CountDownLatch(1);
        }

        static boolean awaitResumeEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return resumeEntered.await(timeout, unit);
        }

        static void releaseResume() {
            resumeRelease.countDown();
        }

        static void holdPause() {
            pauseEntered = new CountDownLatch(1);
            pauseRelease = new CountDownLatch(1);
        }

        static boolean awaitPauseEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return pauseEntered.await(timeout, unit);
        }

        static void releasePause() {
            pauseRelease.countDown();
        }

        static void holdDeleteOf(String sandboxId) {
            heldDeleteSandboxId = sandboxId;
            heldDelete = new CompletableFuture<>();
            lateCreateDeleted = new CountDownLatch(1);
        }

        static void releaseHeldDelete() {
            heldDelete.complete(null);
        }

        static boolean awaitLateCreateDeleted(long timeout, TimeUnit unit) throws InterruptedException {
            return lateCreateDeleted.await(timeout, unit);
        }

        static void holdNextLaunch() {
            holdNextLaunch = true;
            launchEntered = new CountDownLatch(1);
            launchRelease = new CountDownLatch(1);
        }

        static boolean awaitLaunchEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return launchEntered.await(timeout, unit);
        }

        static void releaseHeldLaunch() {
            launchRelease.countDown();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            return launchWithHold(launchCount.incrementAndGet());
        }

        static CompletableFuture<LaunchedSandbox> launchWithHold(int sequence) {
            if (holdNextLaunch) {
                holdNextLaunch = false;
                launchEntered.countDown();
                try {
                    if (!launchRelease.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("held launch was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("held launch was interrupted", exception);
                }
            }
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox("http://sandbox", "sb-" + sequence));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            if (heldDeleteSandboxId != null && heldDeleteSandboxId.equals(sandboxId)) {
                return heldDelete;
            }
            if ("sb-1".equals(sandboxId) && lateCreateDeleted != null) {
                lateCreateDeleted.countDown();
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            CompletableFuture<SandboxStatus> pending = heldStatus;
            if (pending != null) {
                statusEntered.countDown();
                return pending;
            }
            return CompletableFuture.completedFuture(statusResult);
        }

        @Override
        public CompletableFuture<Void> resume(String sandboxId) {
            CountDownLatch entered = resumeEntered;
            if (entered != null) {
                entered.countDown();
                awaitQuietly(resumeRelease);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> pause(String sandboxId) {
            CountDownLatch entered = pauseEntered;
            if (entered != null) {
                entered.countDown();
                awaitQuietly(pauseRelease);
            }
            return CompletableFuture.completedFuture(null);
        }

        private static void awaitQuietly(CountDownLatch latch) {
            try {
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("status gate was not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("status gate was interrupted", exception);
            }
        }
    }

    /** Launcher that holds T1 after real status validation but before provider scope resolution. */
    private static final class StatusDetachLauncher extends SandboxLauncher {
        private static AtomicInteger statusCalls;
        private static CountDownLatch bothStatusChecks;
        private static CountDownLatch firstValidated;
        private static CountDownLatch firstResolutionRelease;
        private static GatedStatusFuture firstStatus;
        private static CompletableFuture<SandboxStatus> secondStatus;
        private static ThreadLocal<Boolean> firstStatusCaller;

        static void reset() {
            statusCalls = new AtomicInteger();
            bothStatusChecks = new CountDownLatch(2);
            firstValidated = new CountDownLatch(1);
            firstResolutionRelease = new CountDownLatch(1);
            firstStatus = new GatedStatusFuture(firstValidated, firstResolutionRelease);
            secondStatus = new CompletableFuture<>();
            firstStatusCaller = new ThreadLocal<>();
        }

        static void markFirstStatusCaller() {
            firstStatusCaller.set(Boolean.TRUE);
        }

        static void markSecondStatusCaller() {
            firstStatusCaller.set(Boolean.FALSE);
        }

        static boolean awaitBothStatusChecks(long timeout, TimeUnit unit) throws InterruptedException {
            return bothStatusChecks.await(timeout, unit);
        }

        static void completeFirstStatus(SandboxStatus status) {
            // The validation continuation intentionally waits for the race release; do not park the
            // test thread which still has to complete T2's KILLED result.
            firstStatus.completeAsync(() -> status);
        }

        static void completeSecondStatus(SandboxStatus status) {
            secondStatus.complete(status);
        }

        static boolean awaitFirstValidation(long timeout, TimeUnit unit) throws InterruptedException {
            return firstValidated.await(timeout, unit);
        }

        static void releaseFirstProviderResolution() {
            firstResolutionRelease.countDown();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "B"));
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            int call = statusCalls.incrementAndGet();
            bothStatusChecks.countDown();
            Boolean isFirstCaller = firstStatusCaller.get();
            if (isFirstCaller != null) {
                return isFirstCaller ? firstStatus : secondStatus;
            }
            if (call == 1) {
                return firstStatus;
            }
            if (call == 2) {
                return secondStatus;
            }
            return CompletableFuture.completedFuture(SandboxStatus.RUNNING);
        }
    }

    /** Completes dependents only after the validated status stage and an explicit race release. */
    private static final class GatedStatusFuture extends CompletableFuture<SandboxStatus> {
        private final CountDownLatch validated;
        private final CountDownLatch resolutionRelease;

        private GatedStatusFuture(CountDownLatch validated, CountDownLatch resolutionRelease) {
            this.validated = validated;
            this.resolutionRelease = resolutionRelease;
        }

        @Override
        public <U> CompletableFuture<U> thenCompose(
                Function<? super SandboxStatus, ? extends CompletionStage<U>> function) {
            CompletableFuture<U> gated = new CompletableFuture<>();
            super.thenCompose(function).whenComplete(
                    (value, error) -> completeAfterValidation(gated, value, error));
            return gated;
        }

        private <U> void completeAfterValidation(
                CompletableFuture<U> gated, U value, Throwable error) {
            if (error == null) {
                validated.countDown();
            }
            try {
                if (!resolutionRelease.await(5, TimeUnit.SECONDS)) {
                    gated.completeExceptionally(
                            new IllegalStateException("provider resolution was not released"));
                    return;
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                gated.completeExceptionally(exception);
                return;
            }
            if (error == null) {
                gated.complete(value);
            } else {
                gated.completeExceptionally(error);
            }
        }
    }

    /**
     * Pre-deploy pinned launcher with an observable delete. Launch only returns the configured
     * pin; it never creates a physical sandbox, so late-create cleanup must not call delete.
     */
    public static final class PinnedPreDeployLauncher extends SandboxLauncher {

        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static volatile CountDownLatch launchEntered;
        private static volatile CountDownLatch launchRelease;
        private static volatile boolean holdNextLaunch;

        static void reset() {
            launchCount.set(0);
            deletedSandboxIds.clear();
            launchEntered = null;
            launchRelease = null;
            holdNextLaunch = false;
        }

        static void holdNextLaunch() {
            holdNextLaunch = true;
            launchEntered = new CountDownLatch(1);
            launchRelease = new CountDownLatch(1);
        }

        static boolean awaitLaunchEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return launchEntered.await(timeout, unit);
        }

        static void releaseLaunch() {
            launchRelease.countDown();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            launchCount.incrementAndGet();
            if (holdNextLaunch) {
                holdNextLaunch = false;
                launchEntered.countDown();
                try {
                    if (!launchRelease.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("pinned pre_deploy launch was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("pinned pre_deploy launch interrupted", exception);
                }
            }
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "pinned-X"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            return CompletableFuture.completedFuture(SandboxStatus.RUNNING);
        }
    }

    /**
     * Pre-deploy-like launcher that always resolves the same configured pin and holds both cold
     * calls until they overlap, exposing the old "record already present" discard bug.
     */
    public static final class SamePinPreDeployLauncher extends SandboxLauncher {

        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static volatile CountDownLatch bothEntered;
        private static volatile CountDownLatch launchRelease;

        static void reset() {
            launchCount.set(0);
            deletedSandboxIds.clear();
            bothEntered = new CountDownLatch(2);
            launchRelease = new CountDownLatch(1);
        }

        static boolean awaitBothLaunches(long timeout, TimeUnit unit) throws InterruptedException {
            return bothEntered.await(timeout, unit);
        }

        static void releaseLaunches() {
            launchRelease.countDown();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            launchCount.incrementAndGet();
            bothEntered.countDown();
            try {
                if (!launchRelease.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("pinned launches were not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("pinned launch was interrupted", exception);
            }
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "pinned-X"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    public static final class NoDeleteRaceLauncher extends SandboxLauncher {

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            return RaceLauncher.launchWithHold(RaceLauncher.launchCount.incrementAndGet());
        }

        @Override
        public CompletableFuture<SandboxStatus> checkStatus(String sandboxId) {
            return CompletableFuture.completedFuture(SandboxStatus.RUNNING);
        }
    }

    /** Provider whose SPI getter throws once during release preparation. */
    public static final class ThrowingGetterProvider implements SandboxLifecycleProvider {
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static final AtomicReference<Runnable> NEXT_FAILURE = new AtomicReference<>();
        private static final AtomicReference<Runnable> BEFORE_FAILURE = new AtomicReference<>();
        private static final AtomicReference<CompletableFuture<Void>> REQUIRED_SETTLED_BEFORE_DELETE =
                new AtomicReference<>();
        private static final AtomicReference<Boolean> DELETE_SAW_SETTLED_REQUIREMENT =
                new AtomicReference<>();
        private final SandboxEndpoint endpoint;

        public ThrowingGetterProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
        }

        static void reset() {
            deletedSandboxIds.clear();
            NEXT_FAILURE.set(null);
            BEFORE_FAILURE.set(null);
            REQUIRED_SETTLED_BEFORE_DELETE.set(null);
            DELETE_SAW_SETTLED_REQUIREMENT.set(null);
        }

        static void throwOnce() {
            NEXT_FAILURE.set(() -> {
                throw new IllegalStateException("provider getter failed");
            });
        }

        /**
         * Arms the next getter failure and captures the gateway state that is still visible while
         * the failing release attempt is registered.
         *
         * @param observer action run immediately before the getter throws
         */
        static void throwOnceObserving(Runnable observer) {
            BEFORE_FAILURE.set(observer);
            throwOnce();
        }

        static void failWithAssertionOnce() {
            NEXT_FAILURE.set(() -> {
                throw new AssertionError("provider getter failed");
            });
        }

        /**
         * Requires the next physical DELETE to enter only after the given lane predecessor has
         * settled. The observation is recorded instead of asserted so the test can report it.
         *
         * @param predecessor lane future that must already be complete when DELETE is entered
         */
        static void requireSettledBeforeDelete(CompletableFuture<Void> predecessor) {
            DELETE_SAW_SETTLED_REQUIREMENT.set(null);
            REQUIRED_SETTLED_BEFORE_DELETE.set(predecessor);
        }

        static Boolean deleteSawSettledRequirement() {
            return DELETE_SAW_SETTLED_REQUIREMENT.get();
        }

        @Override
        public String getSandboxId() {
            Runnable failure = NEXT_FAILURE.getAndSet(null);
            if (failure != null) {
                Runnable observer = BEFORE_FAILURE.getAndSet(null);
                if (observer != null) {
                    observer.run();
                }
                failure.run();
            }
            return endpoint.sandboxId();
        }

        @Override
        public String getSandboxBaseUrl() {
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            CompletableFuture<Void> required = REQUIRED_SETTLED_BEFORE_DELETE.getAndSet(null);
            if (required != null) {
                DELETE_SAW_SETTLED_REQUIREMENT.set(required.isDone());
            }
            deletedSandboxIds.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** A completed saved outcome whose legacy asynchronous observer can be held outside the lock. */
    private static final class ObserverBlockingCompletedFuture extends CompletableFuture<Void> {
        private final CountDownLatch observerEntered = new CountDownLatch(1);
        private final CountDownLatch observerRelease = new CountDownLatch(1);

        private ObserverBlockingCompletedFuture() {
            complete(null);
        }

        @Override
        public CompletableFuture<Void> whenComplete(BiConsumer<? super Void, ? super Throwable> action) {
            observerEntered.countDown();
            try {
                if (!observerRelease.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("saved outcome observer was not released");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("saved outcome observer interrupted", exception);
            }
            return super.whenComplete(action);
        }

        private boolean awaitObserver(long timeout, TimeUnit unit) throws InterruptedException {
            return observerEntered.await(timeout, unit);
        }

        private boolean hasEnteredObserver() {
            return observerEntered.getCount() == 0;
        }

        private void releaseObserver() {
            observerRelease.countDown();
        }
    }

    /** Store with controllable throw-before-commit and write-before-throw restore failures. */
    private static final class RestoreFailingStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private boolean failNextSet;
        private String failNextSetKey;
        private boolean commitBeforeFailure;
        private Runnable beforeFailedSet;
        private String failNextGetKey;
        private boolean failNextGenerationRead;
        private int successfulGenerationReadsBeforeFailure = -1;
        private int generationReadFailures;
        private IllegalStateException lastSetFailure;
        private IllegalStateException lastGetFailure;

        void failNextSet() {
            failNextSet = true;
            failNextSetKey = null;
            commitBeforeFailure = false;
            beforeFailedSet = null;
        }

        void failNextSetFor(String key) {
            failNextSetKey = key;
            commitBeforeFailure = false;
            beforeFailedSet = null;
        }

        void failNextSetAfterCommitFor(String key) {
            failNextSetKey = key;
            commitBeforeFailure = true;
            beforeFailedSet = null;
        }

        void beforeNextFailedSet(Runnable hook) {
            beforeFailedSet = hook;
        }

        void failNextGetFor(String key) {
            failNextGetKey = key;
        }

        void failNextGenerationRead() {
            failNextGenerationRead = true;
        }

        void failGenerationReadAfter(int successfulReads) {
            successfulGenerationReadsBeforeFailure = successfulReads;
        }

        int generationReadFailures() {
            return generationReadFailures;
        }

        IllegalStateException lastSetFailure() {
            return lastSetFailure;
        }

        IllegalStateException lastGetFailure() {
            return lastGetFailure;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            if (failNextGetKey != null && failNextGetKey.equals(key)) {
                failNextGetKey = null;
                lastGetFailure = new IllegalStateException("get failed");
                throw lastGetFailure;
            }
            return Optional.ofNullable(records.get(key));
        }

        @Override
        synchronized Optional<Object> generationIdentity(SandboxRecord record) {
            if (failNextGenerationRead) {
                failNextGenerationRead = false;
                generationReadFailures++;
                throw new IllegalStateException("generation witness failed");
            }
            if (successfulGenerationReadsBeforeFailure == 0) {
                successfulGenerationReadsBeforeFailure = -1;
                generationReadFailures++;
                throw new IllegalStateException("generation witness failed");
            }
            if (successfulGenerationReadsBeforeFailure > 0) {
                successfulGenerationReadsBeforeFailure--;
            }
            return super.generationIdentity(record);
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            if (failNextSet || (failNextSetKey != null && failNextSetKey.equals(key))) {
                boolean shouldCommit = commitBeforeFailure;
                Runnable hook = beforeFailedSet;
                failNextSet = false;
                failNextSetKey = null;
                commitBeforeFailure = false;
                beforeFailedSet = null;
                if (hook != null) {
                    hook.run();
                }
                if (shouldCommit) {
                    records.put(key, record);
                }
                lastSetFailure = new IllegalStateException("restore failed");
                throw lastSetFailure;
            }
            records.put(key, record);
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return Optional.ofNullable(records.remove(key));
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            List<SandboxRecord> snapshot = new ArrayList<>(records.values());
            records.clear();
            return snapshot;
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return evictExpired(idleTtlSeconds, now, key -> true);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            List<String> expiredKeys = records.entrySet().stream()
                    .filter(entry -> now - entry.getValue().getLastUsedTs() > idleTtlSeconds)
                    .map(Map.Entry::getKey)
                    .toList();
            List<SandboxRecord> removed = new ArrayList<>();
            for (String key : expiredKeys) {
                if (mayEvict.test(key)) {
                    SandboxRecord record = records.remove(key);
                    if (record != null) {
                        removed.add(record);
                    }
                }
            }
            return removed;
        }
    }

    /** Store whose next get for one key fails during public DELETE preparation. */
    private static final class GetFailingStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private volatile String failKey;

        void failNextGet(String key) {
            failKey = key;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            if (failKey != null && failKey.equals(key)) {
                failKey = null;
                throw new IllegalStateException("get failed");
            }
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.put(key, record);
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return Optional.ofNullable(records.remove(key));
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            List<SandboxRecord> snapshot = new ArrayList<>(records.values());
            records.clear();
            return snapshot;
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return List.of();
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            return List.of();
        }
    }

    /** Launcher with per-id controllable DELETE futures, used by the TTL settlement tests. */
    public static final class TtlLauncher extends SandboxLauncher {
        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final List<String> deleteCalls = new CopyOnWriteArrayList<>();
        private static final Map<String, CompletableFuture<Void>> deleteResults = new ConcurrentHashMap<>();

        static void reset() {
            launchCount.set(0);
            deleteCalls.clear();
            deleteResults.clear();
        }

        static void deleteFuture(String sandboxId, CompletableFuture<Void> result) {
            deleteResults.put(sandboxId, result);
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config,
                int timeoutSeconds,
                String isolationKey) {
            return CompletableFuture.completedFuture(
                    new LaunchedSandbox("http://sandbox", "sb-ttl-" + launchCount.incrementAndGet()));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deleteCalls.add(sandboxId);
            return deleteResults.getOrDefault(sandboxId, CompletableFuture.completedFuture(null));
        }
    }

    /** Launcher whose first physical deletion can be held while later calls complete at once. */
    public static final class CohortReleaseLauncher extends SandboxLauncher {
        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final List<String> deleteCalls = new CopyOnWriteArrayList<>();
        private static volatile CompletableFuture<Void> firstDelete;
        private static volatile String nextLaunchId;

        static void reset() {
            launchCount.set(0);
            deleteCalls.clear();
            firstDelete = null;
            nextLaunchId = "X";
        }

        static void nextLaunchId(String sandboxId) {
            nextLaunchId = sandboxId;
        }

        static void holdFirstDelete(CompletableFuture<Void> gate) {
            firstDelete = gate;
        }

        static List<String> deleteCalls() {
            return deleteCalls;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            launchCount.incrementAndGet();
            String launchedId = nextLaunchId;
            nextLaunchId = "X";
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", launchedId));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deleteCalls.add(sandboxId);
            CompletableFuture<Void> gate = firstDelete;
            return deleteCalls.size() == 1 && gate != null
                    ? gate
                    : CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Pre-deploy pin launcher whose first physical DELETE can be held and whose call boundaries
     * stay observable. An unchanged pin alias must never add a DELETE; a genuinely new incarnation
     * may start its DELETE only after the first invocation settled.
     */
    public static final class PreDeployPinLauncher extends SandboxLauncher {
        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final AtomicInteger deleteCount = new AtomicInteger();
        private static final List<String> deleteEvents = new CopyOnWriteArrayList<>();
        private static volatile CompletableFuture<Void> firstDelete;

        static void reset() {
            launchCount.set(0);
            deleteCount.set(0);
            deleteEvents.clear();
            firstDelete = null;
        }

        static void holdFirstDelete(CompletableFuture<Void> gate) {
            firstDelete = gate;
        }

        static List<String> deleteEvents() {
            return deleteEvents;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            launchCount.incrementAndGet();
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "X"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            int call = deleteCount.incrementAndGet();
            deleteEvents.add("start:" + sandboxId);
            CompletableFuture<Void> gate = firstDelete;
            if (call == 1 && gate != null) {
                firstDelete = null;
                return gate.whenComplete((unused, error) -> deleteEvents.add("settled:" + sandboxId));
            }
            deleteEvents.add("settled:" + sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** TTL launcher whose first deletion is held so cohort sequencing is observable. */
    public static final class CohortTtlLauncher extends SandboxLauncher {
        private static final AtomicInteger launchCount = new AtomicInteger();
        private static final List<String> deleteCalls = new CopyOnWriteArrayList<>();
        private static final List<String> deleteEvents = new CopyOnWriteArrayList<>();
        private static final List<String> deleteThreads = new CopyOnWriteArrayList<>();
        private static volatile CompletableFuture<Void> firstDelete;

        static void reset() {
            launchCount.set(0);
            deleteCalls.clear();
            deleteEvents.clear();
            deleteThreads.clear();
            firstDelete = null;
        }

        static void holdFirstDelete(CompletableFuture<Void> gate) {
            firstDelete = gate;
        }

        static List<String> deleteCalls() {
            return deleteCalls;
        }

        static List<String> deleteEvents() {
            return deleteEvents;
        }

        static List<String> deleteThreads() {
            return deleteThreads;
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            launchCount.incrementAndGet();
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "X"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deleteCalls.add(sandboxId);
            deleteThreads.add(Thread.currentThread().getName());
            deleteEvents.add("start:" + sandboxId);
            CompletableFuture<Void> gate = firstDelete;
            if (deleteCalls.size() == 1 && gate != null) {
                firstDelete = null;
                return gate.whenComplete((unused, error) -> deleteEvents.add("settled:" + sandboxId));
            }
            deleteEvents.add("settled:" + sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Models a store which serializes on write and deserializes on read. */
    private static class CopyingRaceStore extends AbstractSandboxStore {
        private final InMemorySandboxStore records = new InMemorySandboxStore();

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return records.get(key).map(CopyingRaceStore::copy);
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.set(key, copy(record));
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return records.hdel(key).map(CopyingRaceStore::copy);
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            return records.flushdb().stream().map(CopyingRaceStore::copy).toList();
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int ttl, double now) {
            return evictExpired(ttl, now, key -> true);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int ttl, double now, Predicate<String> mayEvict) {
            return records.evictExpired(ttl, now, mayEvict).stream().map(CopyingRaceStore::copy).toList();
        }

        private static SandboxRecord copy(SandboxRecord record) {
            return new SandboxRecord(record.getSandboxId(), record.getBaseUrl(), record.getStatus(),
                    record.getLauncherType(), record.getSandboxType(), record.getContainerConfigHash(),
                    record.getCreatedTs(), record.getLastUsedTs(), record.getMetadata());
        }
    }

    /** Copying store that rejects only the caller snapshot's next generation witness check. */
    private static final class WitnessFailingCopyingStore extends CopyingRaceStore {
        private SandboxRecord failingRequested;

        void failNextMatchFor(SandboxRecord requested) {
            failingRequested = requested;
        }

        @Override
        Optional<Object> generationIdentity(SandboxRecord record) {
            if (record == failingRequested) {
                failingRequested = null;
                throw new IllegalStateException("requested generation witness failed");
            }
            return super.generationIdentity(record);
        }
    }

    /** Provider whose physical DELETE returns a per-id controllable future. */
    public static final class GatedLifecycleProvider implements SandboxLifecycleProvider {
        private static final List<String> deleteCalls = new CopyOnWriteArrayList<>();
        private static final List<String> deleteTargets = new CopyOnWriteArrayList<>();
        private static final Map<String, CompletableFuture<Void>> deleteResults = new ConcurrentHashMap<>();
        private static final AtomicBoolean FAIL_NEXT_GETTER = new AtomicBoolean();
        private final SandboxEndpoint endpoint;

        public GatedLifecycleProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
        }

        static void reset() {
            deleteCalls.clear();
            deleteTargets.clear();
            deleteResults.clear();
            FAIL_NEXT_GETTER.set(false);
        }

        static void deleteFuture(String sandboxId, CompletableFuture<Void> result) {
            deleteResults.put(sandboxId, result);
        }

        static void failNextGetter() {
            FAIL_NEXT_GETTER.set(true);
        }

        private static void throwIfGetterFails() {
            if (FAIL_NEXT_GETTER.compareAndSet(true, false)) {
                throw new IllegalStateException("gated provider getter failed");
            }
        }

        @Override
        public String getSandboxId() {
            throwIfGetterFails();
            return endpoint.sandboxId();
        }

        @Override
        public String getSandboxBaseUrl() {
            throwIfGetterFails();
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            deleteCalls.add(sandboxId);
            deleteTargets.add(endpoint.baseUrl() + "|" + sandboxId);
            return deleteResults.getOrDefault(sandboxId, CompletableFuture.completedFuture(null));
        }
    }

    /** Provider whose physical delete is observable independently of the launcher. */
    public static final class CountingLifecycleProvider implements SandboxLifecycleProvider {
        private static final List<String> deleteCalls = new CopyOnWriteArrayList<>();
        private final SandboxEndpoint endpoint;

        public CountingLifecycleProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
        }

        static void reset() {
            deleteCalls.clear();
        }

        @Override
        public String getSandboxId() {
            return endpoint.sandboxId();
        }

        @Override
        public String getSandboxBaseUrl() {
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            deleteCalls.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Store that lets the test observe/register on both pending barriers after all keys in one
     * sweep were accepted but before the handoff futures are completed.
     */
    private static final class HookedSandboxStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private volatile Runnable afterEviction;
        private Runnable afterNextSet;

        void afterEviction(Runnable hook) {
            this.afterEviction = hook;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.put(key, record);
            if (afterNextSet != null) {
                Runnable hook = afterNextSet;
                afterNextSet = null;
                hook.run();
            }
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return Optional.ofNullable(records.remove(key));
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            List<SandboxRecord> snapshot = new ArrayList<>(records.values());
            records.clear();
            return snapshot;
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return evictExpired(idleTtlSeconds, now, key -> true);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            List<String> expired = records.entrySet().stream()
                    .filter(entry -> now - entry.getValue().getLastUsedTs() > idleTtlSeconds)
                    .map(Map.Entry::getKey)
                    .toList();
            List<SandboxRecord> removed = new ArrayList<>();
            for (String key : expired) {
                if (mayEvict.test(key)) {
                    SandboxRecord record = records.remove(key);
                    if (record != null) {
                        removed.add(record);
                    }
                }
            }
            Runnable hook = afterEviction;
            if (hook != null) {
                hook.run();
            }
            return removed;
        }
    }

    /**
     * Test gateway that runs a hook immediately after a sweep returned and before
     * {@code createNewSandbox} rechecks the pending barrier and epoch, making the epoch-only
     * re-resolution branch deterministic.
     */
    private static final class SweepHookGateway extends SandboxGateway {
        private volatile Runnable afterSweep;

        SweepHookGateway(AbstractSandboxStore store) {
            super(null, store);
        }

        void afterSweep(Runnable hook) {
            this.afterSweep = hook;
        }

        @Override
        CompletableFuture<Void> evictIdle(double now, SandboxGatewayConfig config) {
            CompletableFuture<Void> batch = super.evictIdle(now, config);
            Runnable hook = afterSweep;
            if (hook != null) {
                afterSweep = null;
                hook.run();
            }
            return batch;
        }
    }

    /** Endpoint-only launcher: returns a base URL without an id and records baseline delete calls. */
    public static final class EndpointOnlyLauncher extends SandboxLauncher {
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();

        static void reset() {
            deletedSandboxIds.clear();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Launcher that records baseline delete calls so the deleted id itself is observable. */
    public static final class RecordingDeleteLauncher extends SandboxLauncher {
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static final AtomicBoolean RETURN_NULL_DELETE_ONCE = new AtomicBoolean();

        static void reset() {
            deletedSandboxIds.clear();
            RETURN_NULL_DELETE_ONCE.set(false);
        }

        static void returnNullDeleteFutureOnce() {
            RETURN_NULL_DELETE_ONCE.set(true);
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "recorded"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            if (RETURN_NULL_DELETE_ONCE.compareAndSet(true, false)) {
                return null;
            }
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Provider whose publication action can be held after the gateway gate validated it but
     * before the shared publication runs.
     */
    public static final class GatePublishingProvider implements SandboxLifecycleProvider {
        private static final List<String> deletedSandboxIds = new CopyOnWriteArrayList<>();
        private static volatile GatePublishingProvider instance;
        private static volatile CountDownLatch publishActionEntered;
        private static volatile CountDownLatch publishActionRelease;
        private static volatile CountDownLatch providerDeleteEntered;
        private static volatile CompletableFuture<Void> nextDeleteGate;
        private static final AtomicInteger publishActionCount = new AtomicInteger();
        private static final AtomicBoolean FAIL_NEXT_DELETE_SYNCHRONOUSLY = new AtomicBoolean();
        private static final AtomicBoolean RETURN_NULL_DELETE_ONCE = new AtomicBoolean();
        private static volatile IllegalStateException nextPublishActionFailure;
        private static volatile Runnable beforePublishActionFailure;
        private final SandboxEndpoint endpoint;
        private final SandboxLifecycleProvider.SandboxPublicationHook hook;
        private volatile String sandboxId;

        public GatePublishingProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
            this.sandboxId = endpoint.sandboxId();
            Object candidate = config.getParams() == null
                    ? null
                    : config.getParams().get(SANDBOX_PUBLICATION_HOOK_PARAM);
            this.hook = candidate instanceof SandboxLifecycleProvider.SandboxPublicationHook publicationHook
                    ? publicationHook
                    : null;
            instance = this;
        }

        static void reset() {
            deletedSandboxIds.clear();
            instance = null;
            publishActionEntered = new CountDownLatch(1);
            publishActionRelease = new CountDownLatch(1);
            providerDeleteEntered = new CountDownLatch(1);
            nextDeleteGate = null;
            publishActionCount.set(0);
            FAIL_NEXT_DELETE_SYNCHRONOUSLY.set(false);
            RETURN_NULL_DELETE_ONCE.set(false);
            nextPublishActionFailure = null;
            beforePublishActionFailure = null;
        }

        static GatePublishingProvider instance() {
            return instance;
        }

        static CompletableFuture<Void> holdNextDelete() {
            CompletableFuture<Void> gate = new CompletableFuture<>();
            nextDeleteGate = gate;
            return gate;
        }

        static void failNextDeleteSynchronously() {
            FAIL_NEXT_DELETE_SYNCHRONOUSLY.set(true);
        }

        static void returnNullDeleteFutureOnce() {
            RETURN_NULL_DELETE_ONCE.set(true);
        }

        static void failNextPublishAction(IllegalStateException failure, Runnable beforeFailure) {
            nextPublishActionFailure = failure;
            beforePublishActionFailure = beforeFailure;
        }

        static long deleteCount(String sandboxId) {
            return deletedSandboxIds.stream().filter(sandboxId::equals).count();
        }

        static boolean awaitPublishActionEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return publishActionEntered.await(timeout, unit);
        }

        static void releasePublishAction() {
            publishActionRelease.countDown();
        }

        static boolean awaitProviderDelete(long timeout, TimeUnit unit) throws InterruptedException {
            return providerDeleteEntered.await(timeout, unit);
        }

        boolean publish(String newSandboxId) {
            if (hook == null) {
                throw new IllegalStateException("publication hook is not available");
            }
            return hook.publish(newSandboxId, () -> {
                publishActionCount.incrementAndGet();
                publishActionEntered.countDown();
                IllegalStateException actionFailure = nextPublishActionFailure;
                if (actionFailure != null) {
                    nextPublishActionFailure = null;
                    Runnable beforeFailure = beforePublishActionFailure;
                    beforePublishActionFailure = null;
                    if (beforeFailure != null) {
                        beforeFailure.run();
                    }
                    throw actionFailure;
                }
                try {
                    if (!publishActionRelease.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("publication action was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("publication action interrupted", exception);
                }
                sandboxId = newSandboxId;
            });
        }

        @Override
        public String getSandboxId() {
            return sandboxId;
        }

        @Override
        public String getSandboxBaseUrl() {
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            providerDeleteEntered.countDown();
            if (FAIL_NEXT_DELETE_SYNCHRONOUSLY.compareAndSet(true, false)) {
                throw new IllegalStateException("synchronous delete failed");
            }
            if (RETURN_NULL_DELETE_ONCE.compareAndSet(true, false)) {
                return null;
            }
            CompletableFuture<Void> gate = nextDeleteGate;
            if (gate != null) {
                nextDeleteGate = null;
                return gate;
            }
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Provider whose construction count exposes an acquisition that had to be re-resolved. */
    public static final class ConstructCountingProvider implements SandboxLifecycleProvider {
        private static final AtomicInteger constructCount = new AtomicInteger();
        private final SandboxEndpoint endpoint;

        public ConstructCountingProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
            constructCount.incrementAndGet();
        }

        static void reset() {
            constructCount.set(0);
        }

        @Override
        public String getSandboxId() {
            return endpoint.sandboxId();
        }

        @Override
        public String getSandboxBaseUrl() {
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Provider whose first construction is held so a release can complete before it installs. */
    public static final class GatedConstructProvider implements SandboxLifecycleProvider {
        private static final AtomicInteger constructCount = new AtomicInteger();
        private static final List<GatedConstructProvider> instances = new CopyOnWriteArrayList<>();
        private static volatile CountDownLatch firstConstructionEntered;
        private static volatile CountDownLatch firstConstructionRelease;
        private final SandboxEndpoint endpoint;

        public GatedConstructProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
            instances.add(this);
            if (constructCount.incrementAndGet() == 1) {
                firstConstructionEntered.countDown();
                try {
                    if (!firstConstructionRelease.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("provider construction was not released");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("provider construction interrupted", exception);
                }
            }
        }

        static void reset() {
            constructCount.set(0);
            instances.clear();
            firstConstructionEntered = new CountDownLatch(1);
            firstConstructionRelease = new CountDownLatch(1);
        }

        static boolean awaitFirstConstructionEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return firstConstructionEntered.await(timeout, unit);
        }

        static void releaseFirstConstruction() {
            firstConstructionRelease.countDown();
        }

        @Override
        public String getSandboxId() {
            return endpoint.sandboxId();
        }

        @Override
        public String getSandboxBaseUrl() {
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Store whose next hdel fails before removing the record. */
    private static final class ExtractionFailingStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private boolean failNextHdel;

        void failNextHdel() {
            failNextHdel = true;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.put(key, record);
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            if (failNextHdel) {
                failNextHdel = false;
                throw new IllegalStateException("hdel failed");
            }
            return Optional.ofNullable(records.remove(key));
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            List<SandboxRecord> snapshot = new ArrayList<>(records.values());
            records.clear();
            return snapshot;
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return List.of();
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            return List.of();
        }
    }

    /** Store whose sweep accepts a claim and then fails around the actual record removal. */
    private static final class RemovalFailingStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private final boolean removeBeforeThrow;
        private volatile boolean failNextRemoval;
        private volatile int skippedSweeps;

        RemovalFailingStore(boolean removeBeforeThrow) {
            this.removeBeforeThrow = removeBeforeThrow;
        }

        void failBeforeRemoval() {
            failNextRemoval = true;
        }

        void skipNextSweep() {
            skippedSweeps++;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.put(key, record);
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return Optional.ofNullable(records.remove(key));
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            List<SandboxRecord> snapshot = new ArrayList<>(records.values());
            records.clear();
            return snapshot;
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return evictExpired(idleTtlSeconds, now, key -> true);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            if (skippedSweeps > 0) {
                skippedSweeps--;
                return List.of();
            }
            List<String> expired = records.entrySet().stream()
                    .filter(entry -> now - entry.getValue().getLastUsedTs() > idleTtlSeconds)
                    .map(Map.Entry::getKey)
                    .toList();
            for (String key : expired) {
                if (!mayEvict.test(key)) {
                    continue;
                }
                if (failNextRemoval) {
                    failNextRemoval = false;
                    if (removeBeforeThrow) {
                        records.remove(key);
                    }
                    throw new IllegalStateException("store removal failed");
                }
                records.remove(key);
            }
            return List.of();
        }
    }

    /** Store whose sweep commits A, accepts a slot for an ineligible B, then throws. */
    private static final class ThrowingSlotStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private volatile Runnable beforeThrow;

        void beforeThrow(Runnable hook) {
            this.beforeThrow = hook;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            records.put(key, record);
        }

        @Override
        public synchronized Optional<SandboxRecord> hdel(String key) {
            return Optional.ofNullable(records.remove(key));
        }

        @Override
        public synchronized List<SandboxRecord> flushdb() {
            List<SandboxRecord> snapshot = new ArrayList<>(records.values());
            records.clear();
            return snapshot;
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
            return evictExpired(idleTtlSeconds, now, key -> true);
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            List<SandboxRecord> removed = new ArrayList<>();
            if (mayEvict.test("A")) {
                SandboxRecord record = records.remove("A");
                if (record != null) {
                    removed.add(record);
                }
            }
            // B accepts an execution slot, then fails the gateway's expiry revalidation because
            // its last-used timestamp is fresh. The sweep then throws before handing off.
            mayEvict.test("B");
            Runnable hook = beforeThrow;
            if (hook != null) {
                hook.run();
            }
            throw new IllegalStateException("eviction batch exploded");
        }
    }
}

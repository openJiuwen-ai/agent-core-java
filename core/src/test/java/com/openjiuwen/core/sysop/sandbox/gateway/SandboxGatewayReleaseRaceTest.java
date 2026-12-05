/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
    private static final String SANDBOX_TYPE = "release-race-sandbox";
    private static final String PROVIDER_SANDBOX_TYPE = "release-race-provider-sandbox";

    private final ThreadPoolExecutor callerExecutor = newCallerExecutor();

    @AfterEach
    void cleanup() {
        callerExecutor.shutdownNow();
        SandboxRegistry.unregisterLauncher(LAUNCHER);
        SandboxRegistry.unregisterLauncher(NO_DELETE_LAUNCHER);
        SandboxRegistry.unregisterLauncher(TTL_LAUNCHER);
        SandboxRegistry.unregisterLauncher(ENDPOINT_ONLY_LAUNCHER);
        SandboxRegistry.unregisterLauncher(RECORDING_LAUNCHER);
        SandboxRegistry.unregisterProvider(PROVIDER_SANDBOX_TYPE, "shell");
        SandboxRegistry.unregisterProvider(SANDBOX_TYPE, "shell");
        SandboxRegistry.registerLauncher("pre_deploy", PreDeploymentLauncher.class);
        RaceLauncher.reset();
        SamePinPreDeployLauncher.reset();
        TtlLauncher.reset();
        EndpointOnlyLauncher.reset();
        RecordingDeleteLauncher.reset();
        CountingLifecycleProvider.reset();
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

    private static SandboxRecord providerRecord(String sandboxId, String baseUrl) {
        return new SandboxRecord(
                sandboxId, baseUrl, SandboxStatus.RUNNING, LAUNCHER, PROVIDER_SANDBOX_TYPE, "hash");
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
        private static final java.util.concurrent.atomic.AtomicBoolean THROW_ONCE =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final SandboxEndpoint endpoint;

        public ThrowingGetterProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = endpoint;
        }

        static void reset() {
            deletedSandboxIds.clear();
            THROW_ONCE.set(false);
        }

        static void throwOnce() {
            THROW_ONCE.set(true);
        }

        @Override
        public String getSandboxId() {
            if (THROW_ONCE.compareAndSet(true, false)) {
                throw new IllegalStateException("provider getter failed");
            }
            return endpoint.sandboxId();
        }

        @Override
        public String getSandboxBaseUrl() {
            return endpoint.baseUrl();
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Store whose next restore write fails once. */
    private static final class RestoreFailingStore extends AbstractSandboxStore {
        private final Map<String, SandboxRecord> records = new LinkedHashMap<>();
        private boolean failNextSet;

        void failNextSet() {
            failNextSet = true;
        }

        @Override
        public synchronized Optional<SandboxRecord> get(String key) {
            return Optional.ofNullable(records.get(key));
        }

        @Override
        public synchronized void set(String key, SandboxRecord record) {
            if (failNextSet) {
                failNextSet = false;
                throw new IllegalStateException("restore failed");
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
            return List.of();
        }

        @Override
        public synchronized List<SandboxRecord> evictExpired(
                int idleTtlSeconds, double now, Predicate<String> mayEvict) {
            return List.of();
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

        static void reset() {
            deletedSandboxIds.clear();
        }

        @Override
        public CompletableFuture<LaunchedSandbox> launch(
                SandboxLauncherConfig config, int timeoutSeconds, String isolationKey) {
            return CompletableFuture.completedFuture(new LaunchedSandbox("http://sandbox", "recorded"));
        }

        @Override
        public CompletableFuture<Void> delete(String sandboxId) {
            deletedSandboxIds.add(sandboxId);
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
        private static final AtomicBoolean FAIL_NEXT_DELETE_SYNCHRONOUSLY = new AtomicBoolean();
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
            FAIL_NEXT_DELETE_SYNCHRONOUSLY.set(false);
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
                publishActionEntered.countDown();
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

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.core.common.concurrent.InterruptSignals;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.GatewayConfig;
import com.openjiuwen.core.sysop.config.GatewayInvokeRequest;
import com.openjiuwen.core.sysop.config.SandboxCreateRequest;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistry;
import com.openjiuwen.core.sysop.sandbox.launchers.LaunchedSandbox;
import com.openjiuwen.core.sysop.sandbox.launchers.PreDeploymentLauncher;
import com.openjiuwen.core.sysop.sandbox.launchers.SandboxLauncher;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.AioCodeProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.AioFsProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.AioShellProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxCodeProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxFsProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxShellProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Mirrors Python's {@code SandboxGateway} in
 * {@code openjiuwen/core/sys_operation/sandbox/gateway/gateway.py}.
 */
public class SandboxGateway {

    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxGateway.class);

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final ObjectMapper HASH_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private static SandboxGateway instance;

    /** Marks a record whose id was published by the provider publication hook. */
    private static final String PROVIDER_PUBLISHED_ID_METADATA = "_ojw_provider_published_sandbox_id";

    /**
     * TTL settlement is executed by a fixed set of independent workers. Each accepted eviction
     * claim owns one worker from physical deletion through pending-release notification, so one
     * key's synchronous continuation can never prevent another accepted key from progressing.
     * CallerRuns is not used: it would re-introduce cross-key serialization on the sweeping thread.
     */
    private static final int EVICTION_WORKER_COUNT = 2;

    private static final long EVICTION_WORKER_KEEP_ALIVE_SECONDS = 30L;

    /**
     * A public DELETE claim covers one physical deletion until its future actually settles.
     * There is deliberately no time-based expiry: a slow provider must never let a second DELETE
     * take over the same target while the first request is still on the wire.
     */

    private static final AtomicInteger GATEWAY_SEQUENCE = new AtomicInteger();

    private final GatewayConfig config;

    private final Map<ProviderCacheKey, Object> providerCache = new ConcurrentHashMap<>();

    private final AbstractSandboxStore store;

    // Guarded by store; acquisition waits until physical release has finished.
    private final Map<String, CompletableFuture<Void>> pendingReleases = new LinkedHashMap<>();

    // Guarded by store. A paused record keeps only the physical deletion capability of the
    // provider that owned it. The capability is never put back into providerCache (which would
    // resurrect an executable provider without going through the PAUSED -> resume path). It is
    // taken from this map atomically with the record when a release/TTL claim detaches it, carried
    // by the claim, and only restored when the original record is restored.
    private final Map<String, RecordDeleter> retainedDeleters = new LinkedHashMap<>();

    // Guarded by store. A public DELETE of one physical target claims that (baseUrl, sandboxId)
    // pair for the duration of its asynchronous physical deletion. Claims are deliberately not
    // pendingReleases: they are per physical target rather than per isolation key, they never
    // block a genuinely new provider/generation for the same isolation key, and they do not
    // serialize unrelated targets. A managed release or TTL sweep that would settle the same
    // physical target while the claim is live must not succeed locally.
    private final Map<PublicDeleteTarget, PublicDeleteClaim> publicDeleteClaims = new LinkedHashMap<>();

    // Guarded by store. The physical target a managed release or TTL settlement is currently
    // deleting, keyed by the isolation key that owns the settlement. Public DELETE scans every
    // value, so the same (baseUrl, sandboxId) target stays busy even when it is reached through
    // another isolation key's provider or a launcher override. Like public claims there is no
    // time-based expiry: only the owning settlement removes the mapping. keep/pause releases and
    // blank ids have no physical target and never register.
    private final Map<String, ManagedDeletionTarget> managedDeletionTargets = new LinkedHashMap<>();

    // Dedicated daemon workers for TTL settlement. SynchronousQueue + AbortPolicy means a key is
    // only claimed after its worker slot was actually accepted; otherwise the record stays for the
    // next sweep and no pending release is registered.
    private final ThreadPoolExecutor evictionWorkers;

    // Guarded by store. Bumped when a release detaches the current record. A create/provider
    // acquisition captures the value before launching and refuses to publish its record/provider
    // if the value changed, so work that crossed a release cannot resurrect the pre-release
    // generation. An entry is removed once the last tracked operation for the key finishes and no
    // release is pending, keeping both maps bounded by in-flight work rather than by every
    // isolation key that ever released a sandbox.
    private final Map<String, Long> releaseEpochs = new LinkedHashMap<>();

    // Guarded by store. Number of create/provider-acquisition attempts currently in flight per key.
    private final Map<String, Integer> activeOperations = new LinkedHashMap<>();

    public SandboxGateway() {
        this(null, new InMemorySandboxStore());
    }

    public SandboxGateway(GatewayConfig config) {
        this(config, new InMemorySandboxStore());
    }

    SandboxGateway(GatewayConfig config, AbstractSandboxStore store) {
        this.config = config == null ? GatewayConfig.builder().build() : config;
        this.store = store;
        this.evictionWorkers = newEvictionExecutor();
        registerBuiltinLaunchers();
        registerBuiltinProviders();
    }

    private ThreadPoolExecutor newEvictionExecutor() {
        int gatewayId = GATEWAY_SEQUENCE.incrementAndGet();
        AtomicInteger workerSequence = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("sandbox-gateway-evict-" + gatewayId + "-" + workerSequence.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failedThread, error) -> LOGGER.error(
                    "Uncaught exception in sandbox gateway eviction worker {}", failedThread.getName(), error));
            return thread;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                EVICTION_WORKER_COUNT,
                EVICTION_WORKER_COUNT,
                EVICTION_WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public static synchronized SandboxGateway getInstance(GatewayConfig config) {
        if (instance == null) {
            instance = new SandboxGateway(config);
        }
        return instance;
    }

    static void registerBuiltinLaunchers() {
        SandboxRegistry.registerLauncher("pre_deploy", PreDeploymentLauncher.class);
    }

    static void registerBuiltinProviders() {
        SandboxRegistry.registerProvider("aio", "fs", AioFsProvider.class);
        SandboxRegistry.registerProvider("aio", "shell", AioShellProvider.class);
        SandboxRegistry.registerProvider("aio", "code", AioCodeProvider.class);
        SandboxRegistry.registerProvider("jiuwenbox", "fs", JiuwenBoxFsProvider.class);
        SandboxRegistry.registerProvider("jiuwenbox", "shell", JiuwenBoxShellProvider.class);
        SandboxRegistry.registerProvider("jiuwenbox", "code", JiuwenBoxCodeProvider.class);
    }

    public CompletableFuture<GatewayResponse> handleRequest(
            SandboxGatewayConfig config,
            GatewayInvokeRequest request) {
        return getOrCreateProvider(config, request.getIsolationKey(), request.getOpType())
                .thenCompose(provider -> invokeRequest(provider, request).thenApply(response -> {
                    syncProviderSandboxId(provider, request.getIsolationKey(), request.getOpType());
                    return response;
                }))
                .exceptionally(error -> errorResponse(rootCauseMessage(error), null));
    }

    public CompletableFuture<Flow.Publisher<?>> handleStreamRequest(
            SandboxGatewayConfig config,
            GatewayInvokeRequest request) {
        return getOrCreateProvider(config, request.getIsolationKey(), request.getOpType())
                .thenCompose(provider -> invokeStreamRequest(provider, request).thenApply(stream -> {
                    syncProviderSandboxId(provider, request.getIsolationKey(), request.getOpType());
                    return stream;
                }));
    }

    CompletableFuture<Object> getOrCreateProvider(
            SandboxGatewayConfig config,
            String isolationKey,
            String opType) {
        ProviderCacheKey cacheKey = new ProviderCacheKey(isolationKey, opType);
        long releaseEpoch;
        synchronized (store) {
            CompletableFuture<Void> pendingRelease = pendingReleases.get(isolationKey);
            if (pendingRelease != null) {
                return pendingRelease.thenCompose(unused -> getOrCreateProvider(config, isolationKey, opType));
            }
            Object cached = providerCache.get(cacheKey);
            if (cached != null) {
                return CompletableFuture.completedFuture(cached);
            }
            releaseEpoch = beginOperation(isolationKey);
        }
        CompletableFuture<Object> acquisition;
        try {
            acquisition = getEndpoint(config, isolationKey).thenCompose(endpoint -> {
                AtomicReference<Object> providerRef = new AtomicReference<>();
                Object provider = SandboxRegistry.createProvider(
                        config.getLauncherConfig().getSandboxType(),
                        opType,
                        endpoint,
                        providerConfig(config, isolationKey, cacheKey, providerRef));
                providerRef.set(provider);
                synchronized (store) {
                    if (currentReleaseEpoch(isolationKey) == releaseEpoch
                            && !pendingReleases.containsKey(isolationKey)) {
                        // Two concurrent cache misses may construct two providers for the same
                        // key. Only the first installs; every caller must return that winner so
                        // a later constructor cannot displace a provider whose publication hook
                        // or operation is already in flight.
                        Object winner = providerCache.putIfAbsent(cacheKey, provider);
                        return CompletableFuture.completedFuture(winner == null ? provider : winner);
                    }
                }
                // A release crossed provider construction: the endpoint may belong to the
                // generation the release removed. Do not cache or reuse it; resolve again.
                return getOrCreateProvider(config, isolationKey, opType);
            });
        } catch (RuntimeException | Error error) {
            finishOperation(isolationKey);
            throw error;
        }
        return acquisition.whenComplete((provider, error) -> finishOperation(isolationKey)).copy();
    }

    /**
     * Detaches every cached provider for the exact isolation key. The structured cache key keeps
     * this distinct from a raw string prefix, so an isolation key that is a prefix of another
     * (for example {@code session:a} vs {@code session:a:child}) cannot remove its neighbours.
     *
     * @param isolationKey exact isolation scope whose cached providers are detached
     * @return every provider entry actually removed, keyed by its cache key
     */
    private Map<ProviderCacheKey, Object> detachProviderCache(String isolationKey) {
        Map<ProviderCacheKey, Object> removed = new LinkedHashMap<>();
        for (Map.Entry<ProviderCacheKey, Object> entry : providerCache.entrySet()) {
            if (Objects.equals(isolationKey, entry.getKey().isolationKey())
                    && providerCache.remove(entry.getKey(), entry.getValue())) {
                removed.put(entry.getKey(), entry.getValue());
            }
        }
        return removed;
    }

    public CompletableFuture<GatewayResponse> getSandbox(SandboxCreateRequest request) {
        return getEndpoint(request.getConfig(), request.getIsolationKey())
                .thenApply(endpoint -> successResponse(endpoint))
                .exceptionally(error -> errorResponse(rootCauseMessage(error), null));
    }

    public CompletableFuture<GatewayResponse> releaseSandbox(String isolationKey, String onStop) {
        ReleasePreparation preparation = prepareRelease(isolationKey, onStop);
        if (preparation.earlyResponse() != null) {
            return preparation.earlyResponse();
        }
        if (preparation.error() != null) {
            preparation.completion().complete(null);
            return CompletableFuture.completedFuture(
                    errorResponse(rootCauseMessage(preparation.error()), Boolean.FALSE));
        }
        ReleaseSettlement settlement = preparation.settlement();
        CompletableFuture<Void> releaseFuture = CompletableFuture.completedFuture(null)
                .thenCompose(unused -> releaseRecord(settlement.isolationKey(), settlement.record(),
                        settlement.onStop(), preparation.provider(), settlement.deleter()));
        return releaseFuture.handle((unused, error) -> finishReleaseResponse(settlement, error)).copy();
    }

    private ReleasePreparation prepareRelease(String isolationKey, String onStop) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        synchronized (store) {
            try {
                Optional<SandboxRecord> currentRecord = store.get(isolationKey);
                if (currentRecord.isPresent() && publicDeleteInFlight(currentRecord.get())) {
                    // A public DELETE already owns the physical deletion of this target. A local
                    // detach/removal now would turn the caller-visible release into a false
                    // success while the real DELETE is still unresolved. Keep the record and the
                    // provider capability for a retry once the in-flight DELETE settles.
                    return ReleasePreparation.busy(currentRecord.get());
                }
                Optional<DetachedRelease> removed = detachRecordForRelease(isolationKey);
                if (removed.isEmpty()) {
                    return absentReleasePreparation(isolationKey);
                }
                return activateRelease(isolationKey, removed.get(), onStop, completion);
            } catch (RuntimeException | Error error) {
                // Store access and record extraction happen after the lock was taken. Any failure
                // here must become an error response and clear the owner-scoped bookkeeping
                // instead of escaping synchronously or leaving a stale epoch behind.
                Throwable preparationError = error;
                try {
                    rollbackReleasePreparation(
                            isolationKey, null, new LinkedHashMap<>(), null, completion);
                } catch (RuntimeException | Error rollbackError) {
                    preparationError = rollbackError;
                }
                return ReleasePreparation.failed(preparationError, completion);
            }
        }
    }

    private ReleasePreparation absentReleasePreparation(String isolationKey) {
        if (pendingReleases.containsKey(isolationKey) || activeOperations.containsKey(isolationKey)) {
            // A pending release or an in-flight create/provider acquisition still owns this
            // key: its outcome is unknown and a concurrent release must not claim success.
            // This also keeps a first create that has not published its record from being
            // mistaken for an already-released generation.
            return ReleasePreparation.notFound();
        }
        // No record, no pending release and no active operation: the store has already
        // confirmed the sandbox is absent (TTL/manual deletion or a completed release).
        // Release is idempotent and needs no physical DELETE.
        return ReleasePreparation.idempotent();
    }

    private ReleasePreparation activateRelease(String isolationKey, DetachedRelease detached,
            String onStop, CompletableFuture<Void> completion) {
        SandboxRecord record = detached.record();
        Map<ProviderCacheKey, Object> removedProviders = new LinkedHashMap<>();
        try {
            releaseEpochs.merge(isolationKey, 1L, Long::sum);
            pendingReleases.put(isolationKey, completion);
            if (isPhysicalRelease(onStop)) {
                registerManagedDeletionTarget(isolationKey, record, completion);
            }
            removedProviders = detachProviderCache(isolationKey);
            // Detach providers before locating the lifecycle provider. An old provider still
            // handling a request then cannot pass the publication gate (pending set) or write
            // its id back through the callback, and the capability is resolved under the same
            // critical section that detached the record.
            Optional<SandboxLifecycleProvider> provider =
                    findLifecycleProviderForRelease(removedProviders.values(), record);
            RecordDeleter deleter = effectiveDeleter(
                    isolationKey, record, detached.retainedDeleter(), provider).orElse(null);
            return ReleasePreparation.detached(new ReleaseSettlement(
                    isolationKey, record, onStop, deleter, removedProviders, completion), provider);
        } catch (RuntimeException | Error error) {
            // Record extraction, provider SPI getters and capability resolution all happen
            // after the store was touched. Any failure here must become an error response and
            // roll the preparation back instead of escaping synchronously or leaving a
            // permanently pending key or a detached record.
            Throwable preparationError = error;
            try {
                rollbackReleasePreparation(
                        isolationKey, record, removedProviders, detached.retainedDeleter(), completion);
            } catch (RuntimeException | Error rollbackError) {
                preparationError = rollbackError;
            }
            return ReleasePreparation.failed(preparationError, completion);
        }
    }

    private GatewayResponse finishReleaseResponse(ReleaseSettlement settlement, Throwable error) {
        Throwable finishError = null;
        try {
            finishRelease(settlement, error);
        } catch (RuntimeException | Error throwable) {
            finishError = throwable;
        } finally {
            // The pending barrier and the caller-visible outcome are completed outside the
            // store lock, so continuations cannot run while the lock is held.
            settlement.completion().complete(null);
        }
        Throwable outcome = error != null ? error : finishError;
        if (outcome != null) {
            return errorResponse(rootCauseMessage(outcome), Boolean.FALSE);
        }
        return successResponse(Boolean.TRUE);
    }

    // Called while holding store, together with provider detachment and release registration.
    private Optional<DetachedRelease> detachRecordForRelease(String isolationKey) {
        if (pendingReleases.containsKey(isolationKey)) {
            return Optional.empty();
        }
        Optional<SandboxRecord> removed = store.hdel(isolationKey);
        if (removed.isEmpty()) {
            // The record is already gone (manual deletion, successful TTL, or a completed
            // release). A capability bound to that record can never act on a new generation and
            // must not stay in the private table.
            retainedDeleters.remove(isolationKey);
            return Optional.empty();
        }
        RecordDeleter retained = takeRetainedDeleter(isolationKey, removed.get());
        return Optional.of(new DetachedRelease(removed.get(), retained));
    }

    private void finishRelease(ReleaseSettlement settlement, Throwable error) {
        synchronized (store) {
            String isolationKey = settlement.isolationKey();
            CompletableFuture<Void> expectedPending = settlement.completion();
            if (pendingReleases.get(isolationKey) != expectedPending) {
                // A newer owner replaced this release; this claim must not settle or clear it.
                return;
            }
            try {
                SandboxRecord record = settlement.record();
                if (error == null && "pause".equals(settlement.onStop())) {
                    record.setStatus(SandboxStatus.PAUSED);
                    record.setLastUsedTs(currentEpochSeconds());
                }
                boolean shouldRestoreRecord = (error != null || "pause".equals(settlement.onStop()))
                        && store.get(isolationKey).isEmpty();
                if (shouldRestoreRecord) {
                    store.set(isolationKey, record);
                    if (error != null) {
                        settlement.removedProviders().forEach(providerCache::putIfAbsent);
                    }
                    // Only restoring the original record makes its physical deletion capability
                    // valid again. A pause keeps it so delete/TTL can still reach the physical
                    // sandbox without putting an executable provider back into the cache.
                    RecordDeleter deleter = settlement.deleter();
                    if (deleter != null && deleter.matches(isolationKey, record)) {
                        retainedDeleters.put(isolationKey, deleter);
                    }
                }
            } finally {
                // Owner-scoped cleanup is unconditional: a failed restore must not leave a
                // completed/lost pending barrier or a stale release epoch behind.
                pendingReleases.remove(isolationKey, expectedPending);
                clearManagedDeletionTarget(isolationKey, expectedPending);
                if (!activeOperations.containsKey(isolationKey)) {
                    // No in-flight work captured this release; nothing can still compare the epoch.
                    releaseEpochs.remove(isolationKey);
                }
            }
        }
    }

    /**
     * Rolls back a release whose provider capability resolution failed after the record and the
     * pending barrier were already installed. Restoration and owner-scoped pending cleanup are
     * performed under the store lock; the caller completes the barrier outside the lock.
     *
     * @param isolationKey isolation scope whose release preparation is rolled back
     * @param record detached record to restore, or {@code null} when extraction failed
     * @param removedProviders detached provider entries to restore
     * @param retainedDeleter retained physical deletion capability to restore
     * @param expectedPending pending barrier owned by this release attempt
     */
    private void rollbackReleasePreparation(String isolationKey, SandboxRecord record,
            Map<ProviderCacheKey, Object> removedProviders, RecordDeleter retainedDeleter,
            CompletableFuture<Void> expectedPending) {
        synchronized (store) {
            try {
                if (record != null && store.get(isolationKey).isEmpty()) {
                    store.set(isolationKey, record);
                    removedProviders.forEach(providerCache::putIfAbsent);
                    if (retainedDeleter != null && retainedDeleter.matches(isolationKey, record)) {
                        retainedDeleters.put(isolationKey, retainedDeleter);
                    }
                }
            } finally {
                pendingReleases.remove(isolationKey, expectedPending);
                clearManagedDeletionTarget(isolationKey, expectedPending);
                if (!activeOperations.containsKey(isolationKey)) {
                    releaseEpochs.remove(isolationKey);
                }
            }
        }
    }

    private CompletableFuture<Void> releaseRecord(String isolationKey, SandboxRecord record, String onStop,
            Optional<SandboxLifecycleProvider> provider, RecordDeleter deleter) {
        if ("keep".equals(onStop)) {
            return CompletableFuture.completedFuture(null);
        }
        if ("pause".equals(onStop)) {
            return pauseSandbox(record);
        }
        String sandboxId = record.getSandboxId();
        boolean hasSandboxId = sandboxId != null && !sandboxId.isBlank();
        if (!hasSandboxId) {
            if ("pre_deploy".equals(record.getLauncherType())) {
                // A pre-deploy placeholder has no known physical resource. Removing it is a local
                // operation and must not pretend that a DELETE was sent.
                return CompletableFuture.completedFuture(null);
            }
            // Every other launcher keeps the baseline contract: an empty id is still handed to
            // the launcher's delete (which may be a no-op), instead of being silently consumed as
            // a successful local detach.
            SandboxLauncher emptyIdLauncher;
            try {
                emptyIdLauncher = SandboxRegistry.createLauncher(record.getLauncherType());
            } catch (RuntimeException | Error error) {
                return CompletableFuture.failedFuture(error);
            }
            return invokeLauncherDelete(emptyIdLauncher, sandboxId);
        }
        if (deleter != null && deleter.matches(isolationKey, record)) {
            return invokeDeleter(deleter, sandboxId);
        }
        if (provider.isPresent()) {
            return invokeProviderDelete(provider.get(), sandboxId);
        }
        SandboxLauncher launcher;
        try {
            launcher = SandboxRegistry.createLauncher(record.getLauncherType());
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
        if (launcherOverridesDelete(launcher)) {
            return invokeLauncherDelete(launcher, sandboxId);
        }
        LOGGER.warn("Cannot delete sandbox {} for isolationKey {}: no lifecycle deleter is bound to the record "
                + "and launcher {} only provides the default no-op delete; keeping the record for retry",
                sandboxId, isolationKey, record.getLauncherType());
        return CompletableFuture.failedFuture(new IllegalStateException(
                "No deletion capability for sandbox " + sandboxId + " in isolationKey " + isolationKey));
    }

    private static CompletableFuture<Void> invokeDeleter(RecordDeleter deleter, String sandboxId) {
        try {
            return deleter.delete(sandboxId);
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private static CompletableFuture<Void> invokeProviderDelete(
            SandboxLifecycleProvider provider, String sandboxId) {
        try {
            return provider.deleteSandbox(sandboxId);
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private static CompletableFuture<Void> invokeLauncherDelete(SandboxLauncher launcher, String sandboxId) {
        try {
            return launcher.delete(sandboxId);
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    public CompletableFuture<Void> pauseSandbox(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        SandboxLauncher launcher = SandboxRegistry.createLauncher(record.getLauncherType());
        return launcher.pause(sandboxId);
    }

    /**
     * Physically deletes one sandbox generation on behalf of a public caller.
     *
     * <p>The call captures the immutable {@code sandboxId}/{@code baseUrl}/{@code launcherType} on
     * entry. The provider match, the pre-eviction of every exact provider and the target claim all
     * happen in one store critical section, so a publication gate either publishes before this
     * generation was detached or observes the detached identity and rejects. Provider entries are
     * removed before the physical DELETE but restored only if that DELETE actually fails and the
     * generation is still the one this call observed.</p>
     *
     * <p>A non-empty id without an exact cached lifecycle provider is not proof that the remote
     * sandbox is already gone: only a launcher that overrides {@code delete} is allowed to fall
     * back. A default no-op launcher delete (for example a bare pre-deploy launcher) fails the
     * call instead of reporting a local success.</p>
     *
     * @param record record identifying the physical sandbox generation to delete
     * @return future completed when the physical deletion succeeds; failed when the target is
     *         busy, no deletion capability exists, or the physical deletion fails
     */
    public CompletableFuture<Void> deleteSandbox(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        String baseUrl = record.getBaseUrl();
        String launcherType = record.getLauncherType();
        if (sandboxId == null || sandboxId.isBlank()) {
            // Blank ids have no physical target to claim. Keep the baseline contract for
            // endpoint-only custom launchers: hand the original null/blank id to the launcher.
            return launcherDelete(launcherType, sandboxId);
        }
        PublicDeleteTarget target =
                new PublicDeleteTarget(canonicalBaseUrl(baseUrl).orElse(null), sandboxId);
        PublicDeletePreparation preparation = preparePublicDelete(target, sandboxId, baseUrl);
        if (preparation.busy != null) {
            return CompletableFuture.failedFuture(preparation.busy);
        }
        if (preparation.error != null) {
            return failedPublicDelete(target, preparation);
        }
        return runPublicDelete(target, sandboxId, launcherType, preparation);
    }

    private PublicDeletePreparation preparePublicDelete(
            PublicDeleteTarget target, String sandboxId, String baseUrl) {
        PublicDeletePreparation preparation = new PublicDeletePreparation();
        synchronized (store) {
            try {
                if (publicDeleteClaims.containsKey(target) || managedDeletionInFlight(target)) {
                    // A public claim or a committed managed release/TTL already owns this exact
                    // physical target. Fail busy before matching/detaching any provider and
                    // before any launcher fallback: the other settlement's outcome (and possible
                    // restore) must be observed, not raced.
                    preparation.busy = publicDeleteBusy(sandboxId, baseUrl);
                    return preparation;
                }
                Map<ProviderCacheKey, Object> matchedProviders = new LinkedHashMap<>();
                matchPublicDeleteProviders(target, sandboxId, matchedProviders);
                // Pin the generation of every affected isolation scope before the entries are
                // detached. A release that starts afterwards must either observe the lived claim
                // or become visible through the changed epoch, never through a reclaimed zero.
                pinPublicDeleteOperations(matchedProviders.keySet(), preparation.operations);
                removeMatchedProviders(matchedProviders, preparation.removedProviders);
                preparation.deleter = findLifecycleDeleter(preparation.removedProviders).orElse(null);
                preparation.claim = new PublicDeleteClaim();
                publicDeleteClaims.put(target, preparation.claim);
            } catch (RuntimeException | Error error) {
                preparation.error = error;
            }
        }
        return preparation;
    }

    private void matchPublicDeleteProviders(PublicDeleteTarget target, String sandboxId,
            Map<ProviderCacheKey, Object> matchedProviders) {
        for (Map.Entry<ProviderCacheKey, Object> entry : providerCache.entrySet()) {
            if (entry.getValue() instanceof SandboxLifecycleProvider provider
                    && Objects.equals(provider.getSandboxId(), sandboxId)
                    && Objects.equals(canonicalBaseUrl(provider.getSandboxBaseUrl()).orElse(null),
                            target.baseUrl())) {
                matchedProviders.put(entry.getKey(), entry.getValue());
            }
        }
    }

    private void pinPublicDeleteOperations(Collection<ProviderCacheKey> cacheKeys,
            Map<String, PublicDeleteOperation> operations) {
        for (ProviderCacheKey cacheKey : cacheKeys) {
            String isolationKey = cacheKey.isolationKey();
            if (operations.containsKey(isolationKey)) {
                continue;
            }
            long releaseEpoch = beginOperation(isolationKey);
            // Register the pinned operation before touching the store: if a custom store
            // throws here, the preparation-error path must still finish this key rather
            // than leak an active-operation counter.
            operations.put(isolationKey, new PublicDeleteOperation(releaseEpoch, null, null, null));
            SandboxRecord current = store.get(isolationKey).orElse(null);
            operations.put(isolationKey, new PublicDeleteOperation(
                    releaseEpoch,
                    current,
                    current == null ? null : current.getSandboxId(),
                    current == null ? null : current.getBaseUrl()));
        }
    }

    private void removeMatchedProviders(Map<ProviderCacheKey, Object> matchedProviders,
            Map<ProviderCacheKey, Object> removedProviders) {
        for (Map.Entry<ProviderCacheKey, Object> entry : matchedProviders.entrySet()) {
            if (providerCache.remove(entry.getKey(), entry.getValue())) {
                // Only entries actually removed by this operation are eligible for restore.
                removedProviders.put(entry.getKey(), entry.getValue());
            }
        }
    }

    private static Optional<SandboxLifecycleProvider> findLifecycleDeleter(
            Map<ProviderCacheKey, Object> removedProviders) {
        // The physical DELETE runs outside the lock. Every matched provider was evicted;
        // exactly one of them performs the deletion.
        return removedProviders.values().stream()
                .filter(SandboxLifecycleProvider.class::isInstance)
                .map(SandboxLifecycleProvider.class::cast)
                .findFirst();
    }

    private CompletableFuture<Void> failedPublicDelete(
            PublicDeleteTarget target, PublicDeletePreparation preparation) {
        PublicDeleteClaim failedClaim = preparation.claim;
        Throwable cleanupError = restoreAfterPreparationFailure(
                target, failedClaim, preparation.removedProviders, preparation.operations);
        if (failedClaim != null) {
            synchronized (store) {
                publicDeleteClaims.remove(target, failedClaim);
            }
        }
        finishPublicDeleteOperations(preparation.operations.keySet());
        return CompletableFuture.failedFuture(
                cleanupError == null ? preparation.error : cleanupError);
    }

    private CompletableFuture<Void> runPublicDelete(PublicDeleteTarget target, String sandboxId,
            String launcherType, PublicDeletePreparation preparation) {
        SandboxLifecycleProvider deleter = preparation.deleter;
        CompletableFuture<Void> deletion;
        try {
            deletion = deleter != null
                    ? invokeProviderDelete(deleter, sandboxId)
                    : launcherDeleteIfCapable(launcherType, sandboxId);
        } catch (RuntimeException | Error error) {
            deletion = CompletableFuture.failedFuture(error);
        }
        PublicDeleteClaim ownedClaim = preparation.claim;
        // The cleanup stage is internal: cancelling the caller-visible copy must not suppress the
        // provider restore or the claim/active-operation cleanup of a DELETE that is still on the
        // wire.
        CompletableFuture<Void> tracked = deletion.handle((unused, error) -> {
            settlePublicDelete(target, ownedClaim, preparation.removedProviders,
                    preparation.operations, error);
            return null;
        });
        return tracked.copy();
    }

    private void settlePublicDelete(PublicDeleteTarget target, PublicDeleteClaim claim,
            Map<ProviderCacheKey, Object> removedProviders,
            Map<String, PublicDeleteOperation> operations, Throwable error) {
        Throwable cleanupError = null;
        try {
            if (error != null) {
                restorePublicDeleteProviders(target, claim, removedProviders, operations);
            }
        } catch (RuntimeException | Error failure) {
            cleanupError = failure;
        } finally {
            synchronized (store) {
                publicDeleteClaims.remove(target, claim);
            }
            finishPublicDeleteOperations(operations.keySet());
        }
        Throwable outcome = error != null ? unwrapCompletion(error) : cleanupError;
        if (outcome != null) {
            throw new CompletionException(outcome);
        }
    }

    private static CompletableFuture<Void> launcherDelete(String launcherType, String sandboxId) {
        SandboxLauncher launcher;
        try {
            launcher = SandboxRegistry.createLauncher(launcherType);
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
        return invokeLauncherDelete(launcher, sandboxId);
    }

    /**
     * Fallback for a non-empty id without an exact cached lifecycle provider. Only a launcher
     * that really implements {@code delete} may run; the base-class no-op is not evidence that the
     * remote sandbox is absent.
     *
     * @param launcherType configured launcher type used to instantiate the fallback launcher
     * @param sandboxId physical sandbox id to delete
     * @return future completed when the launcher deletion settles; failed when the launcher cannot
     *         delete by id or the deletion fails
     */
    private static CompletableFuture<Void> launcherDeleteIfCapable(String launcherType, String sandboxId) {
        SandboxLauncher launcher;
        try {
            launcher = SandboxRegistry.createLauncher(launcherType);
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
        if (!launcherOverridesDelete(launcher)) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "No deletion capability for sandbox " + sandboxId + ": launcher " + launcherType
                            + " only provides the default no-op delete"));
        }
        return invokeLauncherDelete(launcher, sandboxId);
    }

    public CompletableFuture<SandboxEndpoint> getEndpoint(
            SandboxGatewayConfig config,
            String isolationKey) {
        SandboxLauncherConfig launcherConfig = Objects.requireNonNull(config.getLauncherConfig(), "launcherConfig");
        String launcherType = launcherConfig.getLauncherType();
        String key = isolationKey;
        double now = currentEpochSeconds();

        SandboxRecord record;
        long operationEpoch = 0L;
        synchronized (store) {
            CompletableFuture<Void> pendingRelease = pendingReleases.get(isolationKey);
            if (pendingRelease != null) {
                return pendingRelease.thenCompose(unused -> getEndpoint(config, isolationKey));
            }
            Optional<SandboxRecord> cachedRecord = store.get(key);
            // Snapshot the mutable record inside the lock and fix the branch here: another thread
            // must not be able to flip status between deciding to track this operation and
            // returning early (which would leak the operation counter).
            record = cachedRecord.map(SandboxGateway::copyRecord).orElse(null);
            if (record != null && record.getStatus() == SandboxStatus.RUNNING) {
                cachedRecord.ifPresent(current -> {
                    current.setLastUsedTs(now);
                    store.set(key, current);
                });
            } else {
                if (record != null) {
                    // The status/resume path completes asynchronously. Track it so a release that
                    // starts meanwhile is visible through the epoch and the release bookkeeping can
                    // be reclaimed when this operation finishes.
                    operationEpoch = beginOperation(key);
                }
            }
        }
        if (record != null && record.getStatus() == SandboxStatus.RUNNING) {
            return CompletableFuture.completedFuture(
                    new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()));
        }
        if (record == null) {
            return createNewSandbox(key, now, config)
                    .thenApply(launched -> new SandboxEndpoint(launched.baseUrl(), launched.sandboxId()));
        }
        return resolveStoredEndpoint(
                key, record, new LauncherSnapshot(config, launcherType), operationEpoch, now);
    }

    private CompletableFuture<SandboxEndpoint> resolveStoredEndpoint(String key, SandboxRecord record,
            LauncherSnapshot launcher, long capturedEpoch, double now) {
        CompletableFuture<SandboxEndpoint> resolution;
        try {
            SandboxLauncher sandboxLauncher = SandboxRegistry.createLauncher(launcher.launcherType());
            resolution = sandboxLauncher.checkStatus(record.getSandboxId()).thenCompose(realStatus -> {
                if (realStatus == SandboxStatus.RUNNING) {
                    if (updateRecordIfCurrent(key, record, capturedEpoch, now)) {
                        return CompletableFuture.completedFuture(
                                new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()));
                    }
                    return resolveEndpointAfterInvalidation(key, launcher.config());
                }
                if (realStatus == SandboxStatus.PAUSED) {
                    return sandboxLauncher.resume(record.getSandboxId()).thenCompose(unused -> {
                        if (updateRecordIfCurrent(key, record, capturedEpoch, now)) {
                            return CompletableFuture.completedFuture(
                                    new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()));
                        }
                        return resolveEndpointAfterInvalidation(key, launcher.config());
                    });
                }
                // Remove only the record this operation observed. A release may have replaced it
                // while checkStatus was in flight; in that case never delete/create over the new
                // generation, just resolve again after the release settles.
                if (!detachRecordIfCurrent(key, record, capturedEpoch)) {
                    return resolveEndpointAfterInvalidation(key, launcher.config());
                }
                return createNewSandbox(key, now, launcher.config())
                        .thenApply(launched -> new SandboxEndpoint(launched.baseUrl(), launched.sandboxId()));
            });
        } catch (RuntimeException | Error error) {
            finishOperation(key);
            throw error;
        }
        // Keep the cleanup stage internal: if the caller cancels/timeouts the returned dependent,
        // the whenComplete stage still observes the real completion and reclaims the counter.
        return resolution.whenComplete((endpoint, error) -> finishOperation(key)).copy();
    }

    /**
     * Updates status/last-used only while the observed snapshot is still the current generation.
     *
     * @param key isolation scope that owns the record
     * @param snapshot record generation observed by the caller
     * @param releaseEpoch release epoch captured before the asynchronous status check
     * @param now timestamp to store as the last-used value
     * @return {@code true} when the current record was updated; {@code false} when a release or a
     *         replacement won the race
     */
    private boolean updateRecordIfCurrent(String key, SandboxRecord snapshot, long releaseEpoch, double now) {
        synchronized (store) {
            if (pendingReleases.containsKey(key) || currentReleaseEpoch(key) != releaseEpoch) {
                return false;
            }
            Optional<SandboxRecord> current = store.get(key);
            if (current.isEmpty() || !isSamePhysicalRecord(current.get(), snapshot)) {
                return false;
            }
            current.get().setStatus(SandboxStatus.RUNNING);
            current.get().setLastUsedTs(now);
            store.set(key, current.get());
            return true;
        }
    }

    /**
     * Physically-id-conditioned detach of the record this operation observed. A stale async status
     * result must not remove a newer record that replaced it.
     *
     * @param key isolation scope that owns the record
     * @param snapshot record generation observed by the caller
     * @param releaseEpoch release epoch captured before the asynchronous status check
     * @return {@code true} when the observed generation was detached; {@code false} when a release
     *         or a replacement won the race
     */
    private boolean detachRecordIfCurrent(String key, SandboxRecord snapshot, long releaseEpoch) {
        synchronized (store) {
            if (pendingReleases.containsKey(key) || currentReleaseEpoch(key) != releaseEpoch) {
                return false;
            }
            Optional<SandboxRecord> current = store.get(key);
            if (current.isEmpty() || !isSamePhysicalRecord(current.get(), snapshot)) {
                return false;
            }
            store.hdel(key);
            // The record this capability was bound to is gone. A new generation must not be able
            // to reach the old physical sandbox through it.
            retainedDeleters.remove(key);
            return true;
        }
    }

    private static SandboxRecord copyRecord(SandboxRecord source) {
        return new SandboxRecord(
                source.getSandboxId(),
                source.getBaseUrl(),
                source.getStatus(),
                source.getLauncherType(),
                source.getSandboxType(),
                source.getContainerConfigHash(),
                source.getCreatedTs(),
                source.getLastUsedTs(),
                source.getMetadata());
    }

    /**
     * Identity or physical-id match. Stores may return deserialized copies, so a strict reference
     * comparison would be too conservative; the physical id is the generation marker. Records
     * without a physical id (pre-deployment launch) only match the same instance.
     *
     * @param current record currently stored for the isolation scope
     * @param observed record generation captured by the caller
     * @return {@code true} when both represent the same physical generation
     */
    private static boolean isSamePhysicalRecord(SandboxRecord current, SandboxRecord observed) {
        if (current == observed) {
            return true;
        }
        String observedId = observed.getSandboxId();
        if (observedId == null || observedId.isBlank()) {
            // Pre-deployment records may not have a physical id yet. Use the immutable creation
            // stamp plus endpoint/launcher identity instead of a reference-only match, otherwise
            // an async status branch would never detach its own snapshot.
            return Double.compare(current.getCreatedTs(), observed.getCreatedTs()) == 0
                    && Objects.equals(current.getBaseUrl(), observed.getBaseUrl())
                    && Objects.equals(current.getLauncherType(), observed.getLauncherType());
        }
        return Objects.equals(current.getSandboxId(), observedId)
                && Objects.equals(current.getBaseUrl(), observed.getBaseUrl());
    }

    private CompletableFuture<SandboxEndpoint> resolveEndpointAfterInvalidation(
            String key, SandboxGatewayConfig config) {
        CompletableFuture<Void> pendingRelease;
        synchronized (store) {
            pendingRelease = pendingReleases.get(key);
        }
        CompletableFuture<Void> barrier = pendingRelease == null
                ? CompletableFuture.completedFuture(null)
                : pendingRelease;
        return barrier.thenCompose(unused -> getEndpoint(config, key));
    }

    CompletableFuture<LaunchedSandbox> createNewSandbox(String key, double now, SandboxGatewayConfig config) {
        SandboxLauncherConfig launcherConfig = Objects.requireNonNull(config.getLauncherConfig(), "launcherConfig");
        return createNewSandbox(key, now, config, launcherConfig);
    }

    private CompletableFuture<LaunchedSandbox> createNewSandbox(String key, double now,
            SandboxGatewayConfig config, SandboxLauncherConfig launcherConfig) {
        CompletableFuture<Void> pendingRelease;
        long releaseEpoch;
        synchronized (store) {
            pendingRelease = pendingReleases.get(key);
            releaseEpoch = pendingRelease == null ? beginOperation(key) : 0L;
        }
        if (pendingRelease != null) {
            // A release is detaching this key. Launching now would create under the pre-release
            // generation, so wait and resolve a fresh endpoint afterwards.
            return resolveAfterPendingRelease(pendingRelease, key, config);
        }
        long capturedEpoch = releaseEpoch;
        CompletableFuture<LaunchedSandbox> creation;
        try {
            // The idle sweep is a best-effort hygiene pass. It must never serialize unrelated
            // create calls behind its batch settlement or propagate another key's DELETE failure.
            evictIdle(now, config).exceptionally(error -> {
                LOGGER.debug("Idle sandbox eviction triggered by create for isolationKey {} failed", key, error);
                return null;
            });
            CompletableFuture<Void> ownPending;
            boolean hasEpochChanged;
            synchronized (store) {
                // The sweep may have claimed this very key. Re-check after it returned and before
                // starting the launcher: a create that crosses its own release must wait for the
                // physical deletion and resolve a fresh endpoint instead of publishing under the
                // captured generation.
                ownPending = pendingReleases.get(key);
                hasEpochChanged = currentReleaseEpoch(key) != capturedEpoch;
            }
            if (ownPending != null || hasEpochChanged) {
                CompletableFuture<Void> barrier = ownPending == null
                        ? CompletableFuture.completedFuture(null)
                        : ownPending;
                creation = resolveAfterPendingRelease(barrier, key, config);
            } else {
                creation = launchNewSandbox(key, now, config, launcherConfig, capturedEpoch);
            }
        } catch (RuntimeException | Error error) {
            finishOperation(key);
            throw error;
        }
        return creation.whenComplete((launched, error) -> finishOperation(key)).copy();
    }

    private CompletableFuture<LaunchedSandbox> resolveAfterPendingRelease(
            CompletableFuture<Void> barrier, String key, SandboxGatewayConfig config) {
        return barrier
                .thenCompose(unused -> getEndpoint(config, key))
                .thenApply(endpoint -> new LaunchedSandbox(endpoint.baseUrl(), endpoint.sandboxId()));
    }

    private CompletableFuture<LaunchedSandbox> launchNewSandbox(String key, double now,
            SandboxGatewayConfig config, SandboxLauncherConfig launcherConfig, long capturedEpoch) {
        SandboxLauncher launcher = SandboxRegistry.createLauncher(launcherConfig.getLauncherType());
        return launcher.launch(launcherConfig, config.getTimeoutSeconds(), key).thenCompose(launched -> {
            Optional<LaunchedSandbox> adopted = publishLaunchRecord(
                    key, launched, launcherConfig, now, capturedEpoch);
            if (adopted.isPresent()) {
                return CompletableFuture.completedFuture(adopted.get());
            }
            // A release started while this create was on the wire (or another generation
            // already published). Never install the late generation: discard it when the
            // launcher/provider supports deletion, then resolve a fresh endpoint after the
            // release settles.
            return discardLaunchedSandbox(key, launched, config)
                    .thenCompose(discarded -> getEndpoint(config, key))
                    .thenApply(endpoint -> new LaunchedSandbox(endpoint.baseUrl(), endpoint.sandboxId()));
        });
    }

    /**
     * Publishes a launched sandbox unless a release crossed this create. Runs under the store
     * monitor together with release detach so the check and the write are atomic relative to
     * {@link #releaseSandbox}. A merely pre-existing record is not evidence that this launch is
     * stale: ordinary concurrent creates (for example two cold pre-deploy endpoints resolving the
     * same configured id) keep the baseline last-wins behavior and must never delete each other.
     * Only a pending release or a changed release epoch marks the launch as crossing a release.
     *
     * @param key isolation scope that owns the launched sandbox
     * @param launched result reported by the launcher for this create
     * @param launcherConfig launcher configuration used for this create
     * @param now timestamp to store as the last-used value
     * @param releaseEpoch release epoch captured before the launcher was invoked
     * @return the record generation to use for this launch, or empty when a release crossed the
     *         create and the late generation must be discarded
     */
    private Optional<LaunchedSandbox> publishLaunchRecord(String key, LaunchedSandbox launched,
            SandboxLauncherConfig launcherConfig, double now, long releaseEpoch) {
        synchronized (store) {
            if (pendingReleases.containsKey(key) || currentReleaseEpoch(key) != releaseEpoch) {
                return Optional.empty();
            }
            SandboxRecord current = store.get(key).orElse(null);
            String launchedId = launched.sandboxId();
            Object authoritative = current == null
                    ? null
                    : current.getMetadata().get(PROVIDER_PUBLISHED_ID_METADATA);
            if (current != null
                    && "pre_deploy".equals(launcherConfig.getLauncherType())
                    && authoritative != null
                    && !String.valueOf(authoritative).isBlank()) {
                // A pre-deployment launcher only resolves configuration; it does not create the
                // physical sandbox. Once a provider authoritatively published B for this record,
                // any late pre-deploy result (null, empty, or a stale non-empty pin A) must adopt
                // the current authoritative endpoint instead of overwriting B. The stale pin is
                // not evidence that this call created A, so it is never physically deleted here.
                return Optional.of(new LaunchedSandbox(current.getBaseUrl(), String.valueOf(authoritative)));
            }
            if ((launchedId == null || launchedId.isBlank())
                    && current != null
                    && current.getSandboxId() != null
                    && !current.getSandboxId().isBlank()) {
                // A pre-deploy launcher may return a base URL without an id while another request
                // already published a real provider sandbox (B) for this key. Never overwrite the
                // published record/metadata with a null placeholder; adopt the current endpoint.
                return Optional.of(new LaunchedSandbox(current.getBaseUrl(), current.getSandboxId()));
            }
            SandboxRecord record = new SandboxRecord(
                    launched.sandboxId(),
                    launched.baseUrl(),
                    SandboxStatus.RUNNING,
                    launcherConfig.getLauncherType(),
                    launcherConfig.getSandboxType(),
                    computeContainerConfigHash(launcherConfig));
            record.setLastUsedTs(now);
            store.set(key, record);
            // A new generation replaces the record the retained capability was bound to. Drop the
            // old capability now rather than leaving it accessible to this key.
            RecordDeleter retained = retainedDeleters.get(key);
            if (retained != null && !retained.matches(key, record)) {
                retainedDeleters.remove(key);
            }
            return Optional.ofNullable(launched);
        }
    }

    /**
     * Best-effort physical cleanup for a sandbox whose record must not be published because a
     * release crossed its launch. Uses, in order, an already cached lifecycle provider, a launcher
     * that overrides {@link SandboxLauncher#delete}, or a lifecycle provider constructed for the
     * configured sandbox type (for example JiuwenBox behind {@link PreDeploymentLauncher}). When no
     * capability exists the sandbox is logged as leaked rather than silently pretending success.
     * Cleanup failures never resurrect the discarded generation: the caller still retries and a
     * later release of the new generation owns its physical deletion.
     *
     * @param key isolation scope whose late generation must be discarded
     * @param launched late launch result that was not published
     * @param config configuration used to resolve a deletion capability
     * @return future completed when the best-effort physical cleanup settles
     */
    private CompletableFuture<Void> discardLaunchedSandbox(String key, LaunchedSandbox launched,
            SandboxGatewayConfig config) {
        String sandboxId = launched == null ? null : launched.sandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        SandboxLauncherConfig launcherConfig = config.getLauncherConfig();
        if ("pre_deploy".equals(launcherConfig.getLauncherType())) {
            // PreDeploymentLauncher only resolves an endpoint; it does not create the physical
            // sandbox, so a late "create" here is just a pin/history id that must never be
            // physically deleted by late-create cleanup (especially for pause/keep releases).
            // The caller still waits for the release and resolves a legitimate endpoint.
            return CompletableFuture.completedFuture(null);
        }
        Optional<SandboxLifecycleProvider> cachedProvider = findLifecycleProvider(sandboxId, launched.baseUrl());
        if (cachedProvider.isPresent()) {
            return deleteDiscardedSandbox(key, sandboxId, cachedProvider.get()::deleteSandbox);
        }
        String launcherType = launcherConfig.getLauncherType();
        SandboxLauncher launcher;
        try {
            launcher = SandboxRegistry.createLauncher(launcherType);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException
                | InaccessibleObjectException exception) {
            LOGGER.warn("Cannot delete discarded sandbox {} for isolationKey {}: launcher {} is unavailable; "
                    + "the physical sandbox may be leaked", sandboxId, key, launcherType, exception);
            return CompletableFuture.completedFuture(null);
        }
        if (launcherOverridesDelete(launcher)) {
            return deleteDiscardedSandbox(key, sandboxId, launcher::delete);
        }
        Optional<SandboxLifecycleProvider> provider = createDiscardLifecycleProvider(key, launched, config);
        if (provider.isPresent()) {
            return deleteDiscardedSandbox(key, sandboxId, provider.get()::deleteSandbox);
        }
        LOGGER.warn("Discarding sandbox {} (isolationKey={}) created concurrently with a release; launcher {} "
                + "does not delete by id and sandbox type {} has no lifecycle provider, so the physical "
                + "sandbox may be leaked", sandboxId, key, launcherType, launcherConfig.getSandboxType());
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Void> deleteDiscardedSandbox(
            String key, String sandboxId, SandboxDeleter deleter) {
        CompletableFuture<Void> deletion;
        try {
            deletion = deleter.delete(sandboxId);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException
                | CompletionException | UnsupportedOperationException exception) {
            deletion = CompletableFuture.failedFuture(exception);
        }
        return deletion.handle((unused, error) -> {
            if (error != null) {
                LOGGER.warn("Failed to delete discarded sandbox {} for isolationKey {}; "
                        + "the physical sandbox may be leaked", sandboxId, key, error);
            }
            return null;
        });
    }

    private Optional<SandboxLifecycleProvider> createDiscardLifecycleProvider(
            String key, LaunchedSandbox launched, SandboxGatewayConfig config) {
        String sandboxType = config.getLauncherConfig().getSandboxType();
        if (sandboxType == null || sandboxType.isBlank()) {
            return Optional.empty();
        }
        for (String opType : List.of("shell", "fs", "code")) {
            Class<?> providerClass = SandboxRegistry.getProviderCls(sandboxType, opType);
            if (providerClass == null || !SandboxLifecycleProvider.class.isAssignableFrom(providerClass)) {
                continue;
            }
            try {
                AtomicReference<Object> providerRef = new AtomicReference<>();
                Object provider = SandboxRegistry.createProvider(
                        sandboxType,
                        opType,
                        new SandboxEndpoint(launched.baseUrl(), launched.sandboxId()),
                        providerConfig(config, key, new ProviderCacheKey(key, "discard"), providerRef));
                providerRef.set(provider);
                if (provider instanceof SandboxLifecycleProvider lifecycleProvider) {
                    return Optional.of(lifecycleProvider);
                }
            } catch (UnsupportedOperationException | IllegalStateException | SecurityException
                    | InaccessibleObjectException exception) {
                LOGGER.warn("Failed to construct a lifecycle provider to discard sandbox {} for isolationKey {}",
                        launched.sandboxId(), key, exception);
            }
        }
        return Optional.empty();
    }

    private static boolean launcherOverridesDelete(SandboxLauncher launcher) {
        try {
            return launcher.getClass().getMethod("delete", String.class).getDeclaringClass() != SandboxLauncher.class;
        } catch (NoSuchMethodException exception) {
            return false;
        }
    }

    /**
     * Marks one release-sensitive operation active and returns the epoch it must validate.
     *
     * @param key isolation scope that owns the operation
     * @return release epoch captured when the operation became active
     */
    private long beginOperation(String key) {
        synchronized (store) {
            activeOperations.merge(key, 1, Integer::sum);
            return releaseEpochs.getOrDefault(key, 0L);
        }
    }

    /**
     * Ends one release-sensitive operation. When the last operation finishes and no release is
     * pending, the per-key epoch is dropped so the bookkeeping does not grow with released task
     * scopes that never create again.
     *
     * @param key isolation scope whose operation finished
     */
    private void finishOperation(String key) {
        synchronized (store) {
            Integer remaining = activeOperations.get(key);
            if (remaining == null || remaining <= 1) {
                activeOperations.remove(key);
                if (!pendingReleases.containsKey(key)) {
                    releaseEpochs.remove(key);
                }
            } else {
                activeOperations.put(key, remaining - 1);
            }
        }
    }

    private long currentReleaseEpoch(String key) {
        synchronized (store) {
            return releaseEpochs.getOrDefault(key, 0L);
        }
    }

    CompletableFuture<Void> evictIdle(double now, SandboxGatewayConfig config) {
        Integer idleTtl = config.getLauncherConfig().getIdleTtlSeconds();
        if (idleTtl == null) {
            return CompletableFuture.completedFuture(null);
        }
        List<AcceptedEvictionSlot> slots = new ArrayList<>();
        List<CompletableFuture<Void>> claimResults = new ArrayList<>();
        List<EvictionClaim> rolledBackClaims = new ArrayList<>();
        Throwable batchFailure;
        try {
            batchFailure = evictExpiredSandboxes(now, idleTtl, slots, claimResults, rolledBackClaims);
        } finally {
            // Accepted workers must always receive their handoff, even when the commit step or a
            // store failure aborts the sweep before it returns normally.
            completeEvictionHandoffs(slots, rolledBackClaims);
        }
        return evictionBatchResult(claimResults, batchFailure);
    }

    private Throwable evictExpiredSandboxes(double now, int idleTtl, List<AcceptedEvictionSlot> slots,
            List<CompletableFuture<Void>> claimResults, List<EvictionClaim> rolledBackClaims) {
        AtomicReference<Throwable> batchFailure = new AtomicReference<>();
        synchronized (store) {
            try {
                store.evictExpired(idleTtl, now, key -> acceptEviction(
                        key, now, idleTtl, slots, claimResults));
            } catch (RuntimeException | Error error) {
                batchFailure.set(error);
            } finally {
                // Commit under the same store critical section that removed the records: the
                // predicate only proves a candidate was eligible, the removal is the commit point.
                commitAcceptedEvictions(slots, rolledBackClaims, batchFailure);
            }
        }
        return batchFailure.get();
    }

    private void commitAcceptedEvictions(List<AcceptedEvictionSlot> slots,
            List<EvictionClaim> rolledBackClaims, AtomicReference<Throwable> batchFailure) {
        for (AcceptedEvictionSlot slot : slots) {
            EvictionClaim claim = slot.claim;
            if (claim == null) {
                continue;
            }
            boolean isRemoved;
            try {
                isRemoved = evictionRecordWasRemoved(claim);
            } catch (RuntimeException | Error error) {
                batchFailure.compareAndSet(null, error);
                isRemoved = false;
            }
            if (isRemoved) {
                // A committed removal invalidates every operation that captured the previous
                // epoch; an uncommitted one must never do so.
                releaseEpochs.merge(claim.isolationKey(), 1L, Long::sum);
                // The claim is committed to a physical deletion. Register its exact target
                // before the worker can run so a public DELETE via any other isolation scope
                // sees the managed deletion first.
                registerManagedDeletionTarget(
                        claim.isolationKey(), claim.record(), claim.completion());
                continue;
            }
            try {
                rollbackUncommittedEviction(claim);
            } catch (RuntimeException | Error error) {
                batchFailure.compareAndSet(null, error);
            }
            rolledBackClaims.add(claim);
            slot.claim = null;
        }
    }

    private void completeEvictionHandoffs(
            List<AcceptedEvictionSlot> slots, List<EvictionClaim> rolledBackClaims) {
        // Handoffs are completed outside the store lock: a real claim for a committed removal,
        // an empty one for a rolled-back claim. Only after the worker received the empty handoff
        // may the key's pending waiters be notified.
        for (AcceptedEvictionSlot slot : slots) {
            slot.handoff.complete(slot.claim);
        }
        for (EvictionClaim claim : rolledBackClaims) {
            claim.completion().complete(null);
        }
    }

    private static CompletableFuture<Void> evictionBatchResult(
            List<CompletableFuture<Void>> claimResults, Throwable batchFailure) {
        AtomicReference<Throwable> failure = new AtomicReference<>(batchFailure);
        if (!claimResults.isEmpty()) {
            CompletableFuture<?>[] settled = claimResults.stream()
                    .map(result -> result.handle((unused, error) -> {
                        if (error != null) {
                            failure.compareAndSet(null, unwrapCompletion(error));
                        }
                        return null;
                    }))
                    .toArray(CompletableFuture[]::new);
            return CompletableFuture.allOf(settled).thenCompose(unused -> failure.get() == null
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.failedFuture(failure.get()));
        }
        return batchFailure == null
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.failedFuture(batchFailure);
    }

    /**
     * The store's predicate only marks a key eligible; the removal itself is the commit point.
     * Verifies under the store lock that the exact claimed generation is gone before a real
     * physical DELETE is handed to a worker.
     *
     * @param claim eviction claim whose store removal must be verified
     * @return {@code true} when the claimed generation is no longer the stored record
     */
    private boolean evictionRecordWasRemoved(EvictionClaim claim) {
        synchronized (store) {
            Optional<SandboxRecord> current = store.get(claim.isolationKey());
            return current.isEmpty() || !isSamePhysicalRecord(current.get(), claim.record());
        }
    }

    /**
     * Rolls a claim the store did not actually remove: restores the detached provider and the
     * retained capability owned by this claim, and clears the owner-scoped pending barrier. The
     * release epoch is deliberately left unchanged because no release was committed; operations
     * that captured the current epoch must keep validating against the same generation. Pending
     * waiters are notified by the caller after the worker received its empty handoff.
     *
     * @param claim eviction claim the store did not actually remove
     */
    private void rollbackUncommittedEviction(EvictionClaim claim) {
        try {
            claim.removedProviders().forEach(providerCache::putIfAbsent);
            RecordDeleter retained = claim.retainedDeleter();
            if (retained != null && retained.matches(claim.isolationKey(), claim.record())) {
                retainedDeleters.putIfAbsent(claim.isolationKey(), retained);
            }
        } finally {
            pendingReleases.remove(claim.isolationKey(), claim.completion());
        }
    }

    /**
     * Accepts one eviction execution slot, then claims the record under the same store lock.
     * The slot is acquired first: when the worker pool is saturated or closed, the key is left
     * untouched for a later sweep and no pending release is registered.
     *
     * @param key isolation scope offered by the store's expiry predicate
     * @param now timestamp of this sweep
     * @param idleTtl idle timeout in seconds applied to the candidate
     * @param slots execution slots accepted by this sweep
     * @param claimResults per-claim futures that settle with the batch
     * @return {@code true} when a worker owns this key's settlement
     */
    private boolean acceptEviction(String key, double now, int idleTtl,
            List<AcceptedEvictionSlot> slots, List<CompletableFuture<Void>> claimResults) {
        if (pendingReleases.containsKey(key)) {
            // An explicit release or another sweep already owns this key.
            return false;
        }
        Optional<SandboxRecord> candidate = store.get(key);
        if (candidate.isPresent() && publicDeleteInFlight(candidate.get())) {
            // Do not consume an eviction worker slot for a target whose public DELETE already owns
            // the physical deletion; other expired keys must remain eligible in this sweep.
            return false;
        }
        AcceptedEvictionSlot slot = new AcceptedEvictionSlot();
        try {
            evictionWorkers.execute(() -> runEvictionWorker(slot));
        } catch (RejectedExecutionException exception) {
            return false;
        }
        slots.add(slot);
        Optional<SandboxRecord> current = store.get(key);
        if (current.isEmpty()
                || now - current.get().getLastUsedTs() <= idleTtl
                || pendingReleases.containsKey(key)) {
            return false;
        }
        SandboxRecord record = current.get();
        if (publicDeleteInFlight(record)) {
            // A public DELETE owns the physical deletion of this generation. Settling it locally
            // now would either duplicate the DELETE or report a false success while the real
            // delete is unresolved; leave the record for the next sweep.
            return false;
        }
        Map<ProviderCacheKey, Object> removedProviders = detachProviderCache(key);
        RecordDeleter retained = takeRetainedDeleter(key, record);
        Optional<SandboxLifecycleProvider> provider;
        RecordDeleter deleter;
        EvictionClaim claim;
        try {
            provider = findLifecycleProviderForRelease(removedProviders.values(), record);
            deleter = effectiveDeleter(key, record, retained, provider).orElse(null);
            claim = new EvictionClaim(key, record, removedProviders, provider, deleter, retained,
                    new CompletableFuture<>());
        } catch (RuntimeException | Error error) {
            removedProviders.forEach(providerCache::putIfAbsent);
            if (retained != null) {
                retainedDeleters.putIfAbsent(key, retained);
            }
            throw error;
        }
        // The release epoch is advanced only once the store actually removed the record, in
        // evictIdle's commit step. The predicate can still be followed by a store failure that
        // leaves the record owned by this key; advancing here would make active operations treat
        // their legitimate generation as stale.
        pendingReleases.put(key, claim.completion());
        slot.claim = claim;
        claimResults.add(slot.result);
        return true;
    }

    private void runEvictionWorker(AcceptedEvictionSlot slot) {
        boolean hasInterrupted = false;
        EvictionClaim claim;
        while (true) {
            try {
                claim = slot.handoff.get();
                break;
            } catch (InterruptedException exception) {
                // Keep waiting: an accepted slot must never be dropped just because the worker
                // pool was shut down or interrupted. The flag is restored only after settlement
                // so the physical DELETE itself never observes the consumed interrupt.
                hasInterrupted = true;
            } catch (ExecutionException | CancellationException exception) {
                claim = null;
                break;
            }
        }
        try {
            if (claim == null) {
                slot.result.complete(null);
                return;
            }
            settleEvictionClaim(claim, slot.result);
        } catch (RuntimeException | Error error) {
            slot.result.completeExceptionally(error);
        } finally {
            if (hasInterrupted) {
                InterruptSignals.restoreCurrentThread();
            }
        }
    }

    /**
     * Performs the complete settlement of one committed claim on its own worker: physical DELETE,
     * claim-owner state settlement under the store lock, pending notification, then batch result.
     *
     * @param claim committed eviction claim whose physical deletion is settled
     * @param result per-claim future reported to the sweep batch
     */
    private void settleEvictionClaim(EvictionClaim claim, CompletableFuture<Void> result) {
        Throwable error = null;
        try {
            CompletableFuture<Void> deletion;
            try {
                deletion = releaseRecord(claim.isolationKey(), claim.record(), "delete",
                        claim.lifecycleProvider(), claim.deleter());
            } catch (RuntimeException | Error throwable) {
                deletion = CompletableFuture.failedFuture(throwable);
            }
            try {
                deletion.join();
            } catch (CompletionException | CancellationException exception) {
                error = unwrapCompletion(exception);
            } catch (RuntimeException exception) {
                error = exception;
            }
        } finally {
            try {
                finishRelease(ReleaseSettlement.forEviction(claim), error);
            } catch (RuntimeException | Error finishError) {
                if (error == null) {
                    error = finishError;
                }
            } finally {
                claim.completion().complete(null);
            }
            if (error == null) {
                result.complete(null);
            } else {
                result.completeExceptionally(error);
            }
        }
    }

    private static Throwable unwrapCompletion(Throwable error) {
        Throwable cursor = error;
        while ((cursor instanceof CompletionException || cursor instanceof ExecutionException)
                && cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor;
    }

    private static final class AcceptedEvictionSlot {
        private final CompletableFuture<EvictionClaim> handoff = new CompletableFuture<>();
        private final CompletableFuture<Void> result = new CompletableFuture<>();
        private EvictionClaim claim;
    }

    private record EvictionClaim(String isolationKey, SandboxRecord record,
            Map<ProviderCacheKey, Object> removedProviders,
            Optional<SandboxLifecycleProvider> lifecycleProvider,
            RecordDeleter deleter,
            RecordDeleter retainedDeleter,
            CompletableFuture<Void> completion) {
    }

    private record DetachedRelease(SandboxRecord record, RecordDeleter retainedDeleter) {
    }

    private record ReleasePreparation(CompletableFuture<GatewayResponse> earlyResponse,
            ReleaseSettlement settlement,
            Optional<SandboxLifecycleProvider> provider,
            Throwable error,
            CompletableFuture<Void> completion) {

        static ReleasePreparation busy(SandboxRecord record) {
            return early(errorResponse(
                    publicDeleteBusy(record.getSandboxId(), record.getBaseUrl()).getMessage(),
                    Boolean.FALSE));
        }

        static ReleasePreparation notFound() {
            return early(errorResponse("Sandbox record not found", Boolean.FALSE));
        }

        static ReleasePreparation idempotent() {
            return early(successResponse(Boolean.TRUE));
        }

        static ReleasePreparation early(GatewayResponse response) {
            return new ReleasePreparation(CompletableFuture.completedFuture(response), null,
                    Optional.empty(), null, null);
        }

        static ReleasePreparation detached(ReleaseSettlement settlement,
                Optional<SandboxLifecycleProvider> provider) {
            return new ReleasePreparation(null, settlement, provider, null, null);
        }

        static ReleasePreparation failed(Throwable error, CompletableFuture<Void> completion) {
            return new ReleasePreparation(null, null, Optional.empty(), error, completion);
        }
    }

    private record ReleaseSettlement(String isolationKey, SandboxRecord record, String onStop,
            RecordDeleter deleter, Map<ProviderCacheKey, Object> removedProviders,
            CompletableFuture<Void> completion) {

        static ReleaseSettlement forEviction(EvictionClaim claim) {
            return new ReleaseSettlement(claim.isolationKey(), claim.record(), "delete",
                    claim.deleter(), claim.removedProviders(), claim.completion());
        }
    }

    private record LauncherSnapshot(SandboxGatewayConfig config, String launcherType) {
    }

    private record PublicDeleteTarget(String baseUrl, String sandboxId) {
    }

    /**
     * One physical target owned by a managed release/TTL settlement. {@code owner} is the
     * settlement's completion future and is compared by identity on removal.
     */
    private record ManagedDeletionTarget(PublicDeleteTarget target, Object owner) {
    }

    private static final class PublicDeleteClaim {
        // Marker identity only. Claims are removed by settlement, never by wall-clock expiry.
    }

    private static final class PublicDeletePreparation {
        private Throwable busy;
        private Throwable error;
        private final Map<ProviderCacheKey, Object> removedProviders = new LinkedHashMap<>();
        private final Map<String, PublicDeleteOperation> operations = new LinkedHashMap<>();
        private PublicDeleteClaim claim;
        private SandboxLifecycleProvider deleter;
    }

    /** Generation of one isolation scope captured before a public DELETE detached its providers. */
    private record PublicDeleteOperation(long releaseEpoch, SandboxRecord record,
            String recordSandboxId, String recordBaseUrl) {
    }

    private record ProviderCacheKey(String isolationKey, String opType) {
    }

    /** A physical deletion capability bound to one original record instance and its captured id. */
    private record RecordDeleter(String isolationKey, SandboxRecord sourceRecord, String physicalId,
            SandboxDeleter deleter) {

        static RecordDeleter fromProvider(String isolationKey, SandboxRecord record,
                SandboxLifecycleProvider provider) {
            return new RecordDeleter(
                    isolationKey,
                    record,
                    record.getSandboxId(),
                    provider::deleteSandbox);
        }

        boolean matches(String key, SandboxRecord record) {
            // The in-memory store keeps the original instance across pause/failure restore. A new
            // record object with identical values is a different generation and must never inherit
            // this capability. The physical id is captured separately because provider
            // publication can mutate the original record's id.
            return record != null
                    && sourceRecord == record
                    && Objects.equals(isolationKey, key)
                    && Objects.equals(physicalId, record.getSandboxId());
        }

        CompletableFuture<Void> delete(String sandboxId) {
            return deleter.delete(sandboxId);
        }
    }

    private RecordDeleter takeRetainedDeleter(String key, SandboxRecord record) {
        RecordDeleter retained = retainedDeleters.remove(key);
        if (retained != null && !retained.matches(key, record)) {
            return null;
        }
        return retained;
    }

    private Optional<RecordDeleter> effectiveDeleter(String key, SandboxRecord record,
            RecordDeleter retained, Optional<SandboxLifecycleProvider> provider) {
        if (provider.isPresent()) {
            if (record.getSandboxId() == null || record.getSandboxId().isBlank()) {
                return Optional.empty();
            }
            // The active provider owns the current lifecycle capability; any older paused
            // capability is discarded even if it happened to match the record id.
            return Optional.of(RecordDeleter.fromProvider(key, record, provider.get()));
        }
        return Optional.ofNullable(retained);
    }

    private void syncProviderSandboxId(Object provider, String isolationKey, String opType) {
        if (!(provider instanceof SandboxLifecycleProvider idProvider)) {
            return;
        }
        String sandboxId = idProvider.getSandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return;
        }
        synchronized (store) {
            // A provider detached by release (or superseded by a newer provider) must never write
            // its old physical id back into the record.
            if (pendingReleases.containsKey(isolationKey)
                    || providerCache.get(new ProviderCacheKey(isolationKey, opType)) != provider) {
                return;
            }
            reconcileRecordSandboxIdLocked(isolationKey, sandboxId);
        }
    }

    /**
     * Canonicalizes a physical-endpoint base URL the same way providers do: a {@code null} input
     * stays empty and trailing slashes are ignored, so {@code http://box} and {@code http://box/}
     * denote the same physical target. No other URL semantics are changed.
     *
     * @param baseUrl physical endpoint base URL, possibly {@code null}
     * @return the canonical URL, or empty when the input has no value
     */
    private static Optional<String> canonicalBaseUrl(String baseUrl) {
        return baseUrl == null ? Optional.empty() : Optional.of(baseUrl.replaceAll("/+$", ""));
    }

    private Optional<SandboxLifecycleProvider> findLifecycleProvider(String sandboxId, String baseUrl) {
        return findLifecycleProvider(providerCache.values(), sandboxId, baseUrl);
    }

    private Optional<SandboxLifecycleProvider> findLifecycleProvider(
            Collection<?> candidates, String sandboxId, String baseUrl) {
        String expectedBaseUrl = canonicalBaseUrl(baseUrl).orElse(null);
        return candidates.stream()
                .filter(SandboxLifecycleProvider.class::isInstance)
                .map(SandboxLifecycleProvider.class::cast)
                .filter(provider -> Objects.equals(provider.getSandboxId(), sandboxId))
                .filter(provider -> Objects.equals(
                        canonicalBaseUrl(provider.getSandboxBaseUrl()).orElse(null), expectedBaseUrl))
                .findFirst();
    }

    /**
     * Release deletion uses the authoritative record id. A detached provider may still carry an
     * older/empty local id, so exact id+backend matching can miss; fall back only within the same
     * isolation scope candidates (the given removed provider map) and only for the record's
     * backend base URL. {@link SandboxLifecycleProvider#deleteSandbox(String)} takes the explicit
     * physical id, so the local id is not needed to delete the record's B.
     *
     * @param sameScopeCandidates providers detached from the record's isolation scope
     * @param record record whose physical sandbox must be deleted
     * @return the matching lifecycle provider, or empty when no candidate owns the record's backend
     */
    private Optional<SandboxLifecycleProvider> findLifecycleProviderForRelease(
            Collection<?> sameScopeCandidates, SandboxRecord record) {
        Optional<SandboxLifecycleProvider> exact = findLifecycleProvider(
                sameScopeCandidates, record.getSandboxId(), record.getBaseUrl());
        if (exact.isPresent()) {
            return exact;
        }
        Optional<String> backendBaseUrl = canonicalBaseUrl(record.getBaseUrl());
        if (backendBaseUrl.isEmpty() || backendBaseUrl.get().isBlank()) {
            return Optional.empty();
        }
        return sameScopeCandidates.stream()
                .filter(SandboxLifecycleProvider.class::isInstance)
                .map(SandboxLifecycleProvider.class::cast)
                .filter(provider -> Objects.equals(
                        canonicalBaseUrl(provider.getSandboxBaseUrl()).orElse(null), backendBaseUrl.get()))
                .findFirst();
    }

    /**
     * Restores the exact provider entries removed by a public DELETE after its physical deletion
     * failed. Runs under the store lock so the restore is atomic with the publication gate,
     * release detach and TTL claim. An entry is restored only when its own generation and slot are
     * still untouched: no pending release, the same release epoch, the identical store record with
     * the captured id/baseUrl still RUNNING, and no newer provider occupying the cache slot. The
     * provider identity itself is checked against the claim's physical target, not the record
     * snapshot: a shell provider that still owns A must be restored even when the record has
     * already published B.
     *
     * @param target physical target owned by the failed public DELETE
     * @param claim claim that must still own the target before anything is restored
     * @param removedProviders provider entries detached by the public DELETE
     * @param operations pinned generations captured for the affected isolation scopes
     */
    private void restorePublicDeleteProviders(PublicDeleteTarget target, PublicDeleteClaim claim,
            Map<ProviderCacheKey, Object> removedProviders,
            Map<String, PublicDeleteOperation> operations) {
        synchronized (store) {
            PublicDeleteClaim currentClaim = publicDeleteClaims.get(target);
            if (currentClaim != claim) {
                // The claim must still be owned by this operation. A missing or replaced claim
                // is never evidence that the old provider generation is safe to restore.
                return;
            }
            for (Map.Entry<ProviderCacheKey, Object> entry : removedProviders.entrySet()) {
                String isolationKey = entry.getKey().isolationKey();
                PublicDeleteOperation operation = operations.get(isolationKey);
                if (operation == null || pendingReleases.containsKey(isolationKey)) {
                    continue;
                }
                if (currentReleaseEpoch(isolationKey) != operation.releaseEpoch()) {
                    continue;
                }
                SandboxRecord current = store.get(isolationKey).orElse(null);
                if (current == null
                        || current != operation.record()
                        || current.getStatus() != SandboxStatus.RUNNING
                        || !Objects.equals(current.getSandboxId(), operation.recordSandboxId())
                        || !Objects.equals(current.getBaseUrl(), operation.recordBaseUrl())) {
                    continue;
                }
                if (!(entry.getValue() instanceof SandboxLifecycleProvider provider)
                        || !Objects.equals(provider.getSandboxId(), target.sandboxId())
                        || !Objects.equals(canonicalBaseUrl(provider.getSandboxBaseUrl()).orElse(null),
                                target.baseUrl())) {
                    continue;
                }
                if (providerCache.containsKey(entry.getKey())) {
                    // A newer provider already won this slot; never displace it with the old one.
                    continue;
                }
                providerCache.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }
    }

    private Throwable restoreAfterPreparationFailure(PublicDeleteTarget target, PublicDeleteClaim claim,
            Map<ProviderCacheKey, Object> removedProviders,
            Map<String, PublicDeleteOperation> operations) {
        if (removedProviders.isEmpty() && operations.isEmpty()) {
            return null;
        }
        try {
            restorePublicDeleteProviders(target, claim, removedProviders, operations);
            return null;
        } catch (RuntimeException | Error error) {
            return error;
        }
    }

    private void finishPublicDeleteOperations(Collection<String> isolationKeys) {
        for (String isolationKey : isolationKeys) {
            finishOperation(isolationKey);
        }
    }

    private boolean publicDeleteInFlight(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return false;
        }
        PublicDeleteTarget target = new PublicDeleteTarget(
                canonicalBaseUrl(record.getBaseUrl()).orElse(null), sandboxId);
        return publicDeleteClaims.containsKey(target);
    }

    private static IllegalStateException publicDeleteBusy(String sandboxId, String baseUrl) {
        return new IllegalStateException("Sandbox " + sandboxId + " at " + baseUrl
                + " is already being deleted; retry after the in-flight public delete completes");
    }

    /**
     * Returns whether the given stop mode needs a physical DELETE. The {@code keep} and
     * {@code pause} releases are local boundaries without a physical DELETE.
     *
     * @param onStop release mode requested by the caller
     * @return {@code true} when the release must run a physical deletion
     */
    private static boolean isPhysicalRelease(String onStop) {
        return !"keep".equals(onStop) && !"pause".equals(onStop);
    }

    /**
     * Registers the physical target of one managed settlement. Runs under the store lock, before
     * the settlement's physical DELETE can start. Blank ids have no target and never register.
     *
     * @param isolationKey isolation scope that owns the settlement
     * @param record record whose physical sandbox will be deleted
     * @param owner settlement completion future used to scope the removal
     */
    private void registerManagedDeletionTarget(String isolationKey, SandboxRecord record, Object owner) {
        String sandboxId = record == null ? null : record.getSandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return;
        }
        managedDeletionTargets.put(isolationKey, new ManagedDeletionTarget(
                new PublicDeleteTarget(canonicalBaseUrl(record.getBaseUrl()).orElse(null), sandboxId), owner));
    }

    /**
     * Removes one managed target mapping only while the given settlement still owns it. An older
     * operation must never clear a newer operation's mapping for the same isolation key.
     *
     * @param isolationKey isolation scope whose mapping may be cleared
     * @param owner settlement completion future that must still own the mapping
     */
    private void clearManagedDeletionTarget(String isolationKey, Object owner) {
        ManagedDeletionTarget current = managedDeletionTargets.get(isolationKey);
        if (current != null && current.owner() == owner) {
            managedDeletionTargets.remove(isolationKey);
        }
    }

    /**
     * Checks whether any isolation key is currently settling the exact physical target.
     *
     * @param target physical target to look up
     * @return {@code true} when a managed settlement still owns the target
     */
    private boolean managedDeletionInFlight(PublicDeleteTarget target) {
        for (ManagedDeletionTarget managed : managedDeletionTargets.values()) {
            if (managed.target().equals(target)) {
                return true;
            }
        }
        return false;
    }

    private SandboxGatewayConfig providerConfig(SandboxGatewayConfig config, String isolationKey,
            ProviderCacheKey cacheKey, AtomicReference<Object> providerRef) {
        Map<String, Object> params = config.getParams() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(config.getParams());
        params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        params.put(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, (Consumer<String>) sandboxId -> {
            if (sandboxId != null && !sandboxId.isBlank()) {
                updateRecordSandboxIdIfCurrent(isolationKey, cacheKey, providerRef, sandboxId);
            }
        });
        params.put(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM,
                (SandboxLifecycleProvider.SandboxPublicationHook) (sandboxId, publishAction) ->
                        publishProviderSandbox(isolationKey, cacheKey, providerRef, sandboxId, publishAction));
        return SandboxGatewayConfig.builder()
                .isolation(config.getIsolation())
                .launcherConfig(config.getLauncherConfig())
                .timeoutSeconds(config.getTimeoutSeconds())
                .authHeaders(config.getAuthHeaders())
                .authQueryParams(config.getAuthQueryParams())
                .gatewayUrl(config.getGatewayUrl())
                .params(params)
                .build();
    }

    /**
     * Publication gate for a provider-created sandbox. Runs under the store lock so a release
     * either happens entirely before (pending set / provider detached, record removed, publication
     * rejected) or after (the new id and record are already coherent). All conditions are checked
     * before {@code publishAction} runs; in particular, a missing record is an immediate rejection
     * and must never be treated as an "update only" no-op.
     *
     * @param isolationKey isolation scope whose record receives the provider id
     * @param cacheKey cache slot the publishing provider must still occupy
     * @param providerRef provider instance that requested the publication
     * @param sandboxId physical sandbox id resolved by the provider
     * @param publishAction shared-cache publication to run only when the gate accepts
     * @return {@code true} when the record was published; {@code false} when the gate rejected it
     */
    private boolean publishProviderSandbox(String isolationKey, ProviderCacheKey cacheKey,
            AtomicReference<Object> providerRef, String sandboxId, Runnable publishAction) {
        synchronized (store) {
            SandboxRecord current = store.get(isolationKey).orElse(null);
            if (current == null) {
                // A TTL/release may have removed the placeholder between the provider's create and
                // this hook. There is no record generation left to publish into; reject before
                // running any shared-cache publication.
                return false;
            }
            if (pendingReleases.containsKey(isolationKey)
                    || providerRef.get() == null
                    || providerCache.get(cacheKey) != providerRef.get()) {
                return false;
            }
            publishAction.run();
            current.setSandboxId(sandboxId);
            current.getMetadata().put(PROVIDER_PUBLISHED_ID_METADATA, sandboxId);
            store.set(isolationKey, current);
            // An id published by the provider is a new generation for the record; a capability
            // retained from an earlier paused generation can no longer act on it.
            RecordDeleter retained = retainedDeleters.get(isolationKey);
            if (retained != null && !retained.matches(isolationKey, current)) {
                retainedDeleters.remove(isolationKey);
            }
            return true;
        }
    }

    private void updateRecordSandboxIdIfCurrent(String isolationKey, ProviderCacheKey cacheKey,
            AtomicReference<Object> providerRef, String sandboxId) {
        synchronized (store) {
            if (pendingReleases.containsKey(isolationKey)
                    || providerRef.get() == null
                    || providerCache.get(cacheKey) != providerRef.get()) {
                return;
            }
            reconcileRecordSandboxIdLocked(isolationKey, sandboxId);
        }
    }

    /**
     * Ordinary id synchronization may seed an empty/launcher-placeholder record, but it must never
     * replace an id that the publication hook already made authoritative. Without that check a
     * late shell sync/callback would write A back after code atomically published B, stranding B
     * and making release delete A. Provider-resolved ids for records that never went through the
     * publication hook (for example a custom lifecycle provider replacing a launcher placeholder)
     * keep their existing fill/update behavior.
     *
     * @param isolationKey isolation scope whose record is synchronized
     * @param sandboxId physical sandbox id reported by the provider
     */
    private void reconcileRecordSandboxIdLocked(String isolationKey, String sandboxId) {
        store.get(isolationKey).ifPresent(record -> {
            Object authoritativeId = record.getMetadata().get(PROVIDER_PUBLISHED_ID_METADATA);
            if (authoritativeId != null && !Objects.equals(String.valueOf(authoritativeId), sandboxId)) {
                return;
            }
            String currentId = record.getSandboxId();
            if (currentId == null || currentId.isBlank() || !Objects.equals(currentId, sandboxId)) {
                record.setSandboxId(sandboxId);
                store.set(isolationKey, record);
            }
        });
    }

    static String computeContainerConfigHash(SandboxLauncherConfig config) {
        if (config == null) {
            return "none";
        }
        Map<String, Object> containerFields = new LinkedHashMap<>();
        containerFields.put("image", readProperty(config, "image"));
        containerFields.put("env", sortMap(readProperty(config, "env")));
        containerFields.put("volumes", sortList(readProperty(config, "volumes")));
        containerFields.put("resource_limits", readProperty(config, "resourceLimits"));
        containerFields.put("network", readProperty(config, "network"));
        containerFields.put("service_port", readProperty(config, "servicePort"));
        try {
            String payload = HASH_MAPPER.writeValueAsString(containerFields);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (int index = 0; index < 8; index++) {
                builder.append(String.format("%02x", hash[index]));
            }
            return builder.toString();
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Failed to compute container config hash", ex);
        }
    }

    private CompletableFuture<GatewayResponse> invokeRequest(Object provider, GatewayInvokeRequest request) {
        Method handler = findHandler(provider.getClass(), request.getMethod(), request.getParams());
        if (handler == null) {
            return CompletableFuture.completedFuture(errorResponse(
                    "Method '" + request.getMethod() + "' not found on provider",
                    null));
        }
        try {
            Object result = invokeHandler(provider, handler, request.getParams());
            if (result instanceof CompletableFuture<?> future) {
                return future.handle((value, error) -> {
                    if (error != null) {
                        return errorResponse(rootCauseMessage(error), null);
                    }
                    return successResponse(value);
                });
            }
            return CompletableFuture.completedFuture(successResponse(result));
        } catch (RuntimeException ex) {
            return CompletableFuture.completedFuture(errorResponse(rootCauseMessage(ex), null));
        }
    }

    private CompletableFuture<Flow.Publisher<?>> invokeStreamRequest(Object provider, GatewayInvokeRequest request) {
        Method handler = findHandler(provider.getClass(), request.getMethod(), request.getParams());
        if (handler == null) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Method '" + request.getMethod() + "' not found on provider"));
        }
        try {
            Object result = invokeHandler(provider, handler, request.getParams());
            if (result instanceof CompletableFuture<?> future) {
                return future.thenApply(stream -> castPublisher(stream, request.getMethod()));
            }
            return CompletableFuture.completedFuture(castPublisher(result, request.getMethod()));
        } catch (RuntimeException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    private static Flow.Publisher<?> castPublisher(Object stream, String methodName) {
        if (stream instanceof Flow.Publisher<?> publisher) {
            return publisher;
        }
        throw new IllegalStateException("Method '" + methodName + "' did not return a Flow.Publisher");
    }

    private static Method findHandler(Class<?> providerClass, String methodName, Map<String, Object> params) {
        Method selected = null;
        int selectedScore = Integer.MAX_VALUE;
        for (Method method : providerClass.getMethods()) {
            if (!method.getName().equals(methodName)) {
                continue;
            }
            int score = methodScore(method, params);
            if (selected == null
                    || method.getParameterCount() > selected.getParameterCount()
                    || method.getParameterCount() == selected.getParameterCount() && score < selectedScore) {
                selected = method;
                selectedScore = score;
            }
        }
        return selected;
    }

    private static int methodScore(Method method, Map<String, Object> params) {
        Parameter[] parameters = method.getParameters();
        Map<String, Object> safeParams = params == null ? Map.of() : params;
        int score = 0;
        for (Parameter parameter : parameters) {
            score += conversionScore(safeParams.get(parameter.getName()), parameter.getType());
        }
        return score;
    }

    private static int conversionScore(Object value, Class<?> targetType) {
        if (value == null) {
            return targetType.isPrimitive() ? 3 : 1;
        }
        if (targetType.isInstance(value)) {
            return 0;
        }
        if (targetType.isPrimitive()) {
            return primitiveConversionScore(value, targetType);
        }
        if (targetType == String.class) {
            return value instanceof CharSequence ? 0 : 8;
        }
        if (Number.class.isAssignableFrom(targetType) && value instanceof Number) {
            return 1;
        }
        if (targetType == Boolean.class && value instanceof Boolean) {
            return 0;
        }
        if (targetType.isEnum() && value instanceof String) {
            return 2;
        }
        if (targetType == byte[].class) {
            return value instanceof byte[] ? 0 : 20;
        }
        return 10;
    }

    private static int primitiveConversionScore(Object value, Class<?> targetType) {
        if (targetType == boolean.class) {
            return value instanceof Boolean ? 0 : 8;
        }
        if (targetType == char.class) {
            return value instanceof Character ? 0 : 8;
        }
        return value instanceof Number ? 1 : 8;
    }

    private static Object invokeHandler(Object provider, Method handler, Map<String, Object> params) {
        try {
            Parameter[] parameters = handler.getParameters();
            Object[] arguments = new Object[parameters.length];
            Map<String, Object> safeParams = params == null ? Map.of() : params;
            for (int index = 0; index < parameters.length; index++) {
                Parameter parameter = parameters[index];
                arguments[index] = convertArgument(safeParams.get(parameter.getName()), parameter.getType());
            }
            return handler.invoke(provider, arguments);
        } catch (IllegalAccessException | InvocationTargetException ex) {
            throw new IllegalStateException("Failed to invoke provider method " + handler.getName(), ex);
        }
    }

    private static Object convertArgument(Object value, Class<?> targetType) {
        if (value == null) {
            if (targetType.isPrimitive()) {
                if (targetType == boolean.class) {
                    return false;
                }
                if (targetType == char.class) {
                    return '\0';
                }
                return 0;
            }
            return null;
        }
        if (targetType.isInstance(value)) {
            return value;
        }
        if (targetType == String.class) {
            return String.valueOf(value);
        }
        if (targetType == Integer.class || targetType == int.class) {
            return value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString());
        }
        if (targetType == Long.class || targetType == long.class) {
            return value instanceof Number number ? number.longValue() : Long.parseLong(value.toString());
        }
        if (targetType == Double.class || targetType == double.class) {
            return value instanceof Number number ? number.doubleValue() : Double.parseDouble(value.toString());
        }
        if (targetType == Boolean.class || targetType == boolean.class) {
            return value instanceof Boolean bool ? bool : Boolean.parseBoolean(value.toString());
        }
        if (targetType.isEnum() && value instanceof String text) {
            Object fromValue = invokeEnumFromValue(targetType, text);
            if (fromValue != null) {
                return fromValue;
            }
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object enumValue = Enum.valueOf(
                    (Class<? extends Enum>) targetType.asSubclass(Enum.class),
                    text.trim().toUpperCase());
            return enumValue;
        }
        return OBJECT_MAPPER.convertValue(value, targetType);
    }

    private static Object invokeEnumFromValue(Class<?> enumType, String text) {
        try {
            Method fromValue = enumType.getMethod("fromValue", String.class);
            return fromValue.invoke(null, text);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static GatewayResponse successResponse(Object data) {
        return new GatewayResponse(StatusCode.SUCCESS.getCode(), StatusCode.SUCCESS.getErrmsg(), data);
    }

    private static GatewayResponse errorResponse(String message, Object data) {
        return new GatewayResponse(StatusCode.ERROR.getCode(), message, data);
    }

    private static String rootCauseMessage(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor.getMessage() == null ? cursor.toString() : cursor.getMessage();
    }

    private static double currentEpochSeconds() {
        return System.currentTimeMillis() / 1000.0d;
    }

    private static Object readProperty(Object source, String propertyName) {
        if (source == null) {
            return null;
        }
        String capitalized = Character.toUpperCase(propertyName.charAt(0)) + propertyName.substring(1);
        for (String accessor : List.of("get" + capitalized, "is" + capitalized)) {
            try {
                Method method = source.getClass().getMethod(accessor);
                return method.invoke(source);
            } catch (NoSuchMethodException ignored) {
                // Try next accessor or field fallback.
            } catch (IllegalAccessException | InvocationTargetException ex) {
                throw new IllegalStateException("Failed to read property " + propertyName, ex);
            }
        }
        try {
            Field field = source.getClass().getDeclaredField(propertyName);
            field.setAccessible(true);
            return field.get(source);
        } catch (NoSuchFieldException ignored) {
            return null;
        } catch (IllegalAccessException ex) {
            throw new IllegalStateException("Failed to read property " + propertyName, ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sortMap(Object value) {
        if (!(value instanceof Map<?, ?> rawMap)) {
            return Map.of();
        }
        Map<String, Object> sorted = new LinkedHashMap<>();
        rawMap.entrySet().stream()
                .sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey())))
                .forEach(entry -> sorted.put(String.valueOf(entry.getKey()), entry.getValue()));
        return sorted;
    }

    private static List<Object> sortList(Object value) {
        if (!(value instanceof List<?> rawList)) {
            return List.of();
        }
        return rawList.stream()
                .sorted(Comparator.comparing(String::valueOf))
                .map(item -> (Object) item)
                .toList();
    }

    @FunctionalInterface
    private interface SandboxDeleter {
        /**
         * Deletes the sandbox with the given physical id.
         *
         * @param sandboxId physical sandbox id to delete
         * @return future completed when the deletion request settles
         */
        CompletableFuture<Void> delete(String sandboxId);
    }
}

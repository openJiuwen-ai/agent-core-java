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
import java.util.UUID;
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
import java.util.function.Supplier;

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
     * Private cohort token of one published physical-target incarnation. The token travels with
     * the record and every metadata-preserving copy, so the cohort lives exactly as long as the
     * generation it was minted for. Records without a token (raw legacy aliases and pre-deploy pin
     * resolutions) keep the canonical target itself as their legacy cohort.
     */
    private static final String MANAGED_DELETION_COHORT_METADATA = "_ojw_sandbox_managed_deletion_cohort";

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

    // Guarded by store. FS, shell and code share one creation scope until the generation is detached.
    private final Map<String, SandboxLifecycleProvider.ProviderScope> providerScopes = new LinkedHashMap<>();

    // pause binds saved IDs to its record; only keep may preserve them without a resident record.
    private final Map<String, SavedProviderIds> savedProviderIds = new LinkedHashMap<>();

    private final AbstractSandboxStore store;

    // Guarded by store; acquisition waits until physical release has finished.
    private final Map<String, CompletableFuture<Void>> pendingReleases = new LinkedHashMap<>();

    // Guarded by store. A physical release whose record restoration failed stays pending behind
    // one dormant plan. The plan owns no live managed ticket; a later physical release claims it
    // by identity and registers a fresh attempt on the existing barrier and target-lane epoch.
    private final Map<String, ReleaseRetryPlan> releaseRetryPlans = new LinkedHashMap<>();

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

    // Guarded by store. One physical deletion is shared by every managed release/TTL settlement
    // that reaches the same canonical target in the same cohort. The elected owner performs
    // exactly one wire attempt; every participant only observes that same outcome and restores
    // its own scope on failure. Entries are installed only after the TTL removal was verified, so
    // a claim that the store did not actually remove can never own another key's physical
    // deletion. A cohort identifies one incarnation of a target: aliases and re-reads of the same
    // published record share it, while a physically recreated or authoritatively republished
    // target gets a new one.
    private final Map<ManagedDeletionKey, ManagedDeletion> managedDeletions = new LinkedHashMap<>();

    // Guarded by store. Tail of the physical invocation currently owning one canonical target.
    // A settlement of a different cohort is registered and visible immediately, but its wire
    // request is chained after this future so two cohorts can never overlap on the same target.
    // The future completes when the invocation itself settles, independently of how long its
    // local settlements take and independently of whether the invocation succeeded. It leaves
    // this map only when that same future completes; a newer tail is never removed.
    private final Map<PublicDeleteTarget, CompletableFuture<Void>> targetInvocationTails = new LinkedHashMap<>();

    // Guarded by store. A successful public DELETE of a target confirmed by an exact cached
    // lifecycle provider proves that this stored record generation is physically gone. A later
    // managed release/TTL of the very same generation and target may therefore settle locally
    // even though the public helper evicted the provider. The proof is bound to the stored
    // generation, so a replacement or a republished record never inherits it.
    private final Map<String, DeletionProof> confirmedDeletions = new LinkedHashMap<>();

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
                SandboxLifecycleProvider.ProviderScope scope = scopeForProvider(isolationKey, releaseEpoch, endpoint);
                Object provider = SandboxRegistry.createProvider(
                        config.getLauncherConfig().getSandboxType(),
                        opType,
                        endpoint,
                        providerConfig(config, cacheKey, providerRef, scope));
                providerRef.set(provider);
                synchronized (store) {
                    if (currentReleaseEpoch(isolationKey) == releaseEpoch
                            && !pendingReleases.containsKey(isolationKey)
                            && providerScopes.get(isolationKey) == scope) {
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

    private SandboxLifecycleProvider.ProviderScope scopeForProvider(
            String isolationKey, long releaseEpoch, SandboxEndpoint endpoint) {
        synchronized (store) {
            if (currentReleaseEpoch(isolationKey) != releaseEpoch || pendingReleases.containsKey(isolationKey)) {
                // This construction crossed a release. Its result cannot be installed and must
                // never share a creation attempt or a cached ID with the replacement.
                return new SandboxLifecycleProvider.ProviderScope();
            }
            return providerScopes.computeIfAbsent(isolationKey, key -> {
                SandboxLifecycleProvider.ProviderScope scope = new SandboxLifecycleProvider.ProviderScope();
                SavedProviderIds saved = savedProviderIds.remove(key);
                if (saved != null && saved.appliesTo(store, store.get(key).orElse(null), endpoint)) {
                    scope.sharedSandboxIds().putAll(saved.ids());
                }
                return scope;
            });
        }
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
            // A failed preparation may already have enrolled the owner attempt. Publish its
            // failure before exposing a rollback retry plan, so the retry can never join an
            // abandoned outcome whose terminal state has not been published yet.
            abandonManagedDeletion(preparation.managedDeletion(), preparation.error());
            if (preparation.retryPlan() == null) {
                preparation.completion().complete(null);
            } else {
                exposeReleaseRetryPlan(preparation.retryPlan());
            }
            return CompletableFuture.completedFuture(
                    errorResponse(rootCauseMessage(preparation.error()), Boolean.FALSE));
        }
        ReleaseSettlement settlement = preparation.settlement();
        CompletableFuture<Void> releaseFuture = CompletableFuture.completedFuture(null)
                .thenCompose(unused -> runManagedDeletion(settlement.managedDeletion(),
                        () -> releaseRecord(settlement, preparation.provider())));
        CompletableFuture<GatewayResponse> response;
        if (settlement.managedDeletion() != null && !settlement.managedDeletion().isOwner()) {
            // An explicit follower consumes the owner's already-published physical outcome. Its
            // internal settlement is dispatched to the common executor instead of running inline
            // on the owner's completion thread, so a slow/bounded follower continuation cannot
            // block the owner's finish. The common executor queues rather than rejects, so this
            // stage cannot be dropped and the follower's pending barrier is always completed.
            response = releaseFuture.handleAsync(
                    (unused, error) -> finishReleaseResponse(settlement, error));
        } else {
            response = releaseFuture.handle((unused, error) -> finishReleaseResponse(settlement, error));
        }
        return response.copy();
    }

    private ReleasePreparation prepareRelease(String isolationKey, String onStop) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        synchronized (store) {
            try {
                ReleaseRetryPlan parkedRetryPlan = releaseRetryPlans.get(isolationKey);
                if (parkedRetryPlan != null) {
                    ReleaseRetryPlan retryPlan = reconcileCompletedPhysicalOutcome(parkedRetryPlan);
                    if (retryPlan != parkedRetryPlan) {
                        releaseRetryPlans.put(isolationKey, retryPlan);
                    }
                    if (!isPhysicalRelease(onStop)) {
                        return ReleasePreparation.retryRequired();
                    }
                    if (pendingReleases.get(isolationKey) != retryPlan.completion()) {
                        return ReleasePreparation.notFound();
                    }
                    releaseRetryPlans.remove(isolationKey, retryPlan);
                    return activateReleaseRetry(retryPlan);
                }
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
                    return absentReleasePreparation(isolationKey, onStop);
                }
                return activateRelease(isolationKey, removed.get(), onStop, completion);
            } catch (RuntimeException | Error error) {
                // Store access and record extraction happen after the lock was taken. Any failure
                // here must become an error response and clear the owner-scoped bookkeeping
                // instead of escaping synchronously or leaving a stale epoch behind.
                Throwable preparationError = error;
                ReleaseRollbackOutcome rollback = rollbackReleasePreparation(new ReleaseRollback(
                        isolationKey, null, null, new LinkedHashMap<>(), completion, null, null));
                if (rollback.error() != null) {
                    preparationError = rollback.error();
                }
                return ReleasePreparation.failed(
                        preparationError, completion, null, rollback.retryPlan());
            }
        }
    }

    private ReleasePreparation activateReleaseRetry(ReleaseRetryPlan plan) {
        ManagedDeletionTicket retryAttempt = null;
        try {
            Optional<SandboxLifecycleProvider> provider = Optional.empty();
            RecordDeleter deleter = plan.deleter();
            if (plan.hasPhysicalDeletionSucceeded()) {
                // The wire outcome is already settled successfully. Keep only an unindexed local
                // success stage so this activation can repeat exact-resident cleanup, never DELETE.
                retryAttempt = completedRetryManagedDeletion(plan);
            } else {
                retryAttempt = registerFreshRetryManagedDeletion(plan);
                if (deleter == null && (retryAttempt == null || retryAttempt.isOwner())) {
                    // A saved capability is already validated against the frozen generation. Resolve
                    // saved-provider SPI getters only when that capability is genuinely absent.
                    provider = findLifecycleProviderForRelease(
                            plan.removedProviders().values(), plan.deletionRecord());
                    deleter = effectiveDeleter(plan.isolationKey(), plan.deletionRecord(), null, provider)
                            .orElse(null);
                }
            }
            // A custom store may have committed the restore before throwing. Remove only that
            // exact generation/target before retrying; a replacement record must remain intact.
            detachExactRetryResident(plan);
            ReleaseSettlement settlement = new ReleaseSettlement(
                    plan.isolationKey(), plan.record(), plan.deletionRecord(), plan.onStop(),
                    deleter, plan.rawRetainedDeleter(), plan.removedProviders(), plan.completion(),
                    retryAttempt, true, plan);
            return ReleasePreparation.detached(settlement, provider);
        } catch (RuntimeException | Error error) {
            Throwable preparationError = error;
            // Preserve the physical relation as data, never as an enrolled ticket. A proof-local
            // success is authoritative even though abandonment deliberately leaves its future
            // incomplete; a joined alias instead contributes its still-live outcome future.
            ReleaseRetryPlan failedPlan = preservePhysicalOutcome(plan, retryAttempt);
            try {
                // The retry never reached its physical handoff. Retire its registration now, but
                // keep the plan hidden until releaseSandbox publishes the abandoned outcome.
                retireManagedDeletionRegistration(retryAttempt);
            } catch (RuntimeException | Error retireError) {
                preparationError = retireError;
            }
            return ReleasePreparation.failed(
                    preparationError, plan.completion(), retryAttempt, failedPlan);
        }
    }

    private void exposeReleaseRetryPlan(ReleaseRetryPlan plan) {
        ReleaseRetryPlan exposedPlan;
        synchronized (store) {
            if (pendingReleases.get(plan.isolationKey()) != plan.completion()) {
                throw new IllegalStateException(
                        "Cannot expose physical release retry without its original pending barrier");
            }
            exposedPlan = reconcileCompletedPhysicalOutcome(plan);
            releaseRetryPlans.putIfAbsent(plan.isolationKey(), exposedPlan);
        }
        observePhysicalOutcome(exposedPlan);
    }

    private static ReleaseRetryPlan reconcileCompletedPhysicalOutcome(ReleaseRetryPlan plan) {
        CompletableFuture<Void> outcome = plan.physicalOutcome();
        if (outcome == null || !outcome.isDone()) {
            return plan;
        }
        return outcome.isCompletedExceptionally()
                ? plan.withoutPhysicalOutcome()
                : plan.withPhysicalDeletionSucceeded();
    }

    private void observePhysicalOutcome(ReleaseRetryPlan plan) {
        CompletableFuture<Void> outcome = plan.physicalOutcome();
        if (outcome == null) {
            return;
        }
        outcome.whenComplete((unused, error) -> {
            synchronized (store) {
                ReleaseRetryPlan parked = releaseRetryPlans.get(plan.isolationKey());
                if (parked != plan || pendingReleases.get(plan.isolationKey()) != plan.completion()) {
                    return;
                }
                releaseRetryPlans.put(plan.isolationKey(), error == null
                        ? plan.withPhysicalDeletionSucceeded()
                        : plan.withoutPhysicalOutcome());
            }
        });
    }

    private void detachExactRetryResident(ReleaseRetryPlan plan) {
        SandboxRecord current = store.get(plan.isolationKey()).orElse(null);
        if (!isExactRetryResident(plan, current)) {
            return;
        }
        store.hdel(plan.isolationKey());
        SandboxRecord remaining = store.get(plan.isolationKey()).orElse(null);
        if (isExactRetryResident(plan, remaining)) {
            throw new IllegalStateException(
                    "Store did not detach the committed restore for " + plan.isolationKey());
        }
    }

    private boolean isExactRetryResident(ReleaseRetryPlan plan, SandboxRecord current) {
        return current != null
                && plan.recordGeneration() != null
                && store.matchesGeneration(plan.recordGeneration(), current)
                && Objects.equals(
                        physicalTarget(plan.deletionRecord()), physicalTarget(current));
    }

    private ReleasePreparation absentReleasePreparation(String isolationKey, String onStop) {
        if (pendingReleases.containsKey(isolationKey) || activeOperations.containsKey(isolationKey)) {
            // A pending release or an in-flight create/provider acquisition still owns this
            // key: its outcome is unknown and a concurrent release must not claim success.
            // This also keeps a first create that has not published its record from being
            // mistaken for an already-released generation.
            return ReleasePreparation.notFound();
        }
        // A store can be cleared independently of the gateway. Local idempotence must
        // still revoke every executable provider that used the missing record.
        detachProviderCache(isolationKey);
        providerScopes.remove(isolationKey);
        SavedProviderIds saved = savedProviderIds.get(isolationKey);
        if (saved != null && (saved.pausedGeneration() != null || !"keep".equals(onStop))) {
            savedProviderIds.remove(isolationKey);
        }
        return ReleasePreparation.idempotent();
    }

    private ReleasePreparation activateRelease(String isolationKey, DetachedRelease detached,
            String onStop, CompletableFuture<Void> completion) {
        SandboxRecord record = detached.record();
        SandboxRecord deletionRecord = detached.deletionRecord();
        Map<ProviderCacheKey, Object> removedProviders = new LinkedHashMap<>();
        ManagedDeletionTicket managedDeletion = null;
        RecordDeleter deleter = null;
        try {
            releaseEpochs.merge(isolationKey, 1L, Long::sum);
            pendingReleases.put(isolationKey, completion);
            // Capture rollback capabilities before any deletion proof or store-generation witness
            // can throw. If rollback also fails, the parked plan must retain these exact providers.
            removedProviders = detachProviderCache(isolationKey);
            if (isPhysicalRelease(onStop)) {
                managedDeletion = registerReleaseManagedDeletion(
                        isolationKey, record, deletionRecord, detached.cohort(), completion);
            }
            if (managedDeletion != null
                    && (!managedDeletion.isOwner() || managedDeletion.hasLocalSuccess())) {
                // A follower only observes the owner's physical outcome, and a proof-local owner
                // performs no wire request at all. Neither needs provider SPI getters: evaluating
                // them here could fail a perfectly valid shared settlement before it even joins.
                // Validate the detached retained capability only now, after pending/target and
                // rollback all own the detached context; hdel itself never calls a fallible witness.
                deleter = effectiveDeleter(isolationKey, record,
                        detached.retainedDeleter(), Optional.empty()).orElse(null);
                return ReleasePreparation.detached(new ReleaseSettlement(
                        isolationKey, record, deletionRecord, onStop, deleter, detached.retainedDeleter(),
                        removedProviders, completion, managedDeletion, true, null), Optional.empty());
            }
            // Detach providers before locating the lifecycle provider. An old provider still
            // handling a request then cannot pass the publication gate (pending set) or write
            // its id back through the callback, and the capability is resolved under the same
            // critical section that detached the record. Selection uses the frozen deletion
            // inputs, while the original record keeps the store-generation witness for any
            // retained-capability binding.
            Optional<SandboxLifecycleProvider> provider =
                    findLifecycleProviderForRelease(removedProviders.values(), deletionRecord);
            deleter = effectiveDeleter(
                    isolationKey, record, detached.retainedDeleter(), provider).orElse(null);
            return ReleasePreparation.detached(new ReleaseSettlement(
                    isolationKey, record, deletionRecord, onStop, deleter, detached.retainedDeleter(),
                    removedProviders, completion, managedDeletion, isPhysicalRelease(onStop), null), provider);
        } catch (RuntimeException | Error error) {
            // Record extraction, provider SPI getters and capability resolution all happen
            // after the store was touched. Any failure here must become an error response and
            // roll the preparation back instead of escaping synchronously or leaving a
            // permanently pending key or a detached record.
            Throwable preparationError = error;
            ReleaseRollbackOutcome rollback = rollbackReleasePreparation(new ReleaseRollback(
                    isolationKey, detached, onStop, removedProviders, completion, managedDeletion, deleter));
            if (rollback.error() != null) {
                preparationError = rollback.error();
            }
            return ReleasePreparation.failed(
                    preparationError, completion, managedDeletion, rollback.retryPlan());
        }
    }

    private GatewayResponse finishReleaseResponse(ReleaseSettlement settlement, Throwable error) {
        ReleaseDisposition disposition = finishRelease(settlement, error);
        Throwable finishError = disposition.error();
        try {
            // The attempt must stay joinable through this settlement's internal finish. A parked
            // plan becomes visible only after the old ticket retired, and only a terminal
            // disposition notifies the exact pending barrier.
            retireManagedDeletionRegistration(settlement.managedDeletion());
        } catch (RuntimeException | Error throwable) {
            if (finishError == null) {
                finishError = throwable;
            }
        } finally {
            if (disposition.isParked()) {
                exposeReleaseRetryPlan(disposition.retryPlan());
            } else {
                settlement.completion().complete(null);
            }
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
            confirmedDeletions.remove(isolationKey);
            return Optional.empty();
        }
        RecordDeleter retained = takeRetainedDeleter(isolationKey);
        // Freeze the physical deletion inputs in the same critical section that detached the
        // record. The detached record object may still be mutated through another alias that
        // shares it, so the queued wire invocation must never re-read id/launcher from it.
        SandboxRecord deletionRecord = copyRecord(removed.get());
        return Optional.of(new DetachedRelease(
                removed.get(), deletionRecord, retained, cohortForRecord(deletionRecord)));
    }

    private ReleaseDisposition finishRelease(ReleaseSettlement settlement, Throwable error) {
        synchronized (store) {
            String isolationKey = settlement.isolationKey();
            CompletableFuture<Void> expectedPending = settlement.completion();
            if (pendingReleases.get(isolationKey) != expectedPending) {
                // A newer owner replaced this release; this claim must not settle or clear it.
                return ReleaseDisposition.terminal(null);
            }
            boolean hasRestoredProviders = false;
            boolean shouldPark = false;
            Throwable finishError = null;
            ReleaseRetryPlan retryPlan = null;
            Object restoreGeneration = settlement.retryPlan() == null
                    ? null : settlement.retryPlan().recordGeneration();
            try {
                SandboxRecord record = settlement.record();
                prepareRecordForReleaseFinish(settlement, error, record);
                boolean shouldRestoreRecord = (error != null || "pause".equals(settlement.onStop()))
                        && store.get(isolationKey).isEmpty();
                if (shouldRestoreRecord) {
                    if (settlement.isPhysicalRelease()) {
                        // Capture the witness before set: if set commits and then throws, a retry
                        // can detach precisely this resident generation instead of guessing.
                        restoreGeneration = store.captureGeneration(record);
                    }
                    Optional<RecordDeleter> restorationDeleter = validatedRestorationDeleter(settlement, record);
                    store.set(isolationKey, record);
                    hasRestoredProviders = restoreProvidersAfterFailedRelease(settlement, error);
                    restorationDeleter.ifPresent(deleter -> retainedDeleters.put(isolationKey, deleter));
                }
                clearSuccessfulPhysicalRelease(settlement, error);
            } catch (RuntimeException | Error throwable) {
                finishError = throwable;
                if (settlement.isPhysicalRelease()) {
                    // Physical restoration is unresolved. Keep pending/target/epoch and carry a
                    // dormant plan out for publication only after the old attempt has retired.
                    retryPlan = ReleaseRetryPlan.from(settlement, restoreGeneration, error == null);
                    shouldPark = true;
                }
            } finally {
                if (!shouldPark) {
                    clearReleaseOwnership(isolationKey, expectedPending);
                }
            }
            if (!shouldPark && !hasRestoredProviders) {
                finishError = retireProviderScopeAfterRelease(settlement, error, finishError);
            }
            return new ReleaseDisposition(retryPlan, finishError);
        }
    }

    private void prepareRecordForReleaseFinish(ReleaseSettlement settlement, Throwable error,
            SandboxRecord record) {
        if (error == null && settlement.retryPlan() != null) {
            // Re-check at the terminal boundary too: an exact record restored by a store
            // that committed before throwing must never be exposed after A was deleted.
            detachExactRetryResident(settlement.retryPlan());
        }
        if (error == null && "pause".equals(settlement.onStop())) {
            record.setStatus(SandboxStatus.PAUSED);
            record.setLastUsedTs(currentEpochSeconds());
        }
    }

    private Optional<RecordDeleter> validatedRestorationDeleter(ReleaseSettlement settlement,
            SandboxRecord record) {
        // Validate before the potentially committing write; no fallible witness check is needed
        // after a successful restore. The caller retains the deleter only after that restore.
        RecordDeleter restorationDeleter = settlement.deleter() != null
                ? settlement.deleter()
                : settlement.rawRetainedDeleter();
        if (restorationDeleter == null
                || !restorationDeleter.matches(settlement.isolationKey(), record)) {
            return Optional.empty();
        }
        return Optional.of(restorationDeleter);
    }

    private boolean restoreProvidersAfterFailedRelease(ReleaseSettlement settlement, Throwable error) {
        if (error == null) {
            return false;
        }
        settlement.removedProviders().forEach(providerCache::putIfAbsent);
        return true;
    }

    private void clearSuccessfulPhysicalRelease(ReleaseSettlement settlement, Throwable error) {
        if (error == null && settlement.isPhysicalRelease()) {
            confirmedDeletions.remove(settlement.isolationKey());
            retainedDeleters.remove(settlement.isolationKey());
        }
    }

    private void clearReleaseOwnership(String isolationKey, CompletableFuture<Void> expectedPending) {
        pendingReleases.remove(isolationKey, expectedPending);
        clearManagedDeletionTarget(isolationKey, expectedPending);
        if (!activeOperations.containsKey(isolationKey)) {
            releaseEpochs.remove(isolationKey);
        }
    }

    private Throwable retireProviderScopeAfterRelease(ReleaseSettlement settlement, Throwable error,
            Throwable finishError) {
        try {
            retireProviderScope(settlement, error);
        } catch (RuntimeException | Error throwable) {
            if (finishError == null) {
                return throwable;
            }
        }
        return finishError;
    }

    private void retireProviderScope(ReleaseSettlement settlement, Throwable error) {
        String key = settlement.isolationKey();
        if (error != null || isPhysicalRelease(settlement.onStop())) {
            // A failed or physical release retires the executable scope so nothing can reuse the
            // old provider generation, even when the record itself was restored above.
            savedProviderIds.remove(key);
            providerScopes.remove(key);
            return;
        }
        SandboxLifecycleProvider.ProviderScope previous = providerScopes.remove(key);
        SavedProviderIds saved = savedProviderIds.remove(key);
        SandboxRecord record = settlement.record();
        PublicDeleteTarget target = physicalTarget(record);
        boolean isKeep = "keep".equals(settlement.onStop());
        boolean isDeleted = target != null && hasConfirmedDeletion(key, target, record);
        if (isKeep) {
            confirmedDeletions.remove(key);
        }
        if (target == null || isDeleted || (saved == null && previous == null)) {
            return;
        }
        Optional<Object> generation = store.generationIdentity(record);
        SandboxRecord current = store.get(key).orElse(null);
        if (isKeep ? current != null : !store.matchesGeneration(generation.orElse(null), current)) {
            return;
        }
        // Copy only published IDs. A pause followed by keep can carry its saved IDs forward
        // without ever reattaching the old executable provider or its outstanding creation.
        Map<String, String> reusable = new LinkedHashMap<>();
        if (saved != null && store.matchesGeneration(saved.pausedGeneration(), record)) {
            reusable.putAll(saved.ids());
        }
        if (previous != null) {
            reusable.putAll(previous.sharedSandboxIds());
        }
        String baseUrl = Objects.toString(target.baseUrl(), "");
        String prefix = baseUrl + "|";
        reusable.entrySet().removeIf(entry -> !record.getSandboxId().equals(entry.getValue())
                || !(entry.getKey().equals(baseUrl) || entry.getKey().startsWith(prefix)));
        if (!reusable.isEmpty()) {
            savedProviderIds.put(key,
                    new SavedProviderIds(isKeep ? null : generation.orElse(null), target, reusable));
        }
    }

    /**
     * Rolls back a release whose provider capability resolution failed after the record and the
     * pending barrier were already installed. Restoration and owner-scoped pending cleanup are
     * performed under the store lock; the caller completes the barrier outside the lock.
     *
     * @param rollback original preparation inputs captured by the failed release attempt
     * @return the rollback failure, if any, and a retry plan when physical restoration is unresolved
     */
    private ReleaseRollbackOutcome rollbackReleasePreparation(ReleaseRollback rollback) {
        Throwable rollbackError = null;
        ReleaseRetryPlan retryPlan = null;
        Object restoreGeneration = null;
        synchronized (store) {
            boolean shouldPark = false;
            try {
                DetachedRelease detached = rollback.detached();
                SandboxRecord record = detached == null ? null : detached.record();
                if (record != null && store.get(rollback.isolationKey()).isEmpty()) {
                    if (isPhysicalRelease(rollback.onStop())) {
                        restoreGeneration = store.captureGeneration(record);
                    }
                    restoreReleasePreparation(rollback, detached, record);
                }
            } catch (RuntimeException | Error error) {
                rollbackError = error;
                if (rollback.detached() != null
                        && isPhysicalRelease(rollback.onStop())
                        && pendingReleases.get(rollback.isolationKey()) == rollback.expectedPending()) {
                    DetachedRelease detached = rollback.detached();
                    ReleaseRetryPlan parkedPlan = new ReleaseRetryPlan(rollback.isolationKey(), detached.record(),
                            detached.deletionRecord(), rollback.onStop(), detached.cohort(),
                            rollback.removedProviders(), rollback.effectiveDeleter(), detached.retainedDeleter(),
                            rollback.expectedPending(), restoreGeneration, false, null);
                    retryPlan = preservePhysicalOutcome(parkedPlan, rollback.managedDeletion());
                    shouldPark = true;
                }
            } finally {
                if (!shouldPark) {
                    clearReleaseOwnership(rollback.isolationKey(), rollback.expectedPending());
                }
                try {
                    // The preparation relation never produced a physical invocation. It is
                    // retired exactly once; its owner outcome is published after this lock.
                    retireManagedDeletionRegistration(rollback.managedDeletion());
                } catch (RuntimeException | Error retireError) {
                    if (rollbackError == null) {
                        rollbackError = retireError;
                    }
                }
            }
        }
        return new ReleaseRollbackOutcome(rollbackError, retryPlan);
    }

    private void restoreReleasePreparation(ReleaseRollback rollback, DetachedRelease detached,
            SandboxRecord record) {
        RecordDeleter retainedDeleter = detached.retainedDeleter();
        boolean shouldRetainDeleter = retainedDeleter != null
                && retainedDeleter.matches(rollback.isolationKey(), record);
        store.set(rollback.isolationKey(), record);
        rollback.removedProviders().forEach(providerCache::putIfAbsent);
        if (shouldRetainDeleter) {
            retainedDeleters.put(rollback.isolationKey(), retainedDeleter);
        }
    }

    /**
     * Performs the physical settlement of one detached release or TTL claim.
     *
     * <p>The wire invocation reads only the frozen deletion inputs captured together with the
     * detach. The original record remains the authority for pause/restore/proof decisions, but a
     * peer alias may still mutate it after the claim was registered; re-reading the target here
     * would delete a different physical sandbox outside its own lane.</p>
     *
     * @param settlement original and frozen inputs of the detached release or TTL claim
     * @param provider lifecycle provider selected under the store lock, if any
     * @return future completed when the physical settlement succeeds
     */
    private CompletableFuture<Void> releaseRecord(ReleaseSettlement settlement,
            Optional<SandboxLifecycleProvider> provider) {
        String onStop = settlement.onStop();
        SandboxRecord deletionRecord = settlement.deletionRecord();
        if ("keep".equals(onStop)) {
            return CompletableFuture.completedFuture(null);
        }
        if ("pause".equals(onStop)) {
            return pauseSandbox(settlement.record());
        }
        String sandboxId = deletionRecord.getSandboxId();
        boolean hasSandboxId = sandboxId != null && !sandboxId.isBlank();
        if (!hasSandboxId) {
            if ("pre_deploy".equals(deletionRecord.getLauncherType())) {
                // A pre-deploy placeholder has no known physical resource. Removing it is a local
                // operation and must not pretend that a DELETE was sent.
                return CompletableFuture.completedFuture(null);
            }
            // Every other launcher keeps the baseline contract: an empty id is still handed to
            // the launcher's delete (which may be a no-op), instead of being silently consumed as
            // a successful local detach.
            SandboxLauncher emptyIdLauncher;
            try {
                emptyIdLauncher = SandboxRegistry.createLauncher(deletionRecord.getLauncherType());
            } catch (RuntimeException | Error error) {
                return CompletableFuture.failedFuture(error);
            }
            return invokeLauncherDelete(emptyIdLauncher, sandboxId);
        }
        RecordDeleter deleter = settlement.deleter();
        if (deleter != null) {
            // The capability was already selected against the original generation under the store
            // lock. Re-matching it against the frozen snapshot would break InMemory's identity
            // witness and let a post-detach alias mutation change the selected deleter.
            return invokeDeleter(deleter, sandboxId);
        }
        if (provider.isPresent()) {
            return invokeProviderDelete(provider.get(), sandboxId);
        }
        SandboxLauncher launcher;
        try {
            launcher = SandboxRegistry.createLauncher(deletionRecord.getLauncherType());
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
        if (launcherOverridesDelete(launcher)) {
            return invokeLauncherDelete(launcher, sandboxId);
        }
        LOGGER.warn("Cannot delete sandbox {} for isolationKey {}: no lifecycle deleter is bound to the record "
                + "and launcher {} only provides the default no-op delete; keeping the record for retry",
                sandboxId, settlement.isolationKey(), deletionRecord.getLauncherType());
        return CompletableFuture.failedFuture(new IllegalStateException(
                "No deletion capability for sandbox " + sandboxId + " in isolationKey "
                        + settlement.isolationKey()));
    }

    private static CompletableFuture<Void> invokeDeleter(RecordDeleter deleter, String sandboxId) {
        try {
            return deleter.delete(sandboxId);
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    /**
     * Runs the physical settlement of one managed claim. An ungrouped claim performs its own
     * invocation. A participant only observes the elected owner's outcome. The owner performs at
     * most one invocation (or none when its exact generation is already proven deleted), publishes
     * that same outcome to every participant outside the store lock, and then reports it locally.
     *
     * <p>An explicit owner whose predecessor has already settled starts its physical invocation
     * immediately on the caller thread. Only a genuinely pending predecessor is awaited
     * asynchronously, so the caller thread never blocks on another settlement's wire request while
     * a no-predecessor release does not need a common-pool hop. A TTL claim is already running on
     * its own admitted eviction worker and must start the DELETE from that worker instead of
     * relying on a common-pool continuation.</p>
     *
     * @param ticket shared-deletion relation of the claim, or {@code null} when it is ungrouped
     * @param physicalDeletion invocation to run only for the owner of a real deletion
     * @return future settling with the same physical outcome every participant observes
     */
    private CompletableFuture<Void> runManagedDeletion(ManagedDeletionTicket ticket,
            Supplier<CompletableFuture<Void>> physicalDeletion) {
        return runManagedDeletion(ticket, physicalDeletion, false);
    }

    /**
     * Runs one managed settlement from the admitted TTL worker itself: the worker waits for the
     * target's predecessor invocation and then starts the physical DELETE on its own thread.
     *
     * @param ticket shared-deletion relation of the claim, or {@code null} when it is ungrouped
     * @param physicalDeletion invocation to run only for the owner of a real deletion
     * @return future settling with the same physical outcome every participant observes
     */
    private CompletableFuture<Void> runManagedDeletionFromDedicatedWorker(ManagedDeletionTicket ticket,
            Supplier<CompletableFuture<Void>> physicalDeletion) {
        return runManagedDeletion(ticket, physicalDeletion, true);
    }

    private CompletableFuture<Void> runManagedDeletion(ManagedDeletionTicket ticket,
            Supplier<CompletableFuture<Void>> physicalDeletion, boolean isDedicatedWorker) {
        if (ticket == null) {
            return invokePhysicalDeletion(physicalDeletion);
        }
        if (!ticket.isOwner()) {
            return ticket.deletion().outcome();
        }
        ManagedDeletion deletion = ticket.deletion();
        CompletableFuture<Void> invocation;
        if (ticket.hasLocalSuccess()) {
            invocation = CompletableFuture.completedFuture(null);
        } else if (isDedicatedWorker) {
            // The predecessor future is an internal lane signal that is always completed
            // normally. Blocking here keeps both the dependency and the physical invocation on
            // the admitted eviction worker instead of needing a common-pool continuation.
            deletion.predecessor().join();
            invocation = invokePhysicalDeletion(physicalDeletion);
        } else if (deletion.predecessor().isDone()) {
            // An explicit owner with no live predecessor owns this target's lane now, so it must
            // start the physical DELETE immediately on its caller's thread. If the predecessor
            // completes between this check and the branch below, handleAsync still dispatches the
            // invocation independently; it never overlaps the settled predecessor.
            invocation = invokePhysicalDeletion(physicalDeletion);
        } else {
            // A new cohort of the same target is registered immediately but must not overlap the
            // previous physical invocation. Wait for that invocation itself, not for its local
            // settlements, so a completed success is never reused and a completed failure is
            // never treated as proof about the new incarnation.
            invocation = deletion.predecessor().handleAsync((unused, error) -> null)
                    .thenCompose(unused -> invokePhysicalDeletion(physicalDeletion));
        }
        return invocation.handle((unused, error) -> {
            completeManagedDeletion(ticket, error);
            deletion.ownSettlement().complete(null);
            if (error != null) {
                throw new CompletionException(unwrapCompletion(error));
            }
            return null;
        });
    }

    private static CompletableFuture<Void> invokePhysicalDeletion(
            Supplier<CompletableFuture<Void>> physicalDeletion) {
        CompletableFuture<Void> invocation;
        try {
            invocation = physicalDeletion.get();
        } catch (RuntimeException | Error error) {
            return CompletableFuture.failedFuture(error);
        }
        if (invocation == null) {
            // A launcher/provider that returns null instead of a future must not bypass the
            // managed-deletion bookkeeping: the caller publishes this failure and completes the
            // attempt's own settlement, so the target's invocation lane stays usable for retries.
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Physical deletion returned a null future"));
        }
        return invocation;
    }

    /**
     * Terminates an owner attempt whose release failed before its physical handoff. Every enrolled
     * follower observes only this owner's outcome, so the shared failure is published outside the
     * store lock. The attempt itself never reached the wire; it completes only its own settlement
     * signal. The exposed lane tail composes that signal with the predecessor invocation, so it
     * stays pending until the predecessor settles without any dependent callback chain.
     *
     * <p>Must be called after the rollback left the store lock and before the failed caller's
     * pending barrier is completed.</p>
     *
     * @param ticket relation of the failed preparation, or {@code null}
     * @param error final preparation error that terminates the attempt
     */
    private void abandonManagedDeletion(ManagedDeletionTicket ticket, Throwable error) {
        if (ticket == null || !ticket.isOwner() || ticket.hasLocalSuccess()) {
            // A follower rollback only retires its own join registration; the owner terminalizes
            // the shared attempt. A proof-local owner never reaches the wire and has no followers.
            return;
        }
        ManagedDeletion deletion = ticket.deletion();
        deletion.outcome().completeExceptionally(unwrapCompletion(error));
        deletion.ownSettlement().complete(null);
    }

    /**
     * Publishes one shared physical outcome inline, before the owner (or any participant) enters
     * its own pending/caller notification. The completer thread never runs an explicit follower's
     * settlement stage: those are dispatched to the common executor by {@link #releaseSandbox}, so
     * an inline continuation cannot block the owner. TTL participants only unblock their own
     * worker through {@code join}, which is safe outside the store lock.
     *
     * @param ticket owner ticket whose shared outcome must be published
     * @param error physical outcome, or {@code null} for success
     */
    private void completeManagedDeletion(ManagedDeletionTicket ticket, Throwable error) {
        if (ticket == null || !ticket.isOwner()) {
            return;
        }
        ManagedDeletion deletion = ticket.deletion();
        if (error == null) {
            deletion.outcome().complete(null);
        } else {
            deletion.outcome().completeExceptionally(unwrapCompletion(error));
        }
    }

    /**
     * Retires one settlement's relation to a shared deletion. Runs under the store lock after the
     * settlement's internal finish/rollback and before its pending barrier/caller notification.
     * The attempt leaves the lookup only when the last enrolled settlement retires, by identity.
     * The target invocation tail is not touched here: it is owned by the attempt's exposed
     * {@code invocationSettled} future, which completes after both the predecessor invocation and
     * the attempt's own wire-or-abort settlement.
     *
     * @param ticket relation installed before the handoff, or {@code null}
     */
    private void retireManagedDeletionRegistration(ManagedDeletionTicket ticket) {
        if (ticket == null) {
            return;
        }
        synchronized (store) {
            ManagedDeletion deletion = ticket.deletion();
            if (deletion.retire()) {
                managedDeletions.remove(deletion.key(), deletion);
            }
        }
    }

    private static CompletableFuture<Void> invokeProviderDelete(
            SandboxLifecycleProvider provider, String sandboxId) {
        return invokePhysicalDeletion(() -> provider.deleteSandbox(sandboxId));
    }

    private static CompletableFuture<Void> invokeLauncherDelete(SandboxLauncher launcher, String sandboxId) {
        return invokePhysicalDeletion(() -> launcher.delete(sandboxId));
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
        PublicDeletePreparation preparation = preparePublicDelete(target, record);
        if (preparation.busy != null) {
            return CompletableFuture.failedFuture(preparation.busy);
        }
        if (preparation.error != null) {
            return failedPublicDelete(target, preparation);
        }
        return runPublicDelete(target, sandboxId, launcherType, preparation);
    }

    private PublicDeletePreparation preparePublicDelete(PublicDeleteTarget target, SandboxRecord requested) {
        PublicDeletePreparation preparation = new PublicDeletePreparation();
        synchronized (store) {
            try {
                if (publicDeleteClaims.containsKey(target) || managedDeletionInFlight(target)) {
                    // A public claim or a committed managed release/TTL already owns this exact
                    // physical target. Fail busy before matching/detaching any provider and
                    // before any launcher fallback: the other settlement's outcome (and possible
                    // restore) must be observed, not raced.
                    preparation.busy = publicDeleteBusy(target.sandboxId(), requested.getBaseUrl());
                    return preparation;
                }
                Map<ProviderCacheKey, Object> matchedProviders = new LinkedHashMap<>();
                matchPublicDeleteProviders(target, target.sandboxId(), matchedProviders);
                // Pin the generation of every affected isolation scope before the entries are
                // detached. A release that starts afterwards must either observe the lived claim
                // or become visible through the changed epoch, never through a reclaimed zero.
                pinPublicDeleteOperations(matchedProviders.keySet(), preparation.operations);
                removeMatchedProviders(matchedProviders, preparation.removedProviders);
                preparation.deleter = findLifecycleDeleter(preparation.removedProviders).orElse(null);
                preparation.claim = new PublicDeleteClaim();
                publicDeleteClaims.put(target, preparation.claim);
                // The public API addresses a physical target even for a detached caller snapshot.
                // Only a caller naming a current managed generation can leave a managed receipt.
                boolean isCurrentInput = preparation.operations.values().stream().anyMatch(operation ->
                        operation.namesTarget(target) && store.matchesGeneration(operation.generation(), requested));
                if (isCurrentInput && preparation.deleter != null) {
                    preparation.operations.forEach((key, operation) -> {
                        if (operation.namesTarget(target)) {
                            preparation.claim.candidates.put(key, operation);
                        }
                    });
                }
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
            Object generation = current == null
                    ? null
                    : store.captureStoredGeneration(isolationKey, current);
            operations.put(isolationKey, new PublicDeleteOperation(
                    releaseEpoch,
                    generation,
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
        // The cleanup stage is internal: cancelling the caller-visible copy must not suppress the
        // provider restore or the claim/active-operation cleanup of a DELETE that is still on the
        // wire.
        CompletableFuture<Void> tracked = deletion.handle((unused, error) -> {
            settlePublicDelete(target, preparation, error);
            return null;
        });
        return tracked.copy();
    }

    private void settlePublicDelete(PublicDeleteTarget target, PublicDeletePreparation preparation, Throwable error) {
        Throwable cleanupError = null;
        try {
            if (error != null) {
                restorePublicDeleteProviders(
                        target, preparation.claim, preparation.removedProviders, preparation.operations);
            } else {
                recordConfirmedPublicDeletion(target, preparation.claim);
            }
        } catch (RuntimeException | Error failure) {
            cleanupError = failure;
        } finally {
            synchronized (store) {
                publicDeleteClaims.remove(target, preparation.claim);
            }
            finishPublicDeleteOperations(preparation.operations.keySet());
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
                    store.captureGeneration(current);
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
            store.captureGeneration(current.get());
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
            // This is a generation boundary even without a physical release. A provider acquisition
            // that validated the detached record must not install its stale endpoint into the new
            // generation merely because the status branch uses no pending-release barrier.
            releaseEpochs.merge(key, 1L, Long::sum);
            // The record this capability was bound to is gone. A new generation must not be able
            // to reach the old physical sandbox through it.
            retainedDeleters.remove(key);
            invalidatePublicDeleteProof(key, physicalTarget(current.get()));
            detachProviderCache(key);
            providerScopes.remove(key);
            savedProviderIds.remove(key);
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
            Optional<LaunchedSandbox> adopted;
            try {
                adopted = publishLaunchRecord(key, launched, launcherConfig, now, capturedEpoch);
            } catch (RuntimeException | Error publicationFailure) {
                return discardUncommittedLaunch(key, launched, config, publicationFailure);
            }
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

    private CompletableFuture<LaunchedSandbox> discardUncommittedLaunch(String key,
            LaunchedSandbox launched, SandboxGatewayConfig config, Throwable publicationFailure) {
        if (publicationFailure instanceof SandboxLifecycleProvider.PublicationTargetBusyException) {
            // Launcher compensation already owns this target. Even if its first DELETE has just
            // settled, this rejection must never reserve or issue another compensating DELETE.
            return CompletableFuture.failedFuture(publicationFailure);
        }
        String sandboxId = launched == null ? null : launched.sandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return CompletableFuture.failedFuture(publicationFailure);
        }
        PublicDeleteTarget launchedTarget = new PublicDeleteTarget(
                canonicalBaseUrl(launched.baseUrl()).orElse(null), sandboxId);
        Optional<PublicDeleteClaim> compensation = reserveUncommittedLaunchCleanup(key, launchedTarget);
        if (compensation.isEmpty()) {
            return CompletableFuture.failedFuture(publicationFailure);
        }
        PublicDeleteClaim cleanupClaim = compensation.orElseThrow();
        CompletableFuture<Void> cleanup;
        try {
            cleanup = discardLaunchedSandbox(key, launched, config);
        } catch (RuntimeException | Error cleanupFailure) {
            synchronized (store) {
                publicDeleteClaims.remove(launchedTarget, cleanupClaim);
            }
            LOGGER.warn("Could not start best-effort cleanup for uncommitted sandbox in isolationKey {}",
                    key, cleanupFailure);
            return CompletableFuture.failedFuture(publicationFailure);
        }
        // The reservation belongs to the internal physical cleanup, not to the caller-visible
        // failure future. Cancellation of that dependent future cannot release the target early.
        cleanup.whenComplete((unused, cleanupFailure) -> {
            synchronized (store) {
                publicDeleteClaims.remove(launchedTarget, cleanupClaim);
            }
        });
        return cleanup.handle((unused, cleanupFailure) -> {
            if (cleanupFailure != null) {
                LOGGER.warn("Best-effort cleanup for uncommitted sandbox in isolationKey {} failed",
                        key, cleanupFailure);
            }
            return null;
        }).thenCompose(unused -> CompletableFuture.failedFuture(publicationFailure));
    }

    /**
     * Atomically decides whether an uncommitted launch needs cleanup and reserves its target.
     * The claim is installed before the store lock is released, closing the check-to-DELETE race
     * with public deletion and with another publication of the same physical target.
     *
     * @param key isolation scope whose resident record may prove the launch committed
     * @param launchedTarget physical target created by the uncommitted launch
     * @return the reserved cleanup claim, or empty when this publication must not compensate
     */
    private Optional<PublicDeleteClaim> reserveUncommittedLaunchCleanup(
            String key, PublicDeleteTarget launchedTarget) {
        synchronized (store) {
            SandboxRecord resident;
            try {
                resident = store.get(key).orElse(null);
            } catch (RuntimeException | Error storeFailure) {
                LOGGER.warn("Skipping cleanup of possibly uncommitted sandbox {} for isolationKey {} "
                        + "because the resident record cannot be read", launchedTarget.sandboxId(), key,
                        storeFailure);
                return Optional.empty();
            }
            if (launchedTarget.equals(physicalTarget(resident))) {
                // The write may have failed after committing. Never delete the target now resident
                // at this key merely because its publication reported a failure.
                return Optional.empty();
            }
            if (publicDeleteClaims.containsKey(launchedTarget)
                    || managedDeletionInFlight(launchedTarget)) {
                // A public, managed, or earlier compensation settlement already owns this target.
                return Optional.empty();
            }
            PublicDeleteClaim compensation = new PublicDeleteClaim(
                    PublicDeleteClaimKind.LAUNCHER_COMPENSATION);
            publicDeleteClaims.put(launchedTarget, compensation);
            return Optional.of(compensation);
        }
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
            if (launchedId != null && !launchedId.isBlank()) {
                PublicDeleteTarget launchedTarget = new PublicDeleteTarget(
                        canonicalBaseUrl(launched.baseUrl()).orElse(null), launchedId);
                PublicDeleteClaim targetClaim = publicDeleteClaims.get(launchedTarget);
                if (targetClaim != null && targetClaim.isLauncherCompensation()) {
                    // The failed earlier publication owns cleanup until its wire future settles.
                    // Reject this incarnation instead of publishing a live target into that DELETE.
                    // Ordinary public DELETE claims retain the established republication behavior.
                    throw publicationTargetBusy(launchedId, launched.baseUrl());
                }
            }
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
            // An ordinary launcher publication is a new target incarnation even when its id equals
            // the previous one, so it carries a fresh cohort marker. A pre-deployment launcher only
            // resolves configuration and never creates or recreates the physical sandbox, so its
            // pin stays an unmarked legacy alias of the canonical target.
            if (!"pre_deploy".equals(launcherConfig.getLauncherType())) {
                mintManagedDeletionCohort(record);
            }
            store.captureGeneration(record);
            store.set(key, record);
            invalidatePublicDeleteProof(key, physicalTarget(current));
            // A new generation replaces the record the retained capability was bound to. The
            // generation was committed above, so no fallible post-commit witness check is needed.
            retainedDeleters.remove(key);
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
                        providerConfig(config, new ProviderCacheKey(key, "discard"), providerRef,
                                new SandboxLifecycleProvider.ProviderScope()));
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
     * Capability probe used only for TTL owner election. It inspects the registered launcher class
     * instead of constructing one, so a candidate (especially a follower) never runs launcher
     * construction under the store lock. A missing/broken launcher is treated as incapable and
     * surfaces the real error only if it is elected anyway.
     *
     * @param record record whose launcher would perform a non-provider deletion
     * @return {@code true} when the registered launcher overrides the baseline no-op delete
     */
    private static boolean hasLauncherDeleteCapability(SandboxRecord record) {
        if (record.getSandboxId() == null || record.getSandboxId().isBlank()) {
            return false;
        }
        Class<? extends SandboxLauncher> launcherClass =
                SandboxRegistry.getLauncherCls(record.getLauncherType());
        if (launcherClass == null) {
            return false;
        }
        try {
            return launcherClass.getMethod("delete", String.class).getDeclaringClass()
                    != SandboxLauncher.class;
        } catch (NoSuchMethodException | RuntimeException exception) {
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
        List<AcceptedEvictionSlot> committed = new ArrayList<>();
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
                committed.add(slot);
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
        // Every committed removal is known before any owner is elected. Thus two aliases of the
        // same target and cohort in one batch share one invocation even when one of them has no
        // deletion capability: the real deleter is elected over the capability-less claim instead
        // of failing first and letting the peer retry or double-delete. Different cohorts of one
        // target are elected separately and their invocations are sequenced by the target lane.
        assignManagedEvictions(committed);
    }

    /**
     * Groups committed eviction claims by canonical physical target and installs one shared
     * deletion per target. Runs under the store lock; no physical invocation or future completion
     * happens here. Participants are enrolled before their handoff can be delivered.
     *
     * @param committed slots whose exact record generation was verified as removed
     */
    private void assignManagedEvictions(List<AcceptedEvictionSlot> committed) {
        Map<ManagedDeletionKey, List<AcceptedEvictionSlot>> candidates = new LinkedHashMap<>();
        for (AcceptedEvictionSlot slot : committed) {
            EvictionClaim claim = slot.claim;
            PublicDeleteTarget target = physicalTarget(claim.deletionRecord());
            if (target == null) {
                // A blank id has no addressable target and never shares a physical deletion.
                continue;
            }
            if (claim.hasLocalProof()) {
                // The proof covers only this exact generation. Never let an unrelated or mixed
                // generation become a follower of a proof-only (no wire) attempt; this claim
                // settles exclusively and the target remains eligible for other settlements.
                ManagedDeletion deletion = localManagedDeletion(target, claim.cohort());
                enrollManagedDeletion(slot, deletion, true, true);
                continue;
            }
            ManagedDeletionKey key = new ManagedDeletionKey(target, claim.cohort());
            ManagedDeletion existing = managedDeletions.get(key);
            if (existing != null) {
                enrollManagedDeletion(slot, existing, false, false);
                continue;
            }
            candidates.computeIfAbsent(key, unused -> new ArrayList<>()).add(slot);
        }
        for (Map.Entry<ManagedDeletionKey, List<AcceptedEvictionSlot>> entry : candidates.entrySet()) {
            List<AcceptedEvictionSlot> groupSlots = entry.getValue();
            AcceptedEvictionSlot owner = electManagedDeletionOwner(groupSlots);
            ManagedDeletionKey key = entry.getKey();
            ManagedDeletion deletion = newManagedDeletionLocked(key.target(), key.cohort());
            managedDeletions.put(key, deletion);
            for (AcceptedEvictionSlot slot : groupSlots) {
                enrollManagedDeletion(slot, deletion, slot == owner, false);
            }
        }
    }

    private void enrollManagedDeletion(AcceptedEvictionSlot slot, ManagedDeletion deletion,
            boolean isOwner, boolean hasLocalSuccess) {
        EvictionClaim claim = slot.claim;
        slot.managedDeletion = enrollManagedDeletion(deletion, isOwner, hasLocalSuccess);
        registerManagedDeletionTarget(claim.isolationKey(), claim.deletionRecord(), claim.completion());
    }

    /**
     * Elects the claim that can really reach the remote target. A lifecycle provider (or a
     * retained provider capability) wins over a launcher that only overrides {@code delete}, and
     * both win over a record with no deletion capability at all.
     *
     * @param slots claims sharing one canonical target
     * @return the slot whose settlement owns the single physical invocation
     */
    private static AcceptedEvictionSlot electManagedDeletionOwner(List<AcceptedEvictionSlot> slots) {
        AcceptedEvictionSlot owner = slots.get(0);
        int ownerRank = evictionCapabilityRank(owner.claim);
        for (AcceptedEvictionSlot candidate : slots) {
            int rank = evictionCapabilityRank(candidate.claim);
            if (rank > ownerRank) {
                owner = candidate;
                ownerRank = rank;
            }
        }
        return owner;
    }

    private static int evictionCapabilityRank(EvictionClaim claim) {
        if (claim.capabilityError() != null) {
            return -1;
        }
        if (claim.deleter() != null) {
            return 2;
        }
        return claim.canLauncherDelete() ? 1 : 0;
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
        Optional<SandboxRecord> current = revalidateEvictionCandidate(key, now, idleTtl);
        if (current.isEmpty()) {
            return false;
        }
        return claimAcceptedEviction(key, current.get(), slot, claimResults);
    }

    /**
     * Re-checks an accepted key after its worker slot was acquired, while the store lock is held.
     *
     * @param key isolation scope accepted for eviction
     * @param now timestamp of this sweep
     * @param idleTtl idle timeout in seconds applied to the candidate
     * @return the still-eligible current record, or empty when another owner took the key
     */
    private Optional<SandboxRecord> revalidateEvictionCandidate(String key, double now, int idleTtl) {
        Optional<SandboxRecord> current = store.get(key);
        if (current.isEmpty()
                || now - current.get().getLastUsedTs() <= idleTtl
                || pendingReleases.containsKey(key)
                || publicDeleteInFlight(current.get())) {
            return Optional.empty();
        }
        return current;
    }

    /**
     * Builds and registers one eviction claim for a still-current record.
     *
     * @param key isolation scope accepted for eviction
     * @param record record confirmed eligible and still current
     * @param slot accepted execution slot that receives the claim
     * @param claimResults per-claim futures that settle with the batch
     * @return {@code true} when the claim was installed for the worker
     */
    private boolean claimAcceptedEviction(String key, SandboxRecord record,
            AcceptedEvictionSlot slot, List<CompletableFuture<Void>> claimResults) {
        // Freeze the deletion inputs while the exact generation is still resident. The record
        // object itself may be shared with another alias that mutates it after this claim was
        // accepted, so grouping, registration and the eventual wire call use this snapshot.
        SandboxRecord deletionRecord = copyRecord(record);
        PublicDeleteTarget target = physicalTarget(deletionRecord);
        Object cohort = target == null ? null : cohortForRecord(deletionRecord);
        boolean hasLocalProof = target != null && hasConfirmedDeletion(key, target, record);
        boolean isJoiningExisting = target != null
                && managedDeletions.containsKey(new ManagedDeletionKey(target, cohort));
        Map<ProviderCacheKey, Object> removedProviders = detachProviderCache(key);
        RecordDeleter retained = takeRetainedDeleter(key);
        EvictionClaim claim;
        try {
            if (hasLocalProof || isJoiningExisting) {
                // A follower never runs the physical invocation, and a proof-covered generation does
                // not need one either. Do not evaluate provider SPI getters (or construct a launcher)
                // for either case; the detached retained capability is validated here rather than in
                // the detach helper, then kept for a failed outcome's retry.
                RecordDeleter validatedRetained = effectiveDeleter(
                        key, record, retained, Optional.empty()).orElse(null);
                claim = new EvictionClaim(key, record, deletionRecord, cohort, removedProviders,
                        Optional.empty(), validatedRetained, retained, false, null, hasLocalProof,
                        new CompletableFuture<>());
            } else {
                claim = resolveEvictionClaim(key, record, deletionRecord, removedProviders, retained);
            }
        } catch (RuntimeException | Error error) {
            // Claim construction must remain atomic with detachment. A witness failure in the
            // proof/join fast path becomes this claim's physical failure instead of escaping before
            // pending/slot ownership exists. The raw retained candidate is restoration state only.
            claim = new EvictionClaim(key, record, deletionRecord, cohort, removedProviders,
                    Optional.empty(), null, retained, false, error, hasLocalProof,
                    new CompletableFuture<>());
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

    private EvictionClaim resolveEvictionClaim(String key, SandboxRecord record,
            SandboxRecord deletionRecord, Map<ProviderCacheKey, Object> removedProviders,
            RecordDeleter retained) {
        Optional<SandboxLifecycleProvider> provider;
        RecordDeleter deleter;
        boolean canLauncherDelete;
        Throwable capabilityError = null;
        try {
            provider = findLifecycleProviderForRelease(removedProviders.values(), deletionRecord);
            deleter = effectiveDeleter(key, record, retained, provider).orElse(null);
            canLauncherDelete = deleter == null && hasLauncherDeleteCapability(deletionRecord);
        } catch (RuntimeException | Error error) {
            // One alias's broken SPI getter must not abort the whole sweep or prevent a
            // usable peer from being elected. The claim still carries its detached providers
            // and retained capability, so a shared failure restores them and a lone claim
            // keeps the established error-and-retry semantics.
            provider = Optional.empty();
            deleter = null;
            canLauncherDelete = false;
            capabilityError = error;
        }
        return new EvictionClaim(key, record, deletionRecord, cohortForRecord(deletionRecord),
                removedProviders, provider, deleter, retained, canLauncherDelete, capabilityError, false,
                new CompletableFuture<>());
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
            settleEvictionClaim(claim, slot.result, slot.managedDeletion);
        } catch (RuntimeException | Error error) {
            slot.result.completeExceptionally(error);
        } finally {
            if (hasInterrupted) {
                InterruptSignals.restoreCurrentThread();
            }
        }
    }

    /**
     * Performs the complete settlement of one committed claim on its own worker: one shared (or
     * ungrouped) physical DELETE, claim-owner state settlement under the store lock, pending
     * notification, then batch result. A participant never invokes the remote deletion itself; it
     * observes the elected owner's physical outcome and restores only its own record/providers on
     * failure.
     *
     * @param claim committed eviction claim whose physical deletion is settled
     * @param result per-claim future reported to the sweep batch
     * @param managedDeletion shared-deletion relation installed before the handoff, or {@code null}
     */
    private void settleEvictionClaim(EvictionClaim claim, CompletableFuture<Void> result,
            ManagedDeletionTicket managedDeletion) {
        Throwable physicalError = null;
        ReleaseSettlement settlement = ReleaseSettlement.forEviction(claim, managedDeletion);
        try {
            CompletableFuture<Void> deletion =
                    runManagedDeletionFromDedicatedWorker(managedDeletion,
                            () -> claim.capabilityError() != null
                                    ? CompletableFuture.failedFuture(claim.capabilityError())
                                    : releaseRecord(settlement, claim.lifecycleProvider()));
            try {
                deletion.join();
            } catch (CompletionException | CancellationException exception) {
                physicalError = unwrapCompletion(exception);
            } catch (RuntimeException exception) {
                physicalError = exception;
            }
        } finally {
            ReleaseDisposition disposition = ReleaseDisposition.terminal(null);
            try {
                disposition = finishRelease(settlement, physicalError);
            } catch (RuntimeException | Error finishError) {
                // finishRelease normally carries store failures in its disposition. Preserve a
                // fail-closed parked fallback if an unexpected failure escapes that boundary.
                disposition = ReleaseDisposition.parked(
                        ReleaseRetryPlan.from(settlement, physicalError == null), finishError);
            } finally {
                try {
                    // Keep the attempt joinable through this claim's internal finish and retire
                    // it before exposing a retry or notifying the terminal pending barrier.
                    retireManagedDeletionRegistration(managedDeletion);
                } finally {
                    if (disposition.isParked()) {
                        exposeReleaseRetryPlan(disposition.retryPlan());
                    } else {
                        claim.completion().complete(null);
                    }
                }
            }
            Throwable outcome = physicalError != null ? physicalError : disposition.error();
            if (outcome == null) {
                result.complete(null);
            } else {
                result.completeExceptionally(outcome);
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
        private ManagedDeletionTicket managedDeletion;
    }

    private record EvictionClaim(String isolationKey, SandboxRecord record,
            SandboxRecord deletionRecord, Object cohort,
            Map<ProviderCacheKey, Object> removedProviders,
            Optional<SandboxLifecycleProvider> lifecycleProvider,
            RecordDeleter deleter,
            RecordDeleter retainedDeleter,
            boolean canLauncherDelete,
            Throwable capabilityError,
            boolean hasLocalProof,
            CompletableFuture<Void> completion) {
    }

    private record DetachedRelease(SandboxRecord record, SandboxRecord deletionRecord,
            RecordDeleter retainedDeleter, Object cohort) {
    }

    private record ReleasePreparation(CompletableFuture<GatewayResponse> earlyResponse,
            ReleaseSettlement settlement,
            Optional<SandboxLifecycleProvider> provider,
            Throwable error,
            CompletableFuture<Void> completion,
            ManagedDeletionTicket managedDeletion,
            ReleaseRetryPlan retryPlan) {

        static ReleasePreparation busy(SandboxRecord record) {
            return early(errorResponse(
                    publicDeleteBusy(record.getSandboxId(), record.getBaseUrl()).getMessage(),
                    Boolean.FALSE));
        }

        static ReleasePreparation notFound() {
            return early(errorResponse("Sandbox record not found", Boolean.FALSE));
        }

        static ReleasePreparation retryRequired() {
            return early(errorResponse(
                    "Sandbox physical deletion is unresolved; retry with delete", Boolean.FALSE));
        }

        static ReleasePreparation idempotent() {
            return early(successResponse(Boolean.TRUE));
        }

        static ReleasePreparation early(GatewayResponse response) {
            return new ReleasePreparation(CompletableFuture.completedFuture(response), null,
                    Optional.empty(), null, null, null, null);
        }

        static ReleasePreparation detached(ReleaseSettlement settlement,
                Optional<SandboxLifecycleProvider> provider) {
            return new ReleasePreparation(null, settlement, provider, null, null, null, null);
        }

        static ReleasePreparation failed(Throwable error, CompletableFuture<Void> completion,
                ManagedDeletionTicket managedDeletion, ReleaseRetryPlan retryPlan) {
            return new ReleasePreparation(null, null, Optional.empty(), error, completion,
                    managedDeletion, retryPlan);
        }
    }

    /** Original inputs of a release preparation that must be rolled back after a failure. */
    private record ReleaseRollback(String isolationKey, DetachedRelease detached, String onStop,
            Map<ProviderCacheKey, Object> removedProviders,
            CompletableFuture<Void> expectedPending, ManagedDeletionTicket managedDeletion,
            RecordDeleter effectiveDeleter) {
    }

    private record ReleaseRollbackOutcome(Throwable error, ReleaseRetryPlan retryPlan) {
    }

    private record ReleaseSettlement(String isolationKey, SandboxRecord record,
            SandboxRecord deletionRecord, String onStop,
            RecordDeleter deleter, RecordDeleter rawRetainedDeleter,
            Map<ProviderCacheKey, Object> removedProviders,
            CompletableFuture<Void> completion, ManagedDeletionTicket managedDeletion,
            boolean isPhysicalRelease, ReleaseRetryPlan retryPlan) {

        static ReleaseSettlement forEviction(EvictionClaim claim, ManagedDeletionTicket managedDeletion) {
            return new ReleaseSettlement(claim.isolationKey(), claim.record(),
                    claim.deletionRecord(), "delete", claim.deleter(), claim.retainedDeleter(),
                    claim.removedProviders(), claim.completion(), managedDeletion, true, null);
        }
    }

    /**
     * Immutable physical-retry inputs retained while the original pending barrier is parked.
     * {@code deleter} is validated and getter-free; {@code rawRetainedDeleter} is restoration-only
     * state and must be revalidated against the original record before it can be restored.
     */
    private record ReleaseRetryPlan(String isolationKey, SandboxRecord record,
            SandboxRecord deletionRecord, String onStop, Object cohort,
            Map<ProviderCacheKey, Object> removedProviders, RecordDeleter deleter,
            RecordDeleter rawRetainedDeleter, CompletableFuture<Void> completion, Object recordGeneration,
            boolean hasPhysicalDeletionSucceeded, CompletableFuture<Void> physicalOutcome) {

        ReleaseRetryPlan {
            removedProviders = new LinkedHashMap<>(removedProviders);
        }

        static ReleaseRetryPlan from(ReleaseSettlement settlement, Object restoreGeneration,
                boolean hasCurrentAttemptSucceeded) {
            boolean hasPhysicalSuccess = hasCurrentAttemptSucceeded
                    || (settlement.retryPlan() != null
                            && settlement.retryPlan().hasPhysicalDeletionSucceeded())
                    || (settlement.managedDeletion() != null
                            && settlement.managedDeletion().hasLocalSuccess());
            return new ReleaseRetryPlan(settlement.isolationKey(), settlement.record(),
                    settlement.deletionRecord(), settlement.onStop(),
                    cohortForRecord(settlement.deletionRecord()), settlement.removedProviders(),
                    settlement.deleter(), settlement.rawRetainedDeleter(), settlement.completion(),
                    restoreGeneration, hasPhysicalSuccess, null);
        }

        static ReleaseRetryPlan from(ReleaseSettlement settlement, boolean hasCurrentAttemptSucceeded) {
            Object generation = settlement.retryPlan() == null
                    ? null
                    : settlement.retryPlan().recordGeneration();
            return from(settlement, generation, hasCurrentAttemptSucceeded);
        }

        ReleaseRetryPlan withPhysicalDeletionSucceeded() {
            if (hasPhysicalDeletionSucceeded && physicalOutcome == null) {
                return this;
            }
            return new ReleaseRetryPlan(isolationKey, record, deletionRecord, onStop, cohort,
                    removedProviders, deleter, rawRetainedDeleter, completion, recordGeneration, true, null);
        }

        ReleaseRetryPlan withPhysicalOutcome(CompletableFuture<Void> outcome) {
            if (hasPhysicalDeletionSucceeded || physicalOutcome == outcome) {
                return this;
            }
            return new ReleaseRetryPlan(isolationKey, record, deletionRecord, onStop, cohort,
                    removedProviders, deleter, rawRetainedDeleter, completion, recordGeneration, false, outcome);
        }

        ReleaseRetryPlan withoutPhysicalOutcome() {
            return withPhysicalOutcome(null);
        }
    }

    /** Internal settlement outcome: either expose a parked plan or remove/notify terminal state. */
    private record ReleaseDisposition(ReleaseRetryPlan retryPlan, Throwable error) {
        static ReleaseDisposition terminal(Throwable error) {
            return new ReleaseDisposition(null, error);
        }

        static ReleaseDisposition parked(ReleaseRetryPlan retryPlan, Throwable error) {
            return new ReleaseDisposition(Objects.requireNonNull(retryPlan), error);
        }

        boolean isParked() {
            return retryPlan != null;
        }
    }

    private record LauncherSnapshot(SandboxGatewayConfig config, String launcherType) {
    }

    private record PublicDeleteTarget(String baseUrl, String sandboxId) {
    }

    private record ProviderPublicationTargets(PublicDeleteTarget publicationTarget,
            PublicDeleteTarget previousTarget) {
    }

    /** Index key of one managed deletion: target plus the incarnation that owns it. */
    private record ManagedDeletionKey(PublicDeleteTarget target, Object cohort) {
    }

    /**
     * One physical target owned by a managed release/TTL settlement. {@code owner} is the
     * settlement's completion future and is compared by identity on removal.
     */
    private record ManagedDeletionTarget(PublicDeleteTarget target, Object owner) {
    }

    /**
     * One physical deletion shared by managed settlements of one canonical target and cohort.
     * {@code outcome} is published by the elected owner outside the store lock. The entry stays
     * registered until every enrolled settlement has finished (or rolled back) its own internal
     * release, so a late alias of the same incarnation can join an already-settled physical
     * outcome instead of starting another DELETE while the attempt is still active. A different
     * cohort of the same target has its own attempt, chained after {@code predecessor}.
     *
     * <p>{@code ownSettlement} is this attempt's always-normal wire-or-abort signal; the exposed
     * {@code invocationSettled} tail is the non-recursive composition of that signal with the
     * predecessor. A long chain of abandoned preparations therefore completes iteratively when
     * the oldest predecessor finally settles; no gateway-owned callback completes the next tail.</p>
     */
    private static final class ManagedDeletion {
        private final ManagedDeletionKey key;
        private final CompletableFuture<Void> predecessor;
        private final CompletableFuture<Void> ownSettlement;
        private final CompletableFuture<Void> invocationSettled;
        private final CompletableFuture<Void> outcome = new CompletableFuture<>();

        // Guarded by store. Number of enrolled settlements that have not retired their relation.
        private int registrations;

        ManagedDeletion(ManagedDeletionKey key, CompletableFuture<Void> predecessor,
                CompletableFuture<Void> ownSettlement) {
            this.key = key;
            this.predecessor = predecessor;
            this.ownSettlement = ownSettlement;
            this.invocationSettled = CompletableFuture.allOf(predecessor, ownSettlement);
        }

        ManagedDeletionKey key() {
            return key;
        }

        CompletableFuture<Void> predecessor() {
            return predecessor;
        }

        CompletableFuture<Void> ownSettlement() {
            return ownSettlement;
        }

        CompletableFuture<Void> invocationSettled() {
            return invocationSettled;
        }

        CompletableFuture<Void> outcome() {
            return outcome;
        }

        void register() {
            registrations++;
        }

        boolean retire() {
            if (registrations > 0) {
                registrations--;
            }
            return registrations == 0;
        }
    }

    /**
     * A managed settlement's relation to one shared physical deletion. Only the owner runs the
     * physical invocation; participants observe the owner's outcome. {@code hasLocalSuccess} marks
     * a claim whose exact generation is already proven deleted, so the owner must not issue a wire
     * request either.
     */
    private record ManagedDeletionTicket(ManagedDeletion deletion, boolean isOwner,
            boolean hasLocalSuccess) {
    }

    /**
     * Proof that one stored record generation at one canonical physical target was already deleted
     * by a successful public helper call.
     */
    private record DeletionProof(PublicDeleteTarget target, Object generation) {
    }

    private enum PublicDeleteClaimKind {
        PUBLIC_REQUEST,
        LAUNCHER_COMPENSATION
    }

    private static final class PublicDeleteClaim {
        private final PublicDeleteClaimKind kind;

        // A publication invalidates its candidate under the store lock, even if it reuses the same ID.
        private final Map<String, PublicDeleteOperation> candidates = new LinkedHashMap<>();

        private PublicDeleteClaim() {
            this(PublicDeleteClaimKind.PUBLIC_REQUEST);
        }

        private PublicDeleteClaim(PublicDeleteClaimKind kind) {
            this.kind = kind;
        }

        private boolean isLauncherCompensation() {
            return kind == PublicDeleteClaimKind.LAUNCHER_COMPENSATION;
        }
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
    private record PublicDeleteOperation(long releaseEpoch, Object generation,
            String recordSandboxId, String recordBaseUrl) {
        boolean namesTarget(PublicDeleteTarget target) {
            return Objects.equals(recordSandboxId, target.sandboxId())
                    && Objects.equals(canonicalBaseUrl(recordBaseUrl).orElse(null), target.baseUrl());
        }
    }

    private record ProviderCacheKey(String isolationKey, String opType) {
    }

    private record SavedProviderIds(Object pausedGeneration, PublicDeleteTarget target, Map<String, String> ids) {
        boolean appliesTo(AbstractSandboxStore store, SandboxRecord record, SandboxEndpoint endpoint) {
            return record != null && (pausedGeneration == null || store.matchesGeneration(pausedGeneration, record))
                    && matchesEndpoint(record.getBaseUrl(), record.getSandboxId())
                    && matchesEndpoint(endpoint.baseUrl(), endpoint.sandboxId());
        }

        private boolean matchesEndpoint(String baseUrl, String id) {
            // keep may resolve an ID-less pre-deploy placeholder back to its confirmed resource.
            // A pause, or a replacement endpoint with an explicit physical ID, requires an exact target match.
            boolean isPlaceholderAfterKeep = pausedGeneration == null && (id == null || id.isBlank());
            return Objects.equals(target.baseUrl(), canonicalBaseUrl(baseUrl).orElse(null))
                    && (isPlaceholderAfterKeep || target.sandboxId().equals(id));
        }
    }

    /**
     * A physical deletion capability bound to one stored generation and physical target. The
     * generation witness comes from the store, so it survives serializing stores while a new
     * record with equal field values is still a different generation.
     */
    private final class RecordDeleter {

        private final String isolationKey;

        private final Object generation;

        private final PublicDeleteTarget target;

        private final SandboxDeleter deleter;

        private RecordDeleter(String isolationKey, Object generation, PublicDeleteTarget target,
                SandboxDeleter deleter) {
            this.isolationKey = isolationKey;
            this.generation = generation;
            this.target = target;
            this.deleter = deleter;
        }

        boolean matches(String key, SandboxRecord record) {
            // The store witness identifies the generation across reads and copies. The canonical
            // target additionally prevents a capability from acting on a record
            // whose id/base URL was replaced even when the witness is still resident.
            return record != null
                    && Objects.equals(isolationKey, key)
                    && store.matchesGeneration(generation, record)
                    && target.equals(physicalTarget(record));
        }

        CompletableFuture<Void> delete(String sandboxId) {
            return deleter.delete(sandboxId);
        }
    }

    private RecordDeleter recordDeleterFor(String key, SandboxRecord record, SandboxDeleter deleter) {
        PublicDeleteTarget target = physicalTarget(record);
        Object generation = store.captureGeneration(record);
        return new RecordDeleter(key, generation, target, deleter);
    }

    private RecordDeleter takeRetainedDeleter(String key) {
        // Capture ownership without invoking the store witness. The caller validates it only after
        // its pending/target registration and rollback path own the detached record context.
        return retainedDeleters.remove(key);
    }

    private Optional<RecordDeleter> effectiveDeleter(String key, SandboxRecord record,
            RecordDeleter retained, Optional<SandboxLifecycleProvider> provider) {
        RecordDeleter matchingRetained = retained != null && retained.matches(key, record)
                ? retained
                : null;
        if (provider.isPresent()) {
            if (record.getSandboxId() == null || record.getSandboxId().isBlank()) {
                return Optional.empty();
            }
            // The active provider owns the current lifecycle capability; any older paused
            // capability is discarded even if it happened to match the record id.
            return Optional.of(recordDeleterFor(key, record, provider.get()::deleteSandbox));
        }
        return Optional.ofNullable(matchingRetained);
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

    /**
     * Canonical physical target of a record, or {@code null} for an id-less placeholder that has
     * no addressable remote resource.
     *
     * @param record record whose physical target is derived
     * @return canonical (baseUrl, sandboxId) target, or {@code null} when the id is blank
     */
    private static PublicDeleteTarget physicalTarget(SandboxRecord record) {
        if (record == null) {
            return null;
        }
        String sandboxId = record.getSandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return null;
        }
        return new PublicDeleteTarget(canonicalBaseUrl(record.getBaseUrl()).orElse(null), sandboxId);
    }

    /**
     * Resolves the managed-deletion cohort of one record. The marker travels with the published
     * record and every metadata-preserving copy, so an alias keeps its cohort even after the
     * publishing key was removed. Raw legacy records and pre-deploy pin resolutions carry no
     * marker and use the canonical target itself, which every unobserved alias of that target
     * shares.
     *
     * @param record record whose cohort is resolved
     * @return the record's managed cohort marker, or its canonical target for legacy generations
     */
    private static Object cohortForRecord(SandboxRecord record) {
        Object marker = record == null
                ? null
                : record.getMetadata().get(MANAGED_DELETION_COHORT_METADATA);
        if (marker instanceof String cohort && !cohort.isBlank()) {
            return cohort;
        }
        return physicalTarget(record);
    }

    /**
     * Stamps a fresh managed-deletion cohort on one record about to be published as a new target
     * incarnation. Runs only for ordinary launcher publications, authoritative provider
     * publications and actual provider-id changes; pre-deploy pin resolution never mints.
     *
     * @param record record generation receiving the new incarnation cohort
     */
    private static void mintManagedDeletionCohort(SandboxRecord record) {
        record.getMetadata().put(MANAGED_DELETION_COHORT_METADATA, UUID.randomUUID().toString());
    }

    /**
     * Installs the single physical attempt of a new cohort. The attempt is indexed immediately so
     * every alias of the same cohort can join it, while its wire invocation is chained after the
     * previous attempt on the same target. Chaining happens through a future, never under the
     * store lock, so distinct cohorts of one target cannot overlap without serializing unrelated
     * targets.
     *
     * @param target canonical physical target
     * @param cohort target incarnation owning the attempt
     * @return owner attempt to enrol the first settlement on
     */
    private ManagedDeletion newManagedDeletionLocked(PublicDeleteTarget target, Object cohort) {
        CompletableFuture<Void> predecessor = targetInvocationTails.getOrDefault(
                target, CompletableFuture.completedFuture(null));
        ManagedDeletion deletion = new ManagedDeletion(
                new ManagedDeletionKey(target, cohort), predecessor, new CompletableFuture<>());
        CompletableFuture<Void> invocationSettled = deletion.invocationSettled();
        targetInvocationTails.put(target, invocationSettled);
        // The lane stays owned by this attempt until both its own wire-or-abort signal and the
        // predecessor settled. Removal is identity-guarded so a newer attempt that already
        // replaced the tail is never removed.
        invocationSettled.whenComplete((unused, error) -> {
            synchronized (store) {
                targetInvocationTails.remove(target, invocationSettled);
            }
        });
        return deletion;
    }

    /**
     * Creates an unindexed attempt for a generation already proven deleted. It performs no wire
     * request and never lets another cohort or generation join it.
     *
     * @param target canonical physical target already proven deleted
     * @param cohort target incarnation of the proven generation
     * @return exclusive local attempt
     */
    private static ManagedDeletion localManagedDeletion(PublicDeleteTarget target, Object cohort) {
        CompletableFuture<Void> settled = CompletableFuture.completedFuture(null);
        return new ManagedDeletion(new ManagedDeletionKey(target, cohort), settled, settled);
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
                        || operation.generation() == null
                        || !store.matchesGeneration(operation.generation(), current)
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

    /**
     * Records the successful provider-backed public DELETE against each affected stored
     * generation. The proof is written only while the same generation and target are still
     * resident, so it can never license a later replacement or republication. A launcher-only
     * fallback does not create a proof (no exact provider confirmed the target).
     *
     * @param target canonical physical target that was successfully deleted
     * @param claim owner of the wire DELETE and of the remaining unpublished receipts
     */
    private void recordConfirmedPublicDeletion(PublicDeleteTarget target, PublicDeleteClaim claim) {
        synchronized (store) {
            if (publicDeleteClaims.get(target) != claim) {
                return;
            }
            for (Map.Entry<String, PublicDeleteOperation> entry : claim.candidates.entrySet()) {
                String key = entry.getKey();
                PublicDeleteOperation operation = entry.getValue();
                if (pendingReleases.containsKey(key) || currentReleaseEpoch(key) != operation.releaseEpoch()) {
                    continue;
                }
                SandboxRecord current = store.get(key).orElse(null);
                if (current == null
                        || !store.matchesGeneration(operation.generation(), current)
                        || !target.equals(physicalTarget(current))) {
                    continue;
                }
                confirmedDeletions.put(key, new DeletionProof(target, operation.generation()));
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
        return new IllegalStateException(publicDeleteBusyMessage(sandboxId, baseUrl));
    }

    private static SandboxLifecycleProvider.PublicationTargetBusyException publicationTargetBusy(
            String sandboxId, String baseUrl) {
        return new SandboxLifecycleProvider.PublicationTargetBusyException(
                publicDeleteBusyMessage(sandboxId, baseUrl));
    }

    private static String publicDeleteBusyMessage(String sandboxId, String baseUrl) {
        return "Sandbox " + sandboxId + " at " + baseUrl
                + " is already being deleted; retry after the in-flight public delete completes";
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
        PublicDeleteTarget target = physicalTarget(record);
        if (target == null) {
            return;
        }
        managedDeletionTargets.put(isolationKey, new ManagedDeletionTarget(target, owner));
    }

    private ManagedDeletionTicket completedRetryManagedDeletion(ReleaseRetryPlan plan) {
        ManagedDeletion completed = localManagedDeletion(
                physicalTarget(plan.deletionRecord()), plan.cohort());
        return enrollManagedDeletion(completed, true, true);
    }

    private static boolean hasSuccessfulPhysicalOutcome(ManagedDeletionTicket ticket) {
        if (ticket == null) {
            return false;
        }
        CompletableFuture<Void> outcome = ticket.deletion().outcome();
        return outcome.isDone() && !outcome.isCompletedExceptionally();
    }

    private static ReleaseRetryPlan preservePhysicalOutcome(
            ReleaseRetryPlan plan, ManagedDeletionTicket ticket) {
        if (ticket == null) {
            return plan;
        }
        if (ticket.hasLocalSuccess() || hasSuccessfulPhysicalOutcome(ticket)) {
            return plan.withPhysicalDeletionSucceeded();
        }
        if (!ticket.isOwner()) {
            return plan.withPhysicalOutcome(ticket.deletion().outcome());
        }
        return plan;
    }

    private ManagedDeletionTicket registerFreshRetryManagedDeletion(ReleaseRetryPlan plan) {
        PublicDeleteTarget target = physicalTarget(plan.deletionRecord());
        if (target == null) {
            return null;
        }
        ManagedDeletionKey key = new ManagedDeletionKey(target, plan.cohort());
        ManagedDeletion existing = managedDeletions.get(key);
        if (existing != null && !existing.outcome().isCompletedExceptionally()) {
            // A live attempt, or one whose successful outcome is already published, remains the
            // authority for this exact cohort. Never displace it with a second owner invocation.
            registerManagedDeletionTarget(
                    plan.isolationKey(), plan.deletionRecord(), plan.completion());
            return enrollManagedDeletion(existing, false, false);
        }
        // Only an already-failed outcome permits a fresh owner. Preparation abandonment publishes
        // that failure before exposing its plan, and identity-guarded retirement cannot remove us.
        ManagedDeletion deletion = newManagedDeletionLocked(target, plan.cohort());
        managedDeletions.put(key, deletion);
        registerManagedDeletionTarget(
                plan.isolationKey(), plan.deletionRecord(), plan.completion());
        return enrollManagedDeletion(deletion, true, false);
    }

    /**
     * Attaches one physical release to the shared deletion of its canonical target. Runs under the
     * store lock. An existing attempt makes this claim a participant: it must never start a second
     * wire attempt, even when its own capability is present. Otherwise this claim owns the single
     * attempt, which is local when the exact stored generation is already proven deleted.
     *
     * @param isolationKey isolation scope whose release is being prepared
     * @param record original detached generation used for the store-generation proof
     * @param deletionRecord frozen target inputs captured at detach
     * @param cohort target incarnation captured when the record was detached
     * @param completion owner-scoped pending barrier
     * @return the claim's shared-deletion relation, or {@code null} for a blank id
     */
    private ManagedDeletionTicket registerReleaseManagedDeletion(String isolationKey,
            SandboxRecord record, SandboxRecord deletionRecord, Object cohort,
            CompletableFuture<Void> completion) {
        PublicDeleteTarget target = physicalTarget(deletionRecord);
        if (target == null) {
            return null;
        }
        // Reserve the frozen target before the first fallible generation/witness evaluation. A
        // rollback write failure can then park a plan that still excludes competing public DELETE.
        registerManagedDeletionTarget(isolationKey, deletionRecord, completion);
        if (hasConfirmedDeletion(isolationKey, target, record)) {
            // A proof covers only this exact generation. It must never turn an unrelated alias or
            // a replacement into a follower of a proof-only attempt, so this settlement owns an
            // exclusive local attempt that is not visible for enrolment.
            ManagedDeletion deletion = localManagedDeletion(target, cohort);
            return enrollManagedDeletion(deletion, true, true);
        }
        ManagedDeletionKey key = new ManagedDeletionKey(target, cohort);
        ManagedDeletion existing = managedDeletions.get(key);
        if (existing != null) {
            return enrollManagedDeletion(existing, false, false);
        }
        ManagedDeletion deletion = newManagedDeletionLocked(target, cohort);
        managedDeletions.put(key, deletion);
        return enrollManagedDeletion(deletion, true, false);
    }

    /**
     * Enrols one settlement in a shared attempt. Runs under the store lock; only here is the
     * registration lifetime extended. Enrolment against an already-completed physical outcome is
     * allowed until the last settlement retires its relation.
     *
     * @param deletion attempt to enrol on
     * @param isOwner whether this settlement owns the physical invocation
     * @param hasLocalSuccess whether this owner's exact generation is already proven deleted
     * @return ticket to retire exactly once after this settlement's internal finish/rollback
     */
    private ManagedDeletionTicket enrollManagedDeletion(ManagedDeletion deletion,
            boolean isOwner, boolean hasLocalSuccess) {
        deletion.register();
        return new ManagedDeletionTicket(deletion, isOwner, hasLocalSuccess);
    }

    /**
     * Checks the public-delete proof of one isolation scope against the exact stored generation
     * and canonical target. A replacement record or a republished target does not match.
     *
     * @param isolationKey isolation scope whose proof is checked
     * @param target canonical physical target the settlement would delete
     * @param record record generation the settlement detached
     * @return {@code true} when this exact generation and target were already physically deleted
     */
    private boolean hasConfirmedDeletion(String isolationKey, PublicDeleteTarget target,
            SandboxRecord record) {
        DeletionProof proof = confirmedDeletions.get(isolationKey);
        return proof != null
                && target.equals(proof.target())
                && store.matchesGeneration(proof.generation(), record);
    }

    /**
     * Revokes both a completed receipt and a pending public DELETE's right to write one.
     * Called under the store lock after a replacement or an authoritative publication.
     *
     * @param isolationKey isolation scope whose record changed
     * @param previous target the record named before the write
     */
    private void invalidatePublicDeleteProof(String isolationKey, PublicDeleteTarget previous) {
        confirmedDeletions.remove(isolationKey);
        PublicDeleteClaim pending = publicDeleteClaims.get(previous);
        if (pending != null) {
            pending.candidates.remove(isolationKey);
        }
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
        for (ManagedDeletionKey key : managedDeletions.keySet()) {
            if (key.target().equals(target)) {
                return true;
            }
        }
        for (ManagedDeletionTarget managed : managedDeletionTargets.values()) {
            if (managed.target().equals(target)) {
                return true;
            }
        }
        return false;
    }

    private SandboxGatewayConfig providerConfig(SandboxGatewayConfig config, ProviderCacheKey cacheKey,
            AtomicReference<Object> providerRef, SandboxLifecycleProvider.ProviderScope scope) {
        String isolationKey = cacheKey.isolationKey();
        Map<String, Object> params = config.getParams() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(config.getParams());
        params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        params.put(SandboxLifecycleProvider.SANDBOX_PROVIDER_SCOPE_PARAM, scope);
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
            for (Map.Entry<PublicDeleteTarget, PublicDeleteClaim> entry : publicDeleteClaims.entrySet()) {
                if (Objects.equals(entry.getKey().sandboxId(), sandboxId)
                        && entry.getValue().isLauncherCompensation()) {
                    // This no-discard fence precedes every store read, generation gate and fallible
                    // copy/witness operation. A provider's fallback URL may change while its cached
                    // client still uses the old backend, so compensation conservatively fences the
                    // same physical id regardless of which URL this publication currently reports.
                    throw publicationTargetBusy(sandboxId, entry.getKey().baseUrl());
                }
            }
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
            // copyRecord preserves the resident endpoint. Readback must use that exact committed
            // target, independently of a provider fallback URL used only to reach the backend.
            ProviderPublicationTargets publicationTargets = new ProviderPublicationTargets(
                    new PublicDeleteTarget(canonicalBaseUrl(current.getBaseUrl()).orElse(null), sandboxId),
                    physicalTarget(current));
            // Copy-on-write: a store that rejects the write before committing must leave the old
            // resident id, metadata and cohort untouched. Commit before running the real provider
            // action so a rejected write cannot expose B through local/shared publication callbacks.
            // An authoritative provider publication mints a new incarnation even for the same id.
            SandboxRecord published = copyRecord(current);
            published.setSandboxId(sandboxId);
            published.getMetadata().put(PROVIDER_PUBLISHED_ID_METADATA, sandboxId);
            mintManagedDeletionCohort(published);
            Object publicationGeneration = store.renewGeneration(published);
            try {
                store.set(isolationKey, published);
            } catch (RuntimeException | Error publicationFailure) {
                if (!hasCommittedProviderPublication(isolationKey, publicationGeneration,
                        publicationTargets.publicationTarget(), publicationFailure)) {
                    // A readable absent/different generation proves this B is not authoritative;
                    // preserve the exact write failure so the provider can compensate its own B.
                    throw publicationFailure;
                }
                // The exact fresh witness and target are resident. B is authoritative despite the
                // store's post-commit throw, so finish the deferred action and publication normally.
            }
            try {
                publishAction.run();
            } catch (RuntimeException | Error publicationFailure) {
                try {
                    store.set(isolationKey, current);
                } catch (RuntimeException | Error restoreFailure) {
                    // Restoration may have failed before or after committing. In either case no
                    // provider from the ambiguous shared generation may remain executable.
                    resetProviderGenerationAfterUnknownCommit(isolationKey);
                    throw new SandboxLifecycleProvider.PublicationCommitUnknownException(
                            "Provider sandbox publication restoration is unresolved for " + isolationKey,
                            publicationFailure, restoreFailure);
                }
                throw publicationFailure;
            }
            // A provider publication is authoritative: even when it resolves the same string id
            // again, the physical target was re-created after any earlier public-delete proof.
            // The old generation must not let the next managed release skip that deletion.
            invalidatePublicDeleteProof(isolationKey, publicationTargets.previousTarget());
            // The committed provider id is a known new generation; dropping the old retained
            // capability must not depend on a custom, fallible post-commit witness check.
            retainedDeleters.remove(isolationKey);
            return true;
        }
    }

    /**
     * Reads back the exact provider publication after its store write threw. Only the fresh
     * generation witness together with its canonical target proves commitment. A read or witness
     * failure is deliberately not treated as absence: the typed unknown-commit signal tells the
     * provider lane not to delete a physical B that may already be authoritative.
     *
     * @param isolationKey isolation scope whose resident record is read back
     * @param publicationGeneration fresh generation witness issued before the store write
     * @param publicationTarget canonical target expected for the committed publication
     * @param publicationFailure original store-write failure, retained as the primary cause
     * @return {@code true} only when the exact fresh generation and canonical target are resident
     */
    private boolean hasCommittedProviderPublication(String isolationKey, Object publicationGeneration,
            PublicDeleteTarget publicationTarget, Throwable publicationFailure) {
        try {
            SandboxRecord readback = store.get(isolationKey).orElse(null);
            return readback != null
                    && store.matchesGeneration(publicationGeneration, readback)
                    && Objects.equals(publicationTarget, physicalTarget(readback));
        } catch (RuntimeException | Error readbackFailure) {
            // The action has not run, so cached siblings can still share A even though B committed.
            // Reset the whole exact-key generation so the next request resolves the resident endpoint.
            resetProviderGenerationAfterUnknownCommit(isolationKey);
            throw new SandboxLifecycleProvider.PublicationCommitUnknownException(
                    "Provider sandbox publication commit status is unknown for " + isolationKey,
                    publicationFailure, readbackFailure);
        }
    }

    /**
     * Resets executable provider state after an ambiguous publication, while holding the store lock.
     *
     * @param isolationKey isolation scope whose provider generation must be reset
     */
    private void resetProviderGenerationAfterUnknownCommit(String isolationKey) {
        detachProviderCache(isolationKey);
        providerScopes.remove(isolationKey);
        savedProviderIds.remove(isolationKey);
        if (activeOperations.containsKey(isolationKey)) {
            // An acquisition that read A before choosing its scope must not install that stale scope.
            releaseEpochs.merge(isolationKey, 1L, Long::sum);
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
                PublicDeleteTarget previous = physicalTarget(record);
                // Filling or changing the physical id changes the target incarnation. Publish a
                // copy instead of mutating the resident record, so a rejected store write leaves
                // the old id, metadata and cohort intact. A no-op sync, timestamp write, pause or
                // failure restore never mints.
                SandboxRecord updated = copyRecord(record);
                updated.setSandboxId(sandboxId);
                mintManagedDeletionCohort(updated);
                store.renewGeneration(updated);
                store.set(isolationKey, updated);
                invalidatePublicDeleteProof(isolationKey, previous);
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

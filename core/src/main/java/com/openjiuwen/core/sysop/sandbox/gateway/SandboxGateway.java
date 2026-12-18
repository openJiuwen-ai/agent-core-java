/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.utils.IsolatedActions;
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

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Mirrors Python's {@code SandboxGateway} in
 * {@code openjiuwen/core/sys_operation/sandbox/gateway/gateway.py}.
 */
public class SandboxGateway {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final ObjectMapper HASH_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private static SandboxGateway instance;

    private final GatewayConfig config;

    private final AbstractSandboxStore store;

    // Guarded by store; tracks per-key active GenerationScope and cached providers.
    private final Map<String, KeyGeneration> keyGenerations = new HashMap<>();

    // Guarded by store; acquisition waits until physical release has finished.
    private final Map<String, CompletableFuture<Void>> pendingReleases = new LinkedHashMap<>();

    // Guarded by store; one process-local physical DELETE per full sandbox tuple.
    private final Map<PhysicalTuple, PhysicalDeleteFlight> physicalDeleteFlights = new LinkedHashMap<>();

    public SandboxGateway() {
        this(null, new InMemorySandboxStore());
    }

    public SandboxGateway(GatewayConfig config) {
        this(config, new InMemorySandboxStore());
    }

    SandboxGateway(GatewayConfig config, AbstractSandboxStore store) {
        this.config = config == null ? GatewayConfig.builder().build() : config;
        this.store = store;
        registerBuiltinLaunchers();
        registerBuiltinProviders();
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
        String isolationKey = request.getIsolationKey();
        return getOrCreateProviderEntry(config, isolationKey, request.getOpType())
                .thenCompose(entry -> invokeRequest(entry.provider(), request).thenApply(response -> {
                    syncProviderSandboxId(entry, isolationKey);
                    return response;
                }))
                .exceptionally(error -> errorResponse(rootCauseMessage(error), null));
    }

    public CompletableFuture<Flow.Publisher<?>> handleStreamRequest(
            SandboxGatewayConfig config,
            GatewayInvokeRequest request) {
        String isolationKey = request.getIsolationKey();
        return getOrCreateProviderEntry(config, isolationKey, request.getOpType())
                .thenCompose(entry -> invokeStreamRequest(entry.provider(), request).thenApply(stream -> {
                    syncProviderSandboxId(entry, isolationKey);
                    return stream;
                }));
    }

    CompletableFuture<Object> getOrCreateProvider(
            SandboxGatewayConfig config,
            String isolationKey,
            String opType) {
        return getOrCreateProviderEntry(config, isolationKey, opType).thenApply(ProviderEntry::provider);
    }

    private CompletableFuture<ProviderEntry> getOrCreateProviderEntry(
            SandboxGatewayConfig config,
            String isolationKey,
            String opType) {
        List<RetainedDelete> orphansToDelete = List.of();
        Optional<ProviderEntry> cachedHit = Optional.empty();
        CompletableFuture<Void> waitRelease = null;
        Throwable verifyFailure = null;
        synchronized (store) {
            CompletableFuture<Void> pendingRelease = pendingReleases.get(isolationKey);
            if (pendingRelease != null) {
                waitRelease = pendingRelease;
            } else {
                KeyGeneration generation = keyGenerations.get(isolationKey);
                if (generation != null && generation.isStoreVerificationRequired) {
                    IsolatedActions.IsolatedOutcome<List<RetainedDelete>> outcome =
                            IsolatedActions.callIsolated(() -> reconcileUncertainGenerationLocked(isolationKey));
                    if (outcome.hasFailure()) {
                        verifyFailure = outcome.failure();
                    } else {
                        orphansToDelete = outcome.value();
                    }
                }
                if (verifyFailure == null) {
                    KeyGeneration verified = keyGenerations.get(isolationKey);
                    cachedHit = verified == null ? Optional.empty() : verified.provider(opType);
                }
            }
        }
        deleteOrphansBestEffort(orphansToDelete);
        if (verifyFailure instanceof Error err) {
            throw err;
        }
        if (verifyFailure != null) {
            return CompletableFuture.failedFuture(verifyFailure);
        }
        if (waitRelease != null) {
            return waitRelease.thenCompose(unused -> getOrCreateProviderEntry(config, isolationKey, opType));
        }
        return cachedHit.isPresent()
                ? CompletableFuture.completedFuture(cachedHit.get())
                : getEndpointWithScope(config, isolationKey)
                        .thenCompose(resolved -> installOrReuseProvider(config, isolationKey, opType, resolved));
    }

    private CompletableFuture<ProviderEntry> installOrReuseProvider(
            SandboxGatewayConfig config,
            String isolationKey,
            String opType,
            ResolvedEndpoint resolved) {
        CallbackGate callbackGate = new CallbackGate(isolationKey, resolved.scope());
        SandboxLifecycleProvider.ProviderGenerationContext ctx =
                new SandboxLifecycleProvider.ProviderGenerationContext(isolationKey, resolved.scope(), callbackGate);
        Object provider = SandboxRegistry.createProvider(
                config.getLauncherConfig().getSandboxType(),
                opType,
                resolved.endpoint(),
                providerConfig(config, ctx, callbackGate));
        ProviderEntry candidate = new ProviderEntry(provider, resolved.scope());
        CompletableFuture<Void> waitPending;
        synchronized (resolved.scope()) {
            synchronized (store) {
                if (isScopeActiveLocked(isolationKey, resolved.scope()) && store.get(isolationKey).isPresent()) {
                    KeyGeneration current = keyGenerations.get(isolationKey);
                    ProviderEntry winner = current.putProviderIfAbsent(opType, candidate);
                    if (winner == candidate) {
                        Optional<Throwable> activationFailure = IsolatedActions.runIsolated(
                                () -> callbackGate.activateAndFlushLocked(provider));
                        if (activationFailure.isPresent()) {
                            try {
                                current.removeProviderIfSame(opType, candidate);
                            } finally {
                                callbackGate.deactivate();
                            }
                            rethrowActivationFailure(activationFailure.get());
                        }
                    } else {
                        callbackGate.deactivate();
                    }
                    return CompletableFuture.completedFuture(winner);
                }
                callbackGate.deactivate();
                waitPending = pendingReleases.get(isolationKey);
            }
        }
        // [G2] Discard provider constructed across a release or generation advance.
        if (waitPending != null) {
            return waitPending.thenCompose(unused -> getOrCreateProviderEntry(config, isolationKey, opType));
        }
        return getOrCreateProviderEntry(config, isolationKey, opType);
    }

    private static void rethrowActivationFailure(Throwable failure) {
        if (failure instanceof RuntimeException ex) {
            throw ex;
        }
        if (failure instanceof Error err) {
            throw err;
        }
        throw new IllegalStateException("Failed to activate sandbox provider", failure);
    }

    public CompletableFuture<GatewayResponse> getSandbox(SandboxCreateRequest request) {
        return getEndpoint(request.getConfig(), request.getIsolationKey())
                .thenApply(endpoint -> successResponse(endpoint))
                .exceptionally(error -> errorResponse(rootCauseMessage(error), null));
    }

    public CompletableFuture<GatewayResponse> releaseSandbox(String isolationKey, String onStop) {
        Map<SandboxLifecycleProvider, ProviderResolution> resolutionCache = new IdentityHashMap<>();
        while (true) {
            ReleaseCapture capture = captureReleaseGeneration(isolationKey);
            ReleasePreparation preparation = prepareRelease(isolationKey, onStop, capture, resolutionCache);
            if (preparation.shouldRetry()) {
                continue;
            }
            if (preparation.record() == null) {
                return missingSandboxRecordResponse(isolationKey, onStop, capture, preparation);
            }
            return startRelease(isolationKey, onStop, preparation);
        }
    }

    private ReleaseCapture captureReleaseGeneration(String isolationKey) {
        KeyGeneration capturedGeneration;
        boolean isGenerationCreated = false;
        synchronized (store) {
            capturedGeneration = keyGenerations.get(isolationKey);
            if (capturedGeneration == null) {
                capturedGeneration = ensureGeneration(isolationKey);
                isGenerationCreated = true;
            }
        }
        return new ReleaseCapture(capturedGeneration, capturedGeneration.scope, isGenerationCreated);
    }

    private ReleasePreparation prepareRelease(
            String isolationKey,
            String onStop,
            ReleaseCapture capture,
            Map<SandboxLifecycleProvider, ProviderResolution> resolutionCache) {
        synchronized (capture.scope()) {
            List<ProviderResolution> providerResolutions = resolveInstalledProviderResolution(
                    isolationKey, onStop, capture.scope(), resolutionCache);
            synchronized (store) {
                return prepareReleaseLocked(isolationKey, onStop, capture.scope(), providerResolutions);
            }
        }
    }

    private ReleasePreparation prepareReleaseLocked(
            String isolationKey,
            String onStop,
            SandboxLifecycleProvider.GenerationScope capturedScope,
            List<ProviderResolution> providerResolutions) {
        if (!isScopeCurrentForReleaseLocked(isolationKey, capturedScope)) {
            return new ReleasePreparation(null, new CompletableFuture<>(), Map.of(), DeleteLookup.EMPTY,
                    List.of(), true, providerResolutions);
        }
        Optional<SandboxRecord> removed = detachRecordForRelease(isolationKey);
        KeyGeneration generation = keyGenerations.get(isolationKey);
        if (removed.isEmpty()) {
            List<RetainedDelete> missingKeyOrphans = List.of();
            if (!pendingReleases.containsKey(isolationKey)
                    && generation != null && generation.isStoreVerificationRequired) {
                missingKeyOrphans = evictGenerationStateLocked(isolationKey, null, null, true);
            }
            return new ReleasePreparation(null, new CompletableFuture<>(), Map.of(), DeleteLookup.EMPTY,
                    missingKeyOrphans, false, providerResolutions);
        }
        SandboxRecord record = removed.get();
        CompletableFuture<Void> completion = new CompletableFuture<>();
        pendingReleases.put(isolationKey, completion);
        if (generation != null) {
            generation.isStoreVerificationRequired = false;
        }
        Map<String, ProviderEntry> removedProviders = generation == null ? Map.of() : generation.detachAllProviders();
        DeleteLookup deleteLookup = buildDeleteLookupLocked(record, onStop, generation, removedProviders);
        return new ReleasePreparation(record, completion, removedProviders, deleteLookup,
                List.of(), false, providerResolutions);
    }

    private CompletableFuture<GatewayResponse> missingSandboxRecordResponse(
            String isolationKey, String onStop, ReleaseCapture capture, ReleasePreparation preparation) {
        reclaimCreatedGenerationIfIdle(isolationKey, capture);
        List<RetainedDelete> missingKeyOrphans = preparation.missingKeyOrphans();
        if (!missingKeyOrphans.isEmpty()) {
            return chainOrphanDeletes(CompletableFuture.completedFuture(null), missingKeyOrphans, false)
                    .handle((unused, ignored) -> errorResponse("Sandbox record not found", Boolean.FALSE));
        }
        return CompletableFuture.completedFuture(errorResponse("Sandbox record not found", Boolean.FALSE));
    }

    private void reclaimCreatedGenerationIfIdle(String isolationKey, ReleaseCapture capture) {
        synchronized (store) {
            KeyGeneration current = keyGenerations.get(isolationKey);
            boolean shouldReclaimGeneration = !capture.isGenerationCreated()
                    || (current == capture.generation() && current.scope == capture.scope()
                    && !current.hasStoreRecord);
            if (shouldReclaimGeneration) {
                reclaimGenerationIfIdleLocked(isolationKey, false);
            }
        }
    }

    private CompletableFuture<GatewayResponse> startRelease(
            String isolationKey, String onStop, ReleasePreparation preparation) {
        ReleaseState state = new ReleaseState(
                isolationKey, preparation.record(), preparation.removedProviders(), onStop, preparation.completion(),
                preparation.deleteLookup().retained(), new AtomicReference<>(), new AtomicBoolean());
        return CompletableFuture.completedFuture(null)
                .thenCompose(unused -> resolveAndReleaseRecord(
                        state, preparation.deleteLookup(), preparation.providerResolutions()))
                .handle((unused, error) -> completeRelease(state, error))
                .copy();
    }

    private List<ProviderResolution> resolveInstalledProviderResolution(
            String isolationKey,
            String onStop,
            SandboxLifecycleProvider.GenerationScope capturedScope,
            Map<SandboxLifecycleProvider, ProviderResolution> resolutionCache) {
        if ("keep".equals(onStop)) {
            return List.of();
        }
        List<SandboxLifecycleProvider> installed = new ArrayList<>();
        synchronized (store) {
            if (pendingReleases.containsKey(isolationKey)) {
                return List.of();
            }
            KeyGeneration generation = keyGenerations.get(isolationKey);
            if (generation != null && generation.scope == capturedScope && !capturedScope.isInvalidated()) {
                collectLifecycleProviders(generation.providers, installed);
            }
        }
        List<ProviderResolution> resolved = new ArrayList<>(installed.size());
        for (SandboxLifecycleProvider provider : installed) {
            ProviderResolution resolution = resolutionCache.get(provider);
            if (resolution == null) {
                try {
                    resolution = new ProviderResolution(
                            provider, provider.getSandboxId(), provider.getSandboxBaseUrl(), null);
                } catch (RuntimeException | Error failure) {
                    resolution = new ProviderResolution(provider, null, null, failure);
                }
                resolutionCache.put(provider, resolution);
            }
            resolved.add(resolution);
        }
        return resolved;
    }

    private boolean isScopeCurrentForReleaseLocked(
            String isolationKey, SandboxLifecycleProvider.GenerationScope capturedScope) {
        KeyGeneration generation = keyGenerations.get(isolationKey);
        return generation != null && generation.scope == capturedScope && !capturedScope.isInvalidated();
    }

    private DeleteLookup buildDeleteLookupLocked(
            SandboxRecord record,
            String onStop,
            KeyGeneration generation,
            Map<String, ProviderEntry> removedProviders) {
        List<RetainedDelete> retained = generation == null ? List.of() : List.copyOf(generation.retainedDeletes);
        if ("keep".equals(onStop) || "pause".equals(onStop)) {
            return new DeleteLookup(retained, List.of(), List.of());
        }
        List<RetainedDelete> cleanupOrphans = generation == null
                ? List.of() : generation.cleanupRetainedExcluding(record.getSandboxId(), record.getBaseUrl());
        if (isNonBlank(record.getSandboxId())) {
            List<SandboxLifecycleProvider> ordered = new ArrayList<>();
            collectLifecycleProviders(removedProviders, ordered);
            collectActiveLifecycleProvidersLocked(ordered);
            return new DeleteLookup(retained, ordered, cleanupOrphans);
        }
        return new DeleteLookup(retained, List.of(), cleanupOrphans);
    }

    private GatewayResponse completeRelease(ReleaseState state, Throwable error) {
        Optional<Throwable> finishFailure;
        try {
            finishFailure = IsolatedActions.runIsolated(() -> finishRelease(state, error));
        } finally {
            state.completion().complete(null);
        }
        if (finishFailure.isPresent()) {
            Throwable failure = finishFailure.get();
            if (failure instanceof Error err) {
                throw err;
            }
            return errorResponse(rootCauseMessage(failure), Boolean.FALSE);
        }
        return error != null
                ? errorResponse(rootCauseMessage(error), Boolean.FALSE) : successResponse(Boolean.TRUE);
    }

    // Called while holding store, together with provider detachment and release registration.
    private Optional<SandboxRecord> detachRecordForRelease(String isolationKey) {
        if (pendingReleases.containsKey(isolationKey)) {
            return Optional.empty();
        }
        Optional<SandboxRecord> removed = store.hdel(isolationKey);
        if (removed.isPresent()) {
            KeyGeneration generation = keyGenerations.get(isolationKey);
            if (generation != null) {
                generation.hasStoreRecord = false;
            }
        }
        return removed;
    }

    private void finishRelease(ReleaseState state, Throwable error) {
        String isolationKey = state.isolationKey();
        boolean isPause = "pause".equals(state.onStop());
        boolean isKeep = "keep".equals(state.onStop());
        boolean isGenerationHandled = false;
        synchronized (store) {
            KeyGeneration generation = keyGenerations.get(isolationKey);
            try {
                if (error == null && isPause) {
                    state.record().setStatus(SandboxStatus.PAUSED);
                    state.record().setLastUsedTs(currentEpochSeconds());
                }
                boolean isRecordRestored = false;
                if ((error != null || isPause) && !state.primaryDeleteSucceeded().get()
                        && store.get(isolationKey).isEmpty()) {
                    store.set(isolationKey, state.record());
                    isRecordRestored = true;
                    if (generation != null) {
                        generation.hasStoreRecord = true;
                    }
                }
                updateGenerationOnReleaseLocked(generation, state, error, isRecordRestored);
                isGenerationHandled = true;
            } finally {
                if (!isGenerationHandled && generation != null) {
                    if (!state.primaryDeleteSucceeded().get()) {
                        retainRemovedLifecycleProviderForDelete(generation, state);
                        generation.isStoreVerificationRequired |= generation.hasCleanupClaims();
                    }
                    generation.advanceGeneration();
                }
                pendingReleases.remove(isolationKey, state.completion());
                if (error == null && !isPause && isGenerationHandled) {
                    reclaimGenerationIfIdleLocked(isolationKey, false);
                }
            }
        }
    }

    private void updateGenerationOnReleaseLocked(
            KeyGeneration generation,
            ReleaseState state,
            Throwable error,
            boolean isRecordRestored) {
        if (generation == null) {
            return;
        }
        if (error == null) {
            if ("pause".equals(state.onStop()) || "keep".equals(state.onStop())) {
                settleCurrentAndNoCleanupClaimsLocked(
                        generation, state.record().getSandboxId(), state.record().getBaseUrl());
                generation.isStoreVerificationRequired = generation.hasCleanupClaims();
                generation.advanceGenerationPreservingEvictionCleanup();
            } else {
                generation.settleReleaseSuccessClaims(
                        state.retainedSnapshot(), state.record().getSandboxId(), state.record().getBaseUrl());
                generation.isStoreVerificationRequired = generation.hasCleanupClaims();
                generation.advanceGeneration();
            }
        } else if (state.primaryDeleteSucceeded().get()) {
            generation.settleReleaseSuccessClaims(
                    state.retainedSnapshot(), state.record().getSandboxId(), state.record().getBaseUrl());
            generation.isStoreVerificationRequired = generation.hasCleanupClaims();
            generation.advanceGeneration();
        } else if (isRecordRestored) {
            generation.restoreProvidersIfSameScope(state.removedProviders());
            generation.isStoreVerificationRequired = generation.hasCleanupClaims();
        } else {
            retainRemovedLifecycleProviderForDelete(generation, state);
            generation.isStoreVerificationRequired |= generation.hasCleanupClaims();
            generation.advanceGeneration();
        }
    }

    private static void retainRemovedLifecycleProviderForDelete(
            KeyGeneration generation, ReleaseState state) {
        if (!isNonBlank(state.record().getSandboxId())) {
            return;
        }
        String sandboxId = state.record().getSandboxId();
        String baseUrl = state.record().getBaseUrl();
        boolean isCleanupRequired = "delete".equals(state.onStop());
        boolean isPrimaryAlreadyOwned = state.retainedSnapshot().stream()
                .anyMatch(claim -> claim.matches(sandboxId, baseUrl)
                        && (!isCleanupRequired || claim.isOrphanCleanupRequired()));
        if (isPrimaryAlreadyOwned) {
            return;
        }
        SandboxLifecycleProvider matched = state.matchedProvider().get();
        if (matched != null) {
            generation.addRetainedDelete(new RetainedDelete(
                    state.isolationKey(), matched, sandboxId, baseUrl, false, isCleanupRequired));
            return;
        }
        generation.retainAnyLifecycleProviderFrom(
                state.isolationKey(), state.removedProviders(), new PhysicalTuple(sandboxId, baseUrl),
                false, isCleanupRequired);
    }

    private CompletableFuture<Void> resolveAndReleaseRecord(
            ReleaseState state, DeleteLookup lookup, List<ProviderResolution> providerResolutions) {
        SandboxRecord record = state.record();
        String onStop = state.onStop();
        if ("keep".equals(onStop)) {
            return CompletableFuture.completedFuture(null);
        }
        if ("pause".equals(onStop)) {
            List<SandboxLifecycleProvider> frozenProviders = providerResolutions.stream()
                    .map(ProviderResolution::provider)
                    .toList();
            Optional<SandboxLifecycleProvider> provider = matchProviderOutsideLock(
                    record.getSandboxId(), record.getBaseUrl(), List.of(), frozenProviders, providerResolutions);
            if (provider.isPresent()) {
                return provider.get().stopSandbox(record.getSandboxId()).thenApply(ignored -> null);
            }
            return SandboxRegistry.createLauncher(record.getLauncherType()).pause(record.getSandboxId());
        }
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        if (isNonBlank(record.getSandboxId())) {
            Optional<SandboxLifecycleProvider> provider = matchProviderOutsideLock(
                    record.getSandboxId(), record.getBaseUrl(), lookup.retained(), lookup.providers(),
                    providerResolutions);
            provider.ifPresent(state.matchedProvider()::set);
            List<RetainedDelete> primaryClaims = lookup.retained().stream()
                    .filter(claim -> claim.matches(record.getSandboxId(), record.getBaseUrl()))
                    .toList();
            DeleteTarget target = new DeleteTarget(
                    new PhysicalTuple(record.getSandboxId(), record.getBaseUrl()),
                    provider.orElse(null), record.getLauncherType());
            chain = deletePhysically(target, primaryClaims, true)
                    .thenRun(() -> state.primaryDeleteSucceeded().set(true));
        } else {
            if (lookup.cleanupOrphans().isEmpty()) {
                // Preserve the blank custom-launcher callback without treating it as physical primary success.
                chain = SandboxRegistry.createLauncher(record.getLauncherType()).delete(record.getSandboxId());
            }
        }
        // Failed and short-circuit-skipped groups retain ownership under their original keys.
        return chainOrphanDeletes(chain, lookup.cleanupOrphans(), true);
    }

    public CompletableFuture<Void> pauseSandbox(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        if (sandboxId != null && !sandboxId.isBlank()) {
            Optional<SandboxLifecycleProvider> provider =
                    findLifecycleProvider(sandboxId, record.getBaseUrl());
            if (provider.isPresent()) {
                return provider.get().stopSandbox(sandboxId).thenApply(ignored -> null);
            }
        }
        SandboxLauncher launcher = SandboxRegistry.createLauncher(record.getLauncherType());
        return launcher.pause(sandboxId);
    }

    public CompletableFuture<Void> deleteSandbox(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        if (isNonBlank(sandboxId)) {
            List<RetainedDelete> retainedSnapshot = findMatchingRetainedDeletes(sandboxId, record.getBaseUrl());
            Optional<SandboxLifecycleProvider> provider = findLifecycleProvider(sandboxId, record.getBaseUrl());
            DeleteTarget target = new DeleteTarget(
                    new PhysicalTuple(sandboxId, record.getBaseUrl()),
                    provider.orElse(null), record.getLauncherType());
            return deletePhysically(target, retainedSnapshot, true)
                    .thenRun(() -> evictProvidersBySandboxId(sandboxId, record.getBaseUrl(), retainedSnapshot));
        }
        SandboxLauncher launcher = SandboxRegistry.createLauncher(record.getLauncherType());
        return launcher.delete(record.getSandboxId());
    }

    public CompletableFuture<SandboxEndpoint> getEndpoint(
            SandboxGatewayConfig config,
            String isolationKey) {
        return getEndpointWithScope(config, isolationKey).thenApply(ResolvedEndpoint::endpoint);
    }

    private CompletableFuture<ResolvedEndpoint> getEndpointWithScope(
            SandboxGatewayConfig config,
            String isolationKey) {
        SandboxLauncherConfig launcherConfig = Objects.requireNonNull(config.getLauncherConfig(), "launcherConfig");
        String launcherType = launcherConfig.getLauncherType();
        double now = currentEpochSeconds();

        Optional<SandboxRecord> cachedRecord;
        SandboxLifecycleProvider.GenerationScope capturedScope;
        ResolvedEndpoint runningEndpoint = null;
        List<RetainedDelete> orphansToDelete = List.of();
        synchronized (store) {
            CompletableFuture<Void> pendingRelease = pendingReleases.get(isolationKey);
            if (pendingRelease != null) {
                return pendingRelease.thenCompose(unused -> getEndpointWithScope(config, isolationKey));
            }
            // Read store before allocating KeyGeneration so a failing store.get never leaks an empty generation.
            cachedRecord = store.get(isolationKey);
            KeyGeneration generation = ensureGeneration(isolationKey);
            if (cachedRecord.isPresent()) {
                SandboxRecord record = cachedRecord.get();
                orphansToDelete = reconcileStorePresentLocked(isolationKey, record);
                capturedScope = generation.scope;
                if (record.getStatus() == SandboxStatus.RUNNING) {
                    record.setLastUsedTs(now);
                    runningEndpoint = new ResolvedEndpoint(
                            new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()), capturedScope);
                }
            } else {
                if (generation.isStoreVerificationRequired) {
                    orphansToDelete = evictGenerationStateLocked(isolationKey, null, null, false);
                }
                capturedScope = generation.scope;
                generation.inFlightCreates++;
            }
        }
        deleteOrphansBestEffort(orphansToDelete);

        if (runningEndpoint != null) {
            return CompletableFuture.completedFuture(runningEndpoint);
        }
        if (cachedRecord.isEmpty()) {
            return launchAndCommitForTrackedScope(isolationKey, now, config, capturedScope);
        }
        SandboxRecord nonRunning = cachedRecord.get();
        return resolveNonRunningEndpoint(new NonRunningResolveRequest(
                config, isolationKey, launcherType, nonRunning.getSandboxId(),
                nonRunning.getStatus(), now, capturedScope));
    }

    private CompletableFuture<ResolvedEndpoint> resolveNonRunningEndpoint(NonRunningResolveRequest req) {
        SandboxLauncher launcher = SandboxRegistry.createLauncher(req.launcherType());
        return launcher.checkStatus(req.expectedSandboxId()).thenCompose(realStatus -> {
            if (realStatus == SandboxStatus.RUNNING) {
                return commitResumedOrRunningRecord(req);
            }
            if (realStatus == SandboxStatus.PAUSED) {
                return launcher.resume(req.expectedSandboxId())
                        .thenCompose(unused -> commitResumedOrRunningRecord(req));
            }
            return handleStoppedRecord(req);
        });
    }

    private CompletableFuture<ResolvedEndpoint> commitResumedOrRunningRecord(NonRunningResolveRequest req) {
        Optional<ResolvedEndpoint> committed = Optional.empty();
        synchronized (req.capturedScope()) {
            synchronized (store) {
                Optional<SandboxRecord> currentOpt = activeCurrentRecordLocked(req);
                if (currentOpt.isPresent()) {
                    SandboxRecord current = currentOpt.get();
                    if (matchesSnapshot(current, req)) {
                        SandboxRecord updated = copyRecord(
                                current, current.getSandboxId(), SandboxStatus.RUNNING, req.now());
                        store.set(req.isolationKey(), updated);
                        KeyGeneration generation = keyGenerations.get(req.isolationKey());
                        if (generation != null) {
                            generation.hasStoreRecord = true;
                        }
                        committed = Optional.of(resolvedEndpoint(updated, req.capturedScope()));
                    } else {
                        committed = adoptRunningIfPresent(current, req.capturedScope());
                    }
                }
            }
        }
        return committed.isPresent()
                ? CompletableFuture.completedFuture(committed.get())
                : getEndpointWithScope(req.config(), req.isolationKey());
    }

    private CompletableFuture<ResolvedEndpoint> handleStoppedRecord(NonRunningResolveRequest req) {
        Optional<ResolvedEndpoint> adoptedWinner = Optional.empty();
        SandboxLifecycleProvider.GenerationScope nextScope = null;
        List<RetainedDelete> orphansToDelete = List.of();
        synchronized (req.capturedScope()) {
            synchronized (store) {
                Optional<SandboxRecord> currentOpt = activeCurrentRecordLocked(req);
                if (currentOpt.isPresent()) {
                    SandboxRecord current = currentOpt.get();
                    if (matchesSnapshot(current, req)) {
                        store.hdel(req.isolationKey());
                        orphansToDelete = evictGenerationStateLocked(req.isolationKey(), null, null, false);
                        KeyGeneration generation = keyGenerations.get(req.isolationKey());
                        generation.inFlightCreates++;
                        nextScope = generation.scope;
                    } else {
                        adoptedWinner = adoptRunningIfPresent(current, req.capturedScope());
                    }
                }
            }
        }
        deleteOrphansBestEffort(orphansToDelete);
        if (adoptedWinner.isPresent()) {
            return CompletableFuture.completedFuture(adoptedWinner.get());
        }
        return nextScope == null
                ? getEndpointWithScope(req.config(), req.isolationKey())
                : launchAndCommitForTrackedScope(req.isolationKey(), req.now(), req.config(), nextScope);
    }

    private Optional<SandboxRecord> activeCurrentRecordLocked(NonRunningResolveRequest req) {
        return isScopeActiveLocked(req.isolationKey(), req.capturedScope())
                ? store.get(req.isolationKey()) : Optional.empty();
    }

    private static boolean matchesSnapshot(SandboxRecord current, NonRunningResolveRequest req) {
        return Objects.equals(current.getSandboxId(), req.expectedSandboxId())
                && current.getStatus() == req.expectedStatus();
    }

    private static Optional<ResolvedEndpoint> adoptRunningIfPresent(
            SandboxRecord current, SandboxLifecycleProvider.GenerationScope scope) {
        return current.getStatus() == SandboxStatus.RUNNING
                ? Optional.of(resolvedEndpoint(current, scope)) : Optional.empty();
    }

    private static ResolvedEndpoint resolvedEndpoint(
            SandboxRecord record, SandboxLifecycleProvider.GenerationScope scope) {
        return new ResolvedEndpoint(new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()), scope);
    }

    CompletableFuture<LaunchedSandbox> createNewSandbox(String key, double now, SandboxGatewayConfig config) {
        SandboxLifecycleProvider.GenerationScope capturedScope;
        synchronized (store) {
            KeyGeneration generation = ensureGeneration(key);
            capturedScope = generation.scope;
            generation.inFlightCreates++;
        }
        return launchAndCommitForTrackedScope(key, now, config, capturedScope)
                .thenApply(resolved -> new LaunchedSandbox(
                        resolved.endpoint().baseUrl(), resolved.endpoint().sandboxId()));
    }

    private CompletableFuture<ResolvedEndpoint> launchAndCommitForTrackedScope(
            String key,
            double now,
            SandboxGatewayConfig config,
            SandboxLifecycleProvider.GenerationScope capturedScope) {
        CompletableFuture<Optional<ResolvedEndpoint>> attempt = CompletableFuture.completedFuture(null)
                .thenCompose(unused -> {
                    SandboxLauncherConfig launcherConfig =
                            Objects.requireNonNull(config.getLauncherConfig(), "launcherConfig");
                    String launcherType = launcherConfig.getLauncherType();
                    String configHash = computeContainerConfigHash(launcherConfig);
                    return evictIdle(now, config).thenCompose(evicted -> {
                        SandboxLauncher launcher = SandboxRegistry.createLauncher(launcherType);
                        return launcher.launch(launcherConfig, config.getTimeoutSeconds(), key)
                                .thenApply(launched -> {
                                    synchronized (capturedScope) {
                                        synchronized (store) {
                                            return commitLaunchedSandboxLocked(new LaunchCommitRequest(
                                                    key, now, config, configHash, launched, capturedScope));
                                        }
                                    }
                                });
                    });
                })
                .whenComplete((resolved, error) -> releaseInFlightCreate(key, capturedScope));
        return attempt.thenCompose(resolved -> resolved.isPresent()
                ? CompletableFuture.completedFuture(resolved.get())
                : getEndpointWithScope(config, key));
    }

    private void releaseInFlightCreate(String key, SandboxLifecycleProvider.GenerationScope capturedScope) {
        synchronized (store) {
            KeyGeneration generation = keyGenerations.get(key);
            if (generation == null || generation.scope != capturedScope) {
                return;
            }
            if (generation.inFlightCreates > 0) {
                generation.inFlightCreates--;
            }
            if (!generation.hasStoreRecord) {
                reclaimGenerationIfIdleLocked(key, false);
            }
        }
    }

    private Optional<ResolvedEndpoint> commitLaunchedSandboxLocked(LaunchCommitRequest req) {
        if (!isScopeActiveLocked(req.key(), req.capturedScope())) {
            return Optional.empty();
        }
        Optional<SandboxRecord> existing = store.get(req.key());
        KeyGeneration generation = keyGenerations.get(req.key());
        if (existing.isPresent()) {
            if (generation != null) {
                generation.hasStoreRecord = true;
            }
            return adoptRunningIfPresent(existing.get(), req.capturedScope());
        }
        SandboxLauncherConfig launcherConfig = req.config().getLauncherConfig();
        SandboxRecord record = new SandboxRecord(
                req.launched().sandboxId(), req.launched().baseUrl(), SandboxStatus.RUNNING,
                launcherConfig.getLauncherType(), launcherConfig.getSandboxType(), req.configHash());
        record.setLastUsedTs(req.now());
        store.set(req.key(), record);
        if (generation != null) {
            generation.hasStoreRecord = true;
        }
        return Optional.of(resolvedEndpoint(record, req.capturedScope()));
    }

    private static SandboxRecord copyRecord(
            SandboxRecord source, String sandboxId, SandboxStatus status, double lastUsedTs) {
        return new SandboxRecord(
                sandboxId, source.getBaseUrl(), status, source.getLauncherType(), source.getSandboxType(),
                source.getContainerConfigHash(), source.getCreatedTs(), lastUsedTs, source.getMetadata());
    }

    CompletableFuture<Void> evictIdle(double now, SandboxGatewayConfig config) {
        Integer idleTtl = config.getLauncherConfig().getIdleTtlSeconds();
        if (idleTtl == null) {
            return CompletableFuture.completedFuture(null);
        }
        List<SandboxRecord> expired;
        List<RetainedDelete> confirmedRetained = List.of();
        List<RetainedDelete> allRetained = List.of();
        List<SandboxLifecycleProvider> providerCandidates = List.of();
        synchronized (store) {
            expired = store.evictExpired(idleTtl, now);
            boolean hasUncertain = keyGenerations.values().stream()
                    .anyMatch(generation -> generation.isStoreVerificationRequired);
            if (!expired.isEmpty() || hasUncertain) {
                List<RetainedDelete> confirmed = new ArrayList<>();
                List<RetainedDelete> uncertain = new ArrayList<>();
                List<SandboxLifecycleProvider> candidates = new ArrayList<>();
                evictExpiredGenerationsLocked(confirmed, uncertain, candidates);
                if (expired.stream().anyMatch(record -> isNonBlank(record.getSandboxId()))) {
                    collectActiveLifecycleProvidersLocked(candidates);
                }
                confirmedRetained = confirmed;
                List<RetainedDelete> merged = new ArrayList<>(confirmed);
                merged.addAll(uncertain);
                allRetained = merged;
                providerCandidates = candidates;
            }
        }
        if (expired.isEmpty() && confirmedRetained.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return deleteEvictedTargets(expired, confirmedRetained, allRetained, providerCandidates);
    }

    private CompletableFuture<Void> deleteEvictedTargets(
            List<SandboxRecord> expired,
            List<RetainedDelete> confirmedRetained,
            List<RetainedDelete> allRetained,
            List<SandboxLifecycleProvider> providerCandidates) {
        List<RetainedDelete> pendingCleanup = new ArrayList<>(confirmedRetained);
        List<SandboxRecord> primarySequence = new ArrayList<>();
        Set<PhysicalTuple> primaryTuples = new HashSet<>();
        for (SandboxRecord record : expired) {
            if (!isNonBlank(record.getSandboxId())
                    || primaryTuples.add(new PhysicalTuple(record.getSandboxId(), record.getBaseUrl()))) {
                primarySequence.add(record);
            }
        }
        CompletableFuture<Void> primaryChain = CompletableFuture.completedFuture(null);
        for (SandboxRecord record : primarySequence) {
            primaryChain = primaryChain.thenCompose(unused -> {
                if (!isNonBlank(record.getSandboxId())) {
                    return SandboxRegistry.createLauncher(record.getLauncherType()).delete(record.getSandboxId());
                }
                List<RetainedDelete> primaryClaims = allRetained.stream()
                        .filter(claim -> claim.matches(record.getSandboxId(), record.getBaseUrl()))
                        .toList();
                pendingCleanup.removeIf(claim -> claim.matches(record.getSandboxId(), record.getBaseUrl()));
                return deleteEvictedRecord(record, allRetained, providerCandidates, primaryClaims);
            });
        }
        primaryChain = primaryChain.whenComplete((unused, error) -> {
            if (error != null) {
                restoreOrphansForRetry(pendingCleanup);
            }
        });
        return primaryChain.thenCompose(unused -> deleteOrphansSequentially(pendingCleanup, false));
    }

    private void evictExpiredGenerationsLocked(
            List<RetainedDelete> confirmedRetainedSink,
            List<RetainedDelete> uncertainRetainedSink,
            List<SandboxLifecycleProvider> providerSink) {
        List<String> candidates = new ArrayList<>();
        for (Map.Entry<String, KeyGeneration> entry : keyGenerations.entrySet()) {
            KeyGeneration generation = entry.getValue();
            boolean isEligible = generation.hasStoreRecord || generation.isStoreVerificationRequired;
            if (isEligible && !pendingReleases.containsKey(entry.getKey())) {
                candidates.add(entry.getKey());
            }
        }
        for (String key : candidates) {
            IsolatedActions.IsolatedOutcome<Optional<SandboxRecord>> outcome =
                    IsolatedActions.callIsolated(() -> store.get(key));
            if (outcome.hasFailure() && outcome.failure() instanceof Error err) {
                throw err;
            }
            if (outcome.hasFailure()) {
                KeyGeneration generation = keyGenerations.get(key);
                if (generation != null) {
                    uncertainRetainedSink.addAll(generation.retainedDeletes);
                    collectLifecycleProviders(generation.providers, providerSink);
                    generation.isStoreVerificationRequired = true;
                }
            } else if (Optional.ofNullable(outcome.value()).flatMap(record -> record).isEmpty()) {
                evictGenerationStateLocked(key, confirmedRetainedSink, providerSink, true);
            } else {
                SandboxRecord present = Optional.ofNullable(outcome.value()).flatMap(record -> record).orElseThrow();
                confirmedRetainedSink.addAll(reconcileStorePresentLocked(key, present));
            }
        }
    }

    private List<RetainedDelete> reconcileUncertainGenerationLocked(String isolationKey) {
        Optional<SandboxRecord> current = store.get(isolationKey);
        if (current.isPresent()) {
            return reconcileStorePresentLocked(isolationKey, current.get());
        }
        return evictGenerationStateLocked(isolationKey, null, null, true);
    }

    private List<RetainedDelete> reconcileStorePresentLocked(String isolationKey, SandboxRecord current) {
        KeyGeneration generation = ensureGeneration(isolationKey);
        generation.hasStoreRecord = true;
        generation.isStoreVerificationRequired = false;
        List<RetainedDelete> selected = new ArrayList<>();
        for (RetainedDelete claim : List.copyOf(generation.retainedDeletes)) {
            if (claim.matches(current.getSandboxId(), current.getBaseUrl()) || !claim.isOrphanCleanupRequired()) {
                settleAdoptedClaimLocked(claim);
            } else {
                selected.add(claim);
                generation.retainedDeletes.removeIf(candidate -> candidate == claim);
            }
        }
        return List.copyOf(selected);
    }

    private List<RetainedDelete> evictGenerationStateLocked(
            String key,
            List<RetainedDelete> retainedSink,
            List<SandboxLifecycleProvider> providerSink,
            boolean shouldReclaim) {
        KeyGeneration generation = keyGenerations.get(key);
        List<RetainedDelete> cleanupOrphans = List.of();
        if (generation != null) {
            cleanupOrphans = generation.cleanupRetainedExcluding(null, null);
            if (retainedSink != null) {
                retainedSink.addAll(cleanupOrphans);
            }
            generation.retainedDeletes.clear();
            Map<String, ProviderEntry> detached = generation.detachAllProviders();
            if (providerSink != null) {
                collectLifecycleProviders(detached, providerSink);
            }
            generation.hasStoreRecord = false;
            generation.isStoreVerificationRequired = false;
            generation.evictGeneration();
        }
        if (shouldReclaim) {
            reclaimGenerationIfIdleLocked(key, false);
        }
        return cleanupOrphans;
    }

    private CompletableFuture<Void> deleteEvictedRecord(
            SandboxRecord record,
            List<RetainedDelete> retainedCandidates,
            List<SandboxLifecycleProvider> providerCandidates,
            List<RetainedDelete> primaryClaims) {
        String sandboxId = record.getSandboxId();
        Optional<SandboxLifecycleProvider> provider = matchProviderOutsideLock(
                sandboxId, record.getBaseUrl(), retainedCandidates, providerCandidates);
        DeleteTarget target = new DeleteTarget(
                new PhysicalTuple(sandboxId, record.getBaseUrl()),
                provider.orElse(null), record.getLauncherType());
        return deletePhysically(target, primaryClaims, true);
    }

    private void syncProviderSandboxId(ProviderEntry entry, String isolationKey) {
        if (!(entry.provider() instanceof SandboxLifecycleProvider idProvider)) {
            return;
        }
        String sandboxId = idProvider.getSandboxId();
        if (isNonBlank(sandboxId)) {
            updateRecordSandboxId(isolationKey, entry.scope(), sandboxId);
        }
    }

    private List<RetainedDelete> findMatchingRetainedDeletes(String sandboxId, String baseUrl) {
        List<RetainedDelete> matching = new ArrayList<>();
        synchronized (store) {
            for (KeyGeneration generation : keyGenerations.values()) {
                for (RetainedDelete retained : generation.retainedDeletes) {
                    if (retained.matches(sandboxId, baseUrl)) {
                        matching.add(retained);
                    }
                }
            }
        }
        return List.copyOf(matching);
    }

    private Optional<SandboxLifecycleProvider> findLifecycleProvider(String sandboxId, String baseUrl) {
        if (!isNonBlank(sandboxId)) {
            return Optional.empty();
        }
        List<RetainedDelete> retained = new ArrayList<>();
        List<SandboxLifecycleProvider> active = new ArrayList<>();
        synchronized (store) {
            for (KeyGeneration generation : keyGenerations.values()) {
                retained.addAll(generation.retainedDeletes);
            }
            collectActiveLifecycleProvidersLocked(active);
        }
        return matchProviderOutsideLock(sandboxId, baseUrl, retained, active);
    }

    private void collectActiveLifecycleProvidersLocked(List<SandboxLifecycleProvider> sink) {
        for (KeyGeneration generation : keyGenerations.values()) {
            collectLifecycleProviders(generation.providers, sink);
        }
    }

    private static void collectLifecycleProviders(
            Map<String, ProviderEntry> entries, List<SandboxLifecycleProvider> sink) {
        for (ProviderEntry entry : entries.values()) {
            if (entry.provider() instanceof SandboxLifecycleProvider provider) {
                sink.add(provider);
            }
        }
    }

    private static Optional<SandboxLifecycleProvider> matchProviderOutsideLock(
            String sandboxId,
            String baseUrl,
            List<RetainedDelete> retained,
            List<SandboxLifecycleProvider> candidates) {
        return matchProviderOutsideLock(sandboxId, baseUrl, retained, candidates, List.of());
    }

    private static Optional<SandboxLifecycleProvider> matchProviderOutsideLock(
            String sandboxId,
            String baseUrl,
            List<RetainedDelete> retained,
            List<SandboxLifecycleProvider> candidates,
            List<ProviderResolution> providerResolutions) {
        if (!isNonBlank(sandboxId)) {
            return Optional.empty();
        }
        for (RetainedDelete entry : retained) {
            if (entry.matches(sandboxId, baseUrl)) {
                return Optional.of(entry.provider());
            }
        }
        for (SandboxLifecycleProvider provider : candidates) {
            ProviderResolution resolved = null;
            for (ProviderResolution resolution : providerResolutions) {
                if (resolution.provider() == provider) {
                    resolved = resolution;
                    break;
                }
            }
            String candidateId = resolved == null ? provider.getSandboxId() : resolved.sandboxIdOrThrow();
            String candidateBaseUrl = resolved == null ? provider.getSandboxBaseUrl() : resolved.baseUrl();
            if (Objects.equals(candidateId, sandboxId) && Objects.equals(candidateBaseUrl, baseUrl)) {
                return Optional.of(provider);
            }
        }
        return Optional.empty();
    }

    private void evictProvidersBySandboxId(
            String sandboxId, String baseUrl, List<RetainedDelete> retainedSnapshot) {
        if (!isNonBlank(sandboxId)) {
            return;
        }
        Map<String, List<RetainedDelete>> capturedByKey = new LinkedHashMap<>();
        for (RetainedDelete captured : retainedSnapshot) {
            capturedByKey.computeIfAbsent(captured.isolationKey(), ignored -> new ArrayList<>()).add(captured);
        }
        List<KeyProviderRef> matched = findMatchingProviderRefs(sandboxId, baseUrl);
        Set<String> settledKeys = new HashSet<>();
        synchronized (store) {
            for (KeyProviderRef ref : matched) {
                settleMatchedProviderLocked(ref, sandboxId, baseUrl, capturedByKey, settledKeys);
            }
            for (Map.Entry<String, List<RetainedDelete>> entry : capturedByKey.entrySet()) {
                settleCapturedClaimsLocked(entry, settledKeys);
            }
        }
    }

    private List<KeyProviderRef> findMatchingProviderRefs(String sandboxId, String baseUrl) {
        List<KeyProviderRef> snapshot = new ArrayList<>();
        synchronized (store) {
            for (Map.Entry<String, KeyGeneration> genEntry : keyGenerations.entrySet()) {
                for (ProviderEntry entry : genEntry.getValue().providers.values()) {
                    if (entry.provider() instanceof SandboxLifecycleProvider provider) {
                        snapshot.add(new KeyProviderRef(genEntry.getKey(), entry.scope(), provider));
                    }
                }
            }
        }
        return snapshot.stream()
                .filter(ref -> Objects.equals(ref.provider().getSandboxId(), sandboxId)
                        && Objects.equals(ref.provider().getSandboxBaseUrl(), baseUrl))
                .toList();
    }

    private void settleMatchedProviderLocked(
            KeyProviderRef ref,
            String sandboxId,
            String baseUrl,
            Map<String, List<RetainedDelete>> capturedByKey,
            Set<String> settledKeys) {
        KeyGeneration generation = keyGenerations.get(ref.isolationKey());
        if (generation == null || generation.scope != ref.scope()) {
            return;
        }
        IsolatedActions.IsolatedOutcome<Optional<SandboxRecord>> currentOutcome =
                IsolatedActions.callIsolated(() -> store.get(ref.isolationKey()));
        if (currentOutcome.hasFailure()) {
            return;
        }
        Optional<SandboxRecord> current = Optional.ofNullable(currentOutcome.value())
                .flatMap(record -> record);
        if (current.isPresent() && (!Objects.equals(current.get().getSandboxId(), sandboxId)
                || !Objects.equals(current.get().getBaseUrl(), baseUrl))) {
            return;
        }
        generation.detachAllProviders();
        List<RetainedDelete> captured = capturedByKey.get(ref.isolationKey());
        if (captured != null) {
            for (RetainedDelete retained : captured) {
                generation.retainedDeletes.removeIf(currentRetained -> currentRetained == retained);
            }
            settledKeys.add(ref.isolationKey());
        }
        refreshVerificationAfterSettlementLocked(ref.isolationKey());
        generation.evictGeneration();
        reclaimGenerationIfIdleLocked(ref.isolationKey(), true, true);
    }

    private void settleCapturedClaimsLocked(
            Map.Entry<String, List<RetainedDelete>> entry, Set<String> settledKeys) {
        String key = entry.getKey();
        if (!settledKeys.contains(key)) {
            KeyGeneration generation = keyGenerations.get(key);
            if (generation != null) {
                for (RetainedDelete retained : entry.getValue()) {
                    generation.retainedDeletes.removeIf(currentRetained -> currentRetained == retained);
                }
            }
            settledKeys.add(key);
        }
        refreshVerificationAfterSettlementLocked(key);
        reclaimGenerationIfIdleLocked(key, true, true);
    }

    private void refreshVerificationAfterSettlementLocked(String isolationKey) {
        KeyGeneration generation = keyGenerations.get(isolationKey);
        if (generation != null && !generation.hasCleanupClaims() && !hasFlightClaimsLocked(isolationKey)) {
            generation.isStoreVerificationRequired = false;
        }
    }

    private SandboxGatewayConfig providerConfig(
            SandboxGatewayConfig config,
            SandboxLifecycleProvider.ProviderGenerationContext ctx,
            Consumer<String> idCallback) {
        Map<String, Object> params = config.getParams() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(config.getParams());
        params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, ctx.isolationKey());
        params.put(SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM, ctx);
        params.put(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, idCallback);
        return SandboxGatewayConfig.builder()
                .isolation(config.getIsolation())
                .launcherConfig(config.getLauncherConfig())
                .timeoutSeconds(config.getTimeoutSeconds())
                .authHeaders(config.getAuthHeaders())
                .authQueryParams(config.getAuthQueryParams())
                .gatewayUrl(config.getGatewayUrl())
                .apiToken(config.getApiToken())
                .params(params)
                .build();
    }

    private SandboxLifecycleProvider.PublishOutcome publishManagedSandbox(
            SandboxLifecycleProvider.ProviderGenerationContext ctx,
            CallbackGate callbackGate,
            String newSandboxId,
            boolean isNewlyCreatedDynamic,
            Runnable localMemoryCommit) {
        if (ctx == null || !isNonBlank(newSandboxId)) {
            return SandboxLifecycleProvider.PublishOutcome.REJECTED;
        }
        synchronized (ctx.generationScope()) {
            List<RetainedDelete> orphansToDelete;
            synchronized (store) {
                if (!callbackGate.isActive || !Objects.equals(ctx.isolationKey(), callbackGate.isolationKey)
                        || ctx.generationScope() != callbackGate.scope
                        || !isScopeActiveLocked(ctx.isolationKey(), ctx.generationScope())) {
                    return SandboxLifecycleProvider.PublishOutcome.REJECTED;
                }
                IsolatedActions.IsolatedOutcome<Optional<SandboxRecord>> currentOutcome =
                        IsolatedActions.callIsolated(() -> store.get(ctx.isolationKey()));
                if (currentOutcome.hasFailure()) {
                    return SandboxLifecycleProvider.PublishOutcome.FAILED_NOT_COMMITTED;
                }
                Optional<SandboxRecord> current =
                        Optional.ofNullable(currentOutcome.value()).flatMap(record -> record);
                if (current.isEmpty()) {
                    return SandboxLifecycleProvider.PublishOutcome.REJECTED;
                }
                SandboxRecord record = current.get();
                if (!Objects.equals(record.getSandboxId(), newSandboxId)) {
                    SandboxRecord updated = copyRecord(
                            record, newSandboxId, record.getStatus(), record.getLastUsedTs());
                    Optional<Throwable> writeFailure =
                            IsolatedActions.runIsolated(() -> store.set(ctx.isolationKey(), updated));
                    if (writeFailure.isPresent()) {
                        return classifyStoreWriteFailureLocked(
                                record.getBaseUrl(), newSandboxId, isNewlyCreatedDynamic,
                                callbackGate, localMemoryCommit);
                    }
                }
                orphansToDelete = commitGenerationAfterPublishLocked(
                        ctx, record.getSandboxId(), record.getBaseUrl(), newSandboxId, localMemoryCommit);
            }
            deleteOrphansBestEffort(orphansToDelete);
            return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
        }
    }

    private List<RetainedDelete> commitGenerationAfterPublishLocked(
            SandboxLifecycleProvider.ProviderGenerationContext ctx,
            String previousRecordSandboxId,
            String previousRecordBaseUrl,
            String newSandboxId,
            Runnable localMemoryCommit) {
        List<RetainedDelete> orphans = new ArrayList<>();
        KeyGeneration generation = keyGenerations.get(ctx.isolationKey());
        if (generation != null) {
            generation.hasStoreRecord = true;
            generation.isStoreVerificationRequired = false;
            for (RetainedDelete claim : List.copyOf(generation.retainedDeletes)) {
                if (claim.matches(previousRecordSandboxId, previousRecordBaseUrl)
                        || claim.matches(newSandboxId, previousRecordBaseUrl)
                        || !claim.isOrphanCleanupRequired()) {
                    settleAdoptedClaimLocked(claim);
                } else {
                    orphans.add(claim);
                    generation.retainedDeletes.removeIf(candidate -> candidate == claim);
                }
            }
        }
        ctx.generationScope().setAuthoritativeSandboxId(newSandboxId);
        if (localMemoryCommit != null) {
            localMemoryCommit.run();
        }
        return List.copyOf(orphans);
    }

    private SandboxLifecycleProvider.PublishOutcome classifyStoreWriteFailureLocked(
            String baseUrl,
            String candidateSandboxId,
            boolean isNewlyCreatedDynamic,
            CallbackGate callbackGate,
            Runnable localMemoryCommit) {
        String isolationKey = callbackGate.isolationKey;
        IsolatedActions.IsolatedOutcome<Optional<SandboxRecord>> readBack =
                IsolatedActions.callIsolated(() -> store.get(isolationKey));
        boolean isConfirmedReadBack = false;
        if (!readBack.hasFailure()) {
            String persistedId = Optional.ofNullable(readBack.value())
                    .flatMap(record -> record)
                    .map(SandboxRecord::getSandboxId)
                    .orElse(null);
            if (!Objects.equals(persistedId, candidateSandboxId)) {
                return SandboxLifecycleProvider.PublishOutcome.FAILED_NOT_COMMITTED;
            }
            if (localMemoryCommit != null) {
                localMemoryCommit.run();
            }
            isConfirmedReadBack = localMemoryCommit != null;
        }
        KeyGeneration generation = keyGenerations.get(isolationKey);
        if (generation != null) {
            Optional<SandboxLifecycleProvider> publisher = callbackGate.lifecycleProviderLocked();
            if (publisher.isPresent()) {
                generation.addRetainedDelete(new RetainedDelete(
                        isolationKey, publisher.get(), candidateSandboxId, baseUrl,
                        isNewlyCreatedDynamic, isNewlyCreatedDynamic));
            } else {
                generation.retainAnyLifecycleProviderFrom(
                        isolationKey, generation.providers, new PhysicalTuple(candidateSandboxId, baseUrl),
                        isNewlyCreatedDynamic, isNewlyCreatedDynamic);
            }
            generation.detachAllProviders();
            generation.isStoreVerificationRequired |= isNewlyCreatedDynamic;
            if (isConfirmedReadBack) {
                generation.advanceGenerationPreservingEvictionCleanup();
            } else {
                generation.advanceGeneration();
            }
        }
        return SandboxLifecycleProvider.PublishOutcome.FAILED_UNKNOWN;
    }

    private void deleteOrphansBestEffort(List<RetainedDelete> orphans) {
        for (DeleteGroup group : groupCleanupClaims(orphans)) {
            RetainedDelete first = group.claims().get(0);
            DeleteTarget target = new DeleteTarget(group.tuple(), first.provider(), null);
            deletePhysically(target, group.claims(), false);
        }
    }

    private CompletableFuture<Void> chainOrphanDeletes(
            CompletableFuture<Void> initialChain,
            List<RetainedDelete> orphans,
            boolean shouldAwaitJoinedFlights) {
        return initialChain.thenCompose(unused -> deleteOrphansSequentially(orphans, shouldAwaitJoinedFlights));
    }

    private CompletableFuture<Void> deleteOrphansSequentially(
            List<RetainedDelete> orphans, boolean shouldAwaitJoinedFlights) {
        synchronized (store) {
            for (RetainedDelete orphan : orphans) {
                settleClaimInLedgerLocked(orphan);
            }
        }
        List<DeleteGroup> groups = groupCleanupClaims(orphans);
        List<DeleteGroup> pendingGroups = new ArrayList<>(groups);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (DeleteGroup group : groups) {
            chain = chain.thenCompose(unused -> {
                pendingGroups.removeIf(candidate -> candidate == group);
                RetainedDelete first = group.claims().get(0);
                DeleteTarget target = new DeleteTarget(group.tuple(), first.provider(), null);
                DeleteFlightHandle handle = deletePhysicallyHandle(target, group.claims(), false);
                return shouldAwaitJoinedFlights || handle.isOwner()
                        ? handle.outcome() : CompletableFuture.completedFuture(null);
            });
        }
        return chain.whenComplete((unused, error) -> {
            if (error != null) {
                List<RetainedDelete> unattempted = pendingGroups.stream()
                        .flatMap(group -> group.claims().stream())
                        .toList();
                restoreOrphansForRetry(unattempted);
            }
        });
    }

    private static List<DeleteGroup> groupCleanupClaims(List<RetainedDelete> claims) {
        Map<PhysicalTuple, List<RetainedDelete>> grouped = new LinkedHashMap<>();
        for (RetainedDelete claim : claims) {
            grouped.computeIfAbsent(claim.physicalTuple(), ignored -> new ArrayList<>()).add(claim);
        }
        return grouped.entrySet().stream()
                .map(entry -> new DeleteGroup(entry.getKey(), List.copyOf(entry.getValue())))
                .toList();
    }

    private CompletableFuture<Void> deletePhysically(
            DeleteTarget target, List<RetainedDelete> claims, boolean shouldKeepPrimaryClaimsVisible) {
        return deletePhysicallyHandle(target, claims, shouldKeepPrimaryClaimsVisible).outcome();
    }

    private DeleteFlightHandle deletePhysicallyHandle(
            DeleteTarget target, List<RetainedDelete> claims, boolean shouldKeepPrimaryClaimsVisible) {
        PhysicalDeleteFlight flight;
        boolean isOwner = false;
        synchronized (store) {
            flight = physicalDeleteFlights.get(target.tuple());
            if (flight == null) {
                flight = new PhysicalDeleteFlight(target);
                physicalDeleteFlights.put(target.tuple(), flight);
                isOwner = true;
            }
            for (RetainedDelete claim : claims) {
                flight.addClaim(claim);
                if (!shouldKeepPrimaryClaimsVisible) {
                    KeyGeneration generation = keyGenerations.get(claim.isolationKey());
                    if (generation != null) {
                        generation.retainedDeletes.removeIf(candidate -> candidate == claim);
                    }
                }
            }
        }
        if (!isOwner) {
            return new DeleteFlightHandle(flight.completion(), false);
        }
        CompletableFuture<Void> physical;
        try {
            physical = target.provider() != null
                    ? target.provider().deleteSandbox(target.tuple().sandboxId())
                    : SandboxRegistry.createLauncher(target.launcherType()).delete(target.tuple().sandboxId());
            Objects.requireNonNull(physical, "Physical DELETE returned null future");
        } catch (RuntimeException | Error failure) {
            completeDeleteFlight(flight, failure);
            return new DeleteFlightHandle(flight.completion(), true);
        }
        PhysicalDeleteFlight registeredFlight = flight;
        physical.whenComplete((unused, error) -> completeDeleteFlight(registeredFlight, error));
        return new DeleteFlightHandle(registeredFlight.completion(), true);
    }

    private void completeDeleteFlight(PhysicalDeleteFlight flight, Throwable error) {
        synchronized (store) {
            if (flight.isCompleted()) {
                return;
            }
            flight.markCompleted();
            if (error == null) {
                for (RetainedDelete claim : flight.claimsSnapshot()) {
                    settleClaimInLedgerLocked(claim);
                }
                for (String key : flight.isolationKeys()) {
                    KeyGeneration generation = keyGenerations.get(key);
                    if (generation == null) {
                        continue;
                    }
                    if (!generation.hasCleanupClaims() && !hasFlightClaimsLocked(key)) {
                        generation.isStoreVerificationRequired = false;
                    }
                    if (!generation.hasStoreRecord) {
                        reclaimGenerationIfIdleLocked(key, false);
                    }
                }
            } else {
                restoreOrphansForRetryLocked(flight.claimsSnapshot());
            }
            // Settlement/restoration and generation fencing precede flight removal and waiter completion.
            physicalDeleteFlights.remove(flight.tuple(), flight);
        }
        if (error == null) {
            flight.completion().complete(null);
        } else {
            flight.completion().completeExceptionally(error);
        }
    }

    private void settleCurrentAndNoCleanupClaimsLocked(
            KeyGeneration generation, String currentId, String currentBaseUrl) {
        for (RetainedDelete claim : List.copyOf(generation.retainedDeletes)) {
            if (claim.matches(currentId, currentBaseUrl) || !claim.isOrphanCleanupRequired()) {
                settleAdoptedClaimLocked(claim);
            }
        }
    }

    private void settleAdoptedClaimLocked(RetainedDelete claim) {
        settleClaimInLedgerLocked(claim);
        for (PhysicalDeleteFlight flight : physicalDeleteFlights.values()) {
            flight.removeClaim(claim);
        }
    }

    private void settleClaimInLedgerLocked(RetainedDelete claim) {
        KeyGeneration generation = keyGenerations.get(claim.isolationKey());
        if (generation != null) {
            generation.retainedDeletes.removeIf(candidate -> candidate == claim);
        }
    }

    private boolean hasFlightClaimsLocked(String isolationKey) {
        return physicalDeleteFlights.values().stream()
                .filter(flight -> !flight.isCompleted())
                .flatMap(flight -> flight.claimsSnapshot().stream())
                .anyMatch(claim -> Objects.equals(isolationKey, claim.isolationKey()));
    }

    private void restoreOrphansForRetry(List<RetainedDelete> orphans) {
        synchronized (store) {
            restoreOrphansForRetryLocked(orphans);
        }
    }

    private void restoreOrphansForRetryLocked(List<RetainedDelete> orphans) {
        for (RetainedDelete orphan : orphans) {
            if (!orphan.isOrphanCleanupRequired()) {
                continue;
            }
            KeyGeneration generation = ensureGeneration(orphan.isolationKey());
            generation.addRetainedDelete(orphan);
            generation.isStoreVerificationRequired = true;
        }
    }

    private void updateRecordSandboxId(
            String isolationKey,
            SandboxLifecycleProvider.GenerationScope scope,
            String sandboxId) {
        if (scope == null || !isNonBlank(sandboxId)) {
            return;
        }
        synchronized (scope) {
            synchronized (store) {
                updateRecordSandboxIdLocked(isolationKey, scope, sandboxId);
            }
        }
    }

    private void updateRecordSandboxIdLocked(
            String isolationKey,
            SandboxLifecycleProvider.GenerationScope scope,
            String sandboxId) {
        if (!isScopeActiveLocked(isolationKey, scope)) {
            return;
        }
        String authoritative = scope.authoritativeSandboxId();
        if (isNonBlank(authoritative) && !Objects.equals(authoritative, sandboxId)) {
            return;
        }
        store.get(isolationKey).ifPresent(record -> {
            if (!Objects.equals(record.getSandboxId(), sandboxId)) {
                record.setSandboxId(sandboxId);
                store.set(isolationKey, record);
            }
        });
    }

    private boolean isScopeActiveLocked(
            String isolationKey,
            SandboxLifecycleProvider.GenerationScope scope) {
        if (scope == null || scope.isInvalidated() || pendingReleases.containsKey(isolationKey)) {
            return false;
        }
        KeyGeneration generation = keyGenerations.get(isolationKey);
        return generation != null && generation.scope == scope;
    }

    private KeyGeneration ensureGeneration(String isolationKey) {
        return keyGenerations.computeIfAbsent(isolationKey, ignored -> new KeyGeneration());
    }

    private void reclaimGenerationIfIdleLocked(String isolationKey, boolean shouldVerifyStoreEmpty) {
        reclaimGenerationIfIdleLocked(isolationKey, shouldVerifyStoreEmpty, false);
    }

    private void reclaimGenerationIfIdleLocked(
            String isolationKey, boolean shouldVerifyStoreEmpty, boolean shouldRunEvictionCleanup) {
        KeyGeneration generation = keyGenerations.get(isolationKey);
        if (generation == null || !generation.isIdle() || pendingReleases.containsKey(isolationKey)) {
            return;
        }
        if (shouldVerifyStoreEmpty) {
            IsolatedActions.IsolatedOutcome<Optional<SandboxRecord>> current =
                    IsolatedActions.callIsolated(() -> store.get(isolationKey));
            if (current.hasFailure()
                    || Optional.ofNullable(current.value()).flatMap(record -> record).isPresent()) {
                return;
            }
        }
        generation.hasStoreRecord = false;
        generation.isStoreVerificationRequired = false;
        if (shouldRunEvictionCleanup) {
            generation.evictGeneration();
        } else {
            generation.scope.invalidate();
        }
        keyGenerations.remove(isolationKey, generation);
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    int trackedGenerationCount() {
        synchronized (store) {
            return keyGenerations.size();
        }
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

    private record ProviderEntry(Object provider, SandboxLifecycleProvider.GenerationScope scope) {
    }

    private record ResolvedEndpoint(SandboxEndpoint endpoint, SandboxLifecycleProvider.GenerationScope scope) {
    }

    private record ReleaseCapture(
            KeyGeneration generation,
            SandboxLifecycleProvider.GenerationScope scope,
            boolean isGenerationCreated) {
    }

    private record ReleasePreparation(
            SandboxRecord record,
            CompletableFuture<Void> completion,
            Map<String, ProviderEntry> removedProviders,
            DeleteLookup deleteLookup,
            List<RetainedDelete> missingKeyOrphans,
            boolean shouldRetry,
            List<ProviderResolution> providerResolutions) {
    }

    private record ReleaseState(
            String isolationKey, SandboxRecord record, Map<String, ProviderEntry> removedProviders,
            String onStop, CompletableFuture<Void> completion, List<RetainedDelete> retainedSnapshot,
            AtomicReference<SandboxLifecycleProvider> matchedProvider, AtomicBoolean primaryDeleteSucceeded) {
    }

    private record ProviderResolution(
            SandboxLifecycleProvider provider, String sandboxId, String baseUrl, Throwable failure) {
        private String sandboxIdOrThrow() {
            if (failure instanceof RuntimeException exception) {
                throw exception;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            return sandboxId;
        }
    }

    private record DeleteLookup(
            List<RetainedDelete> retained,
            List<SandboxLifecycleProvider> providers,
            List<RetainedDelete> cleanupOrphans) {
        private static final DeleteLookup EMPTY = new DeleteLookup(List.of(), List.of(), List.of());
    }

    private record NonRunningResolveRequest(
            SandboxGatewayConfig config, String isolationKey, String launcherType, String expectedSandboxId,
            SandboxStatus expectedStatus, double now, SandboxLifecycleProvider.GenerationScope capturedScope) {
    }

    private record LaunchCommitRequest(
            String key, double now, SandboxGatewayConfig config, String configHash,
            LaunchedSandbox launched, SandboxLifecycleProvider.GenerationScope capturedScope) {
    }

    private record KeyProviderRef(
            String isolationKey, SandboxLifecycleProvider.GenerationScope scope, SandboxLifecycleProvider provider) {
    }

    private record PhysicalTuple(String sandboxId, String baseUrl) {
    }

    private record DeleteTarget(
            PhysicalTuple tuple, SandboxLifecycleProvider provider, String launcherType) {
    }

    private record DeleteGroup(PhysicalTuple tuple, List<RetainedDelete> claims) {
    }

    private record DeleteFlightHandle(CompletableFuture<Void> outcome, boolean isOwner) {
    }

    private static final class PhysicalDeleteFlight {
        private final DeleteTarget target;
        private final List<RetainedDelete> claims = new ArrayList<>();
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private boolean isCompleted;

        private PhysicalDeleteFlight(DeleteTarget target) {
            this.target = target;
        }

        private PhysicalTuple tuple() {
            return target.tuple();
        }

        private CompletableFuture<Void> completion() {
            return completion;
        }

        private boolean isCompleted() {
            return isCompleted;
        }

        private void markCompleted() {
            isCompleted = true;
        }

        private void addClaim(RetainedDelete candidate) {
            if (claims.stream().noneMatch(existing -> existing == candidate)) {
                claims.add(candidate);
            }
        }

        private void removeClaim(RetainedDelete candidate) {
            claims.removeIf(existing -> existing == candidate);
        }

        private List<RetainedDelete> claimsSnapshot() {
            return List.copyOf(claims);
        }

        private List<String> isolationKeys() {
            return claims.stream().map(RetainedDelete::isolationKey).distinct().toList();
        }
    }

    private record RetainedDelete(
            String isolationKey,
            SandboxLifecycleProvider provider,
            String sandboxId,
            String baseUrl,
            boolean isNewlyCreatedDynamic,
            boolean isOrphanCleanupRequired) {
        private RetainedDelete(
                String isolationKey,
                SandboxLifecycleProvider provider,
                String sandboxId,
                String baseUrl,
                boolean isNewlyCreatedDynamic) {
            this(isolationKey, provider, sandboxId, baseUrl, isNewlyCreatedDynamic, isNewlyCreatedDynamic);
        }

        private PhysicalTuple physicalTuple() {
            return new PhysicalTuple(sandboxId, baseUrl);
        }

        private boolean matches(String id, String url) {
            return Objects.equals(sandboxId, id) && Objects.equals(baseUrl, url);
        }
    }

    private final class CallbackGate
            implements Consumer<String>, SandboxLifecycleProvider.ManagedSandboxCoordinator {
        private final String isolationKey;
        private final SandboxLifecycleProvider.GenerationScope scope;
        private boolean isActive;
        private boolean isDiscarded;
        private String pendingSandboxId;
        private Object installedProvider;

        private CallbackGate(String isolationKey, SandboxLifecycleProvider.GenerationScope scope) {
            this.isolationKey = isolationKey;
            this.scope = scope;
        }

        @Override
        public void accept(String sandboxId) {
            if (!isNonBlank(sandboxId)) {
                return;
            }
            synchronized (scope) {
                synchronized (store) {
                    if (isDiscarded) {
                        return;
                    }
                    if (!isActive) {
                        pendingSandboxId = sandboxId;
                        return;
                    }
                    updateRecordSandboxIdLocked(isolationKey, scope, sandboxId);
                }
            }
        }

        @Override
        public void registerEvictionCleanup(
                SandboxLifecycleProvider.ProviderGenerationContext ctx,
                Runnable cleanup) {
            if (ctx == null || ctx.generationScope() != scope) {
                return;
            }
            synchronized (scope) {
                synchronized (store) {
                    if (isGenerationActive(ctx)) {
                        scope.setEvictionCleanup(cleanup);
                    }
                }
            }
        }

        @Override
        public SandboxLifecycleProvider.PublishOutcome publish(
                SandboxLifecycleProvider.ProviderGenerationContext ctx,
                String newSandboxId,
                boolean isNewlyCreatedDynamic,
                Runnable localMemoryCommit) {
            return publishManagedSandbox(ctx, this, newSandboxId, isNewlyCreatedDynamic, localMemoryCommit);
        }

        @Override
        public boolean isGenerationActive(SandboxLifecycleProvider.ProviderGenerationContext ctx) {
            synchronized (scope) {
                synchronized (store) {
                    return ctx != null
                            && isActive
                            && !isDiscarded
                            && Objects.equals(isolationKey, ctx.isolationKey())
                            && scope == ctx.generationScope()
                            && isScopeActiveLocked(isolationKey, scope);
                }
            }
        }

        private void activateAndFlushLocked(Object provider) {
            isActive = true;
            installedProvider = provider;
            if (pendingSandboxId != null) {
                String buffered = pendingSandboxId;
                pendingSandboxId = null;
                updateRecordSandboxIdLocked(isolationKey, scope, buffered);
            }
        }

        private void deactivate() {
            isDiscarded = true;
            isActive = false;
            installedProvider = null;
            pendingSandboxId = null;
        }

        private Optional<SandboxLifecycleProvider> lifecycleProviderLocked() {
            return installedProvider instanceof SandboxLifecycleProvider provider
                    ? Optional.of(provider) : Optional.empty();
        }
    }

    private static final class KeyGeneration {
        private final Map<String, ProviderEntry> providers = new LinkedHashMap<>();
        private final List<RetainedDelete> retainedDeletes = new ArrayList<>();
        private SandboxLifecycleProvider.GenerationScope scope = new SandboxLifecycleProvider.GenerationScope();
        private int inFlightCreates;
        private boolean hasStoreRecord;
        private boolean isStoreVerificationRequired;

        private Optional<ProviderEntry> provider(String opType) {
            return Optional.ofNullable(providers.get(opType));
        }

        private ProviderEntry putProviderIfAbsent(String opType, ProviderEntry candidate) {
            ProviderEntry existing = providers.putIfAbsent(opType, candidate);
            return existing != null ? existing : candidate;
        }

        private void removeProviderIfSame(String opType, ProviderEntry candidate) {
            providers.remove(opType, candidate);
        }

        private Map<String, ProviderEntry> detachAllProviders() {
            if (providers.isEmpty()) {
                return Map.of();
            }
            Map<String, ProviderEntry> detached = new LinkedHashMap<>(providers);
            providers.clear();
            return detached;
        }

        private void restoreProvidersIfSameScope(Map<String, ProviderEntry> removedProviders) {
            for (Map.Entry<String, ProviderEntry> entry : removedProviders.entrySet()) {
                if (entry.getValue().scope() == scope) {
                    providers.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
        }

        private void addRetainedDelete(RetainedDelete candidate) {
            if (retainedDeletes.stream().noneMatch(existing -> existing == candidate)) {
                retainedDeletes.add(candidate);
            }
        }

        private void retainAnyLifecycleProviderFrom(
                String isolationKey,
                Map<String, ProviderEntry> source,
                PhysicalTuple physicalTuple,
                boolean isNewlyCreatedDynamic,
                boolean isOrphanCleanupRequired) {
            for (ProviderEntry entry : source.values()) {
                if (entry.provider() instanceof SandboxLifecycleProvider provider) {
                    addRetainedDelete(new RetainedDelete(
                            isolationKey, provider, physicalTuple.sandboxId(), physicalTuple.baseUrl(),
                            isNewlyCreatedDynamic, isOrphanCleanupRequired));
                    return;
                }
            }
        }

        private List<RetainedDelete> cleanupRetainedExcluding(String excludedId, String excludedBaseUrl) {
            boolean hasExclusion = excludedId != null || excludedBaseUrl != null;
            return retainedDeletes.stream()
                    .filter(RetainedDelete::isOrphanCleanupRequired)
                    .filter(entry -> !hasExclusion || !entry.matches(excludedId, excludedBaseUrl))
                    .toList();
        }

        private boolean hasCleanupClaims() {
            return retainedDeletes.stream().anyMatch(RetainedDelete::isOrphanCleanupRequired);
        }

        private void settleReleaseSuccessClaims(
                List<RetainedDelete> capturedSnapshot, String primaryId, String primaryBaseUrl) {
            retainedDeletes.removeIf(claim -> !claim.isOrphanCleanupRequired());
            for (RetainedDelete captured : capturedSnapshot) {
                if (captured.matches(primaryId, primaryBaseUrl)) {
                    retainedDeletes.removeIf(current -> current == captured);
                }
            }
        }

        private void advanceGeneration() {
            scope.invalidate();
            scope = new SandboxLifecycleProvider.GenerationScope();
            inFlightCreates = 0;
        }

        private void advanceGenerationPreservingEvictionCleanup() {
            Optional<Runnable> preserved = scope.invalidateAndTakeEvictionCleanup();
            SandboxLifecycleProvider.GenerationScope next = new SandboxLifecycleProvider.GenerationScope();
            preserved.ifPresent(next::setEvictionCleanup);
            scope = next;
            inFlightCreates = 0;
        }

        private void evictGeneration() {
            Optional<Runnable> cleanup = scope.invalidateAndTakeEvictionCleanup();
            scope = new SandboxLifecycleProvider.GenerationScope();
            inFlightCreates = 0;
            cleanup.ifPresent(IsolatedActions::runIsolated);
        }

        private boolean isIdle() {
            return providers.isEmpty() && inFlightCreates == 0
                    && retainedDeletes.isEmpty() && !isStoreVerificationRequired;
        }
    }
}

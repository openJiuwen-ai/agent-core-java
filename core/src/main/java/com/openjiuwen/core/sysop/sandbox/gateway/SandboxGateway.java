/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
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

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Mirrors Python's {@code SandboxGateway} in
 * {@code openjiuwen/core/sys_operation/sandbox/gateway/gateway.py}.
 */
public class SandboxGateway {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final ObjectMapper HASH_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxGateway.class);
    private static volatile SandboxGateway instance;

    private final GatewayConfig config;

    // Isolation keys can contain colons (e.g. nested skill sessions). Never release by prefix.
    private final Map<String, Map<String, Object>> providerCache = new LinkedHashMap<>();
    private final Map<String, SandboxBinding> bindings = new LinkedHashMap<>();
    private boolean sweepScheduled;
    private long releaseSuccesses;
    private long releaseFailures;

    private final AbstractSandboxStore store;

    // Guarded by store; acquisition waits until physical release has finished.
    private final Map<String, CompletableFuture<Void>> pendingReleases = new LinkedHashMap<>();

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

    /**
     * Returns gateway-local cache sizes and cumulative release outcomes.
     *
     * @return a snapshot without session identifiers or provider references
     */
    public LifecycleStats lifecycleStats() {
        synchronized (store) {
            int providers = providerCache.values().stream().mapToInt(Map::size).sum();
            return new LifecycleStats(bindings.size(), providers, pendingReleases.size(),
                    releaseSuccesses, releaseFailures);
        }
    }

    /** Point-in-time gateway counters, including all operation types. */
    public record LifecycleStats(int bindings, int providers, int pendingReleases, long successes, long failures) {
    }

    /**
     * Releases the current tenant's SESSION JiuwenBox bindings without initializing an unused gateway.
     *
     * @param sessionId completed session
     * @return completion of all matching releases, including any in-flight calls
     */
    public static CompletableFuture<Void> releaseSession(String sessionId) {
        SandboxGateway gateway = instance;
        if (gateway == null || sessionId == null || sessionId.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        return gateway.releaseOwned(SandboxBinding.Owner.current(sessionId));
    }

    CompletableFuture<Void> releaseOwned(SandboxBinding.Owner owner) {
        return releaseMatching((key, binding) -> binding.belongsTo(owner), false);
    }

    private CompletableFuture<Void> releaseMatching(BiPredicate<String, SandboxBinding> predicate, boolean idleOnly) {
        Map<String, SandboxBinding> matches = new LinkedHashMap<>();
        synchronized (store) {
            bindings.forEach((key, binding) -> {
                if (predicate.test(key, binding)) {
                    matches.put(key, binding);
                }
            });
        }
        return CompletableFuture.allOf(matches.entrySet().stream()
                .map(entry -> releaseBinding(entry.getKey(), entry.getValue(), idleOnly))
                .toArray(CompletableFuture<?>[]::new));
    }

    private CompletableFuture<Void> releaseBinding(String key, SandboxBinding binding, boolean idleOnly) {
        return releaseSandbox(key, binding.onStop, binding, idleOnly)
                .thenAccept(SandboxGatewayClient::raiseIfFailed);
    }

    private <T> CompletableFuture<T> duringUse(SandboxGatewayConfig config, String key,
            Supplier<CompletableFuture<T>> action) {
        return duringUse(config, key, SandboxBinding.Owner.capture(), action);
    }

    private <T> CompletableFuture<T> duringUse(SandboxGatewayConfig config, String key,
            SandboxBinding.Owner context, Supplier<CompletableFuture<T>> action) {
        SandboxBinding binding;
        synchronized (store) {
            CompletableFuture<Void> pending = pendingReleases.get(key);
            if (pending != null) {
                return pending.thenCompose(unused -> duringUse(config, key, context, action));
            }
            binding = bindings.computeIfAbsent(key, ignored -> new SandboxBinding(key, config, context));
            binding.acquire();
        }
        // A cancelled response must not unpin an operation still executing on the provider.
        return CompletableFuture.completedFuture(null).thenCompose(unused -> action.get())
                .whenComplete((result, error) -> {
                    if (result instanceof SubmissionPublisher<?> publisher && !publisher.isClosed()) {
                        // Built-in stream providers start work before returning their hot publisher.
                        publisher.consume(item -> {
                            // Only producer termination determines when it is safe to release.
                        }).whenComplete((unused, failure) -> endUse(key, binding));
                    } else {
                        endUse(key, binding);
                    }
                }).copy();
    }

    private void endUse(String key, SandboxBinding binding) {
        CompletableFuture<Void> drained;
        synchronized (store) {
            drained = binding.relinquish();
            Optional<SandboxRecord> record = store.get(key);
            if (record.isPresent()) {
                record.get().setLastUsedTs(currentEpochSeconds());
            } else if (!binding.busy()) {
                bindings.remove(key, binding);
            }
        }
        if (drained != null) {
            drained.complete(null);
        }
    }

    public CompletableFuture<GatewayResponse> handleRequest(
            SandboxGatewayConfig config,
            GatewayInvokeRequest request) {
        return duringUse(config, request.getIsolationKey(),
                () -> resolveProvider(config, request.getIsolationKey(), request.getOpType())
                .thenCompose(provider -> invokeRequest(provider, request).thenApply(response -> {
                    syncProviderSandboxId(provider, request.getIsolationKey());
                    return response;
                })))
                .exceptionally(error -> errorResponse(rootCauseMessage(error), null));
    }

    public CompletableFuture<Flow.Publisher<?>> handleStreamRequest(
            SandboxGatewayConfig config,
            GatewayInvokeRequest request) {
        return duringUse(config, request.getIsolationKey(),
                () -> resolveProvider(config, request.getIsolationKey(), request.getOpType())
                .thenCompose(provider -> invokeStreamRequest(provider, request).thenApply(stream -> {
                    syncProviderSandboxId(provider, request.getIsolationKey());
                    return stream;
                })));
    }

    CompletableFuture<Object> getOrCreateProvider(
            SandboxGatewayConfig config,
            String isolationKey,
            String opType) {
        return duringUse(config, isolationKey, () -> resolveProvider(config, isolationKey, opType));
    }

    private CompletableFuture<Object> resolveProvider(SandboxGatewayConfig config, String isolationKey, String opType) {
        synchronized (store) {
            Object cached = providerCache.getOrDefault(isolationKey, Map.of()).get(opType);
            if (cached != null) {
                return CompletableFuture.completedFuture(cached);
            }
        }
        return resolveEndpoint(config, isolationKey).thenApply(endpoint -> {
            Object provider = SandboxRegistry.createProvider(
                    config.getLauncherConfig().getSandboxType(),
                    opType,
                    endpoint,
                    providerConfig(config, isolationKey));
            synchronized (store) {
                return providerCache.computeIfAbsent(isolationKey, ignored -> new LinkedHashMap<>())
                        .computeIfAbsent(opType, ignored -> provider);
            }
        });
    }

    public CompletableFuture<GatewayResponse> getSandbox(SandboxCreateRequest request) {
        return getEndpoint(request.getConfig(), request.getIsolationKey())
                .thenApply(endpoint -> successResponse(endpoint))
                .exceptionally(error -> errorResponse(rootCauseMessage(error), null));
    }

    public CompletableFuture<GatewayResponse> releaseSandbox(String isolationKey, String onStop) {
        return releaseSandbox(isolationKey, onStop, null, false);
    }

    private CompletableFuture<GatewayResponse> releaseSandbox(String isolationKey, String onStop,
            SandboxBinding expected, boolean idleOnly) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        CompletableFuture<Void> ready;
        synchronized (store) {
            SandboxBinding binding = bindings.get(isolationKey);
            if (expected != null && (binding != expected || idleOnly && !isExpired(isolationKey, binding))) {
                return CompletableFuture.completedFuture(successResponse(Boolean.TRUE));
            }
            CompletableFuture<Void> pending = pendingReleases.get(isolationKey);
            if (pending != null) {
                return expected == null ? missingRecord()
                        : pending.thenCompose(unused -> releaseSandbox(isolationKey, onStop, expected, idleOnly));
            }
            // Close admission before draining, otherwise a new turn could join a session being deleted.
            pendingReleases.put(isolationKey, completion);
            ready = binding != null && binding.busy() ? binding.whenIdle() : CompletableFuture.completedFuture(null);
        }
        return ready.thenCompose(unused -> detachAndRelease(isolationKey, onStop))
                .whenComplete((response, error) -> {
                    synchronized (store) {
                        pendingReleases.remove(isolationKey);
                    }
                    completion.complete(null);
                }).copy();
    }

    private static CompletableFuture<GatewayResponse> missingRecord() {
        return CompletableFuture.completedFuture(errorResponse("Sandbox record not found", Boolean.FALSE));
    }

    private CompletableFuture<GatewayResponse> detachAndRelease(String isolationKey, String onStop) {
        SandboxRecord record;
        Optional<SandboxLifecycleProvider> provider;
        Map<String, Object> removedProviders;
        synchronized (store) {
            Optional<SandboxRecord> removed = store.hdel(isolationKey);
            if (removed.isEmpty()) {
                return missingRecord();
            }
            record = removed.get();
            removedProviders = providerCache.getOrDefault(isolationKey, Map.of());
            provider = findLifecycleProvider(removedProviders, record.getSandboxId(), record.getBaseUrl());
            providerCache.remove(isolationKey);
        }
        return CompletableFuture.completedFuture(null)
                .thenCompose(unused -> releaseRecord(record, onStop, provider))
                .handle((unused, error) -> {
                    finishRelease(isolationKey, record, removedProviders, onStop, error);
                    return error == null ? successResponse(Boolean.TRUE)
                            : errorResponse(rootCauseMessage(error), Boolean.FALSE);
                });
    }

    private void finishRelease(String isolationKey, SandboxRecord record, Map<String, Object> removedProviders,
            String onStop, Throwable error) {
        synchronized (store) {
            if (error == null && "pause".equals(onStop)) {
                record.setStatus(SandboxStatus.PAUSED);
                record.setLastUsedTs(currentEpochSeconds());
            }
            if ((error != null || "pause".equals(onStop)) && store.get(isolationKey).isEmpty()) {
                store.set(isolationKey, record);
                if (error != null && !removedProviders.isEmpty()) {
                    providerCache.putIfAbsent(isolationKey, removedProviders);
                }
            }
            if (error == null) {
                releaseSuccesses++;
                if (!"pause".equals(onStop)) {
                    bindings.remove(isolationKey);
                }
            } else {
                releaseFailures++;
            }
        }
    }

    private CompletableFuture<Void> releaseRecord(SandboxRecord record, String onStop,
            Optional<SandboxLifecycleProvider> provider) {
        if ("keep".equals(onStop)) {
            return CompletableFuture.completedFuture(null);
        }
        if ("pause".equals(onStop)) {
            return pauseSandbox(record);
        }
        if (provider.isPresent() && record.getSandboxId() != null && !record.getSandboxId().isBlank()) {
            return provider.get().deleteSandbox(record.getSandboxId());
        }
        return SandboxRegistry.createLauncher(record.getLauncherType()).delete(record.getSandboxId());
    }

    public CompletableFuture<Void> pauseSandbox(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        SandboxLauncher launcher = SandboxRegistry.createLauncher(record.getLauncherType());
        return launcher.pause(sandboxId);
    }

    public CompletableFuture<Void> deleteSandbox(SandboxRecord record) {
        String sandboxId = record.getSandboxId();
        if (sandboxId != null && !sandboxId.isBlank()) {
            Optional<SandboxLifecycleProvider> provider;
            synchronized (store) {
                provider = providerCache.values().stream()
                        .flatMap(providers -> findLifecycleProvider(providers, sandboxId, record.getBaseUrl()).stream())
                        .findFirst();
            }
            if (provider.isPresent()) {
                return provider.get().deleteSandbox(sandboxId)
                        .thenRun(() -> evictProvidersBySandboxId(sandboxId, record.getBaseUrl()));
            }
        }
        SandboxLauncher launcher = SandboxRegistry.createLauncher(record.getLauncherType());
        return launcher.delete(record.getSandboxId());
    }

    public CompletableFuture<SandboxEndpoint> getEndpoint(
            SandboxGatewayConfig config,
            String isolationKey) {
        return duringUse(config, isolationKey, () -> resolveEndpoint(config, isolationKey));
    }

    private CompletableFuture<SandboxEndpoint> resolveEndpoint(SandboxGatewayConfig config, String isolationKey) {
        SandboxLauncherConfig launcherConfig = Objects.requireNonNull(config.getLauncherConfig(), "launcherConfig");
        String launcherType = launcherConfig.getLauncherType();
        String key = isolationKey;
        double now = currentEpochSeconds();

        Optional<SandboxRecord> cachedRecord = store.get(key);
        if (cachedRecord.isPresent() && cachedRecord.get().getStatus() == SandboxStatus.RUNNING) {
            SandboxRecord record = cachedRecord.get();
            return CompletableFuture.completedFuture(
                    new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()));
        }

        SandboxRecord record = cachedRecord.orElse(null);
        if (record == null) {
            return createNewSandbox(key, now, config)
                    .thenApply(launched -> new SandboxEndpoint(launched.baseUrl(), launched.sandboxId()));
        }

        SandboxLauncher launcher = SandboxRegistry.createLauncher(launcherType);
        return launcher.checkStatus(record.getSandboxId()).thenCompose(realStatus -> {
            if (realStatus == SandboxStatus.RUNNING) {
                record.setStatus(SandboxStatus.RUNNING);
                record.setLastUsedTs(now);
                store.set(key, record);
                return CompletableFuture.completedFuture(
                        new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId()));
            }
            if (realStatus == SandboxStatus.PAUSED) {
                return launcher.resume(record.getSandboxId()).thenApply(unused -> {
                    record.setStatus(SandboxStatus.RUNNING);
                    record.setLastUsedTs(now);
                    store.set(key, record);
                    return new SandboxEndpoint(record.getBaseUrl(), record.getSandboxId());
                });
            }
            store.hdel(key);
            return createNewSandbox(key, now, config)
                    .thenApply(launched -> new SandboxEndpoint(launched.baseUrl(), launched.sandboxId()));
        });
    }

    CompletableFuture<LaunchedSandbox> createNewSandbox(String key, double now, SandboxGatewayConfig config) {
        SandboxLauncherConfig launcherConfig = Objects.requireNonNull(config.getLauncherConfig(), "launcherConfig");
        // Preserve immediate eviction for non-positive TTLs. Positive TTLs use the background sweep
        // so an unrelated slow or failed deletion cannot stall a new launch.
        Integer ttl = launcherConfig.getIdleTtlSeconds();
        CompletableFuture<Void> eviction = ttl != null && ttl <= 0
                ? evictIdle() : CompletableFuture.completedFuture(null);
        return eviction.thenCompose(unused -> {
            SandboxLauncher launcher = SandboxRegistry.createLauncher(launcherConfig.getLauncherType());
            return launcher.launch(launcherConfig, config.getTimeoutSeconds(), key).thenApply(launched -> {
                SandboxRecord record = new SandboxRecord(
                        launched.sandboxId(),
                        launched.baseUrl(),
                        SandboxStatus.RUNNING,
                        launcherConfig.getLauncherType(),
                        launcherConfig.getSandboxType(),
                        computeContainerConfigHash(launcherConfig));
                record.setLastUsedTs(now);
                synchronized (store) {
                    store.set(key, record);
                    if (ttl != null && ttl > 0) {
                        scheduleSweep();
                    }
                }
                return launched;
            });
        });
    }

    private boolean isExpired(String key, SandboxBinding binding) {
        return binding.idleTtl != null && !binding.busy() && store.get(key)
                .filter(record -> record.getStatus() == SandboxStatus.RUNNING)
                .filter(record -> currentEpochSeconds() - record.getLastUsedTs() > binding.idleTtl)
                .isPresent();
    }

    CompletableFuture<Void> evictIdle() {
        return releaseMatching(this::isExpired, true);
    }

    // One timer per gateway with positive TTLs, never one thread or timer per session.
    private void scheduleSweep() {
        if (!sweepScheduled) {
            sweepScheduled = true;
            WeakReference<SandboxGateway> reference = new WeakReference<>(this);
            CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(() -> {
                SandboxGateway gateway = reference.get();
                if (gateway != null) {
                    gateway.sweep();
                }
            });
        }
    }

    private void sweep() {
        evictIdle().whenComplete((unused, error) -> {
            if (error != null) {
                LOGGER.warn("Failed to release idle sandbox", error);
            }
            synchronized (store) {
                sweepScheduled = false;
                if (bindings.values().stream().anyMatch(binding -> binding.idleTtl != null && binding.idleTtl > 0)) {
                    scheduleSweep();
                }
            }
        });
    }

    private void syncProviderSandboxId(Object provider, String isolationKey) {
        if (!(provider instanceof SandboxLifecycleProvider idProvider)) {
            return;
        }
        String sandboxId = idProvider.getSandboxId();
        if (sandboxId == null || sandboxId.isBlank()) {
            return;
        }
        updateRecordSandboxId(isolationKey, sandboxId);
    }

    private Optional<SandboxLifecycleProvider> findLifecycleProvider(Map<String, Object> providers,
            String sandboxId, String baseUrl) {
        return providers.values().stream()
                .filter(SandboxLifecycleProvider.class::isInstance)
                .map(SandboxLifecycleProvider.class::cast)
                .filter(provider -> Objects.equals(provider.getSandboxId(), sandboxId))
                .filter(provider -> Objects.equals(provider.getSandboxBaseUrl(), baseUrl))
                .findFirst();
    }

    private void evictProvidersBySandboxId(String sandboxId, String baseUrl) {
        synchronized (store) {
            providerCache.values().forEach(providers -> providers.values().removeIf(value ->
                    value instanceof SandboxLifecycleProvider provider
                            && Objects.equals(provider.getSandboxId(), sandboxId)
                            && Objects.equals(provider.getSandboxBaseUrl(), baseUrl)));
            providerCache.values().removeIf(Map::isEmpty);
        }
    }

    private SandboxGatewayConfig providerConfig(SandboxGatewayConfig config, String isolationKey) {
        Map<String, Object> params = config.getParams() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(config.getParams());
        params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        params.put(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM, (Consumer<String>) sandboxId -> {
            if (sandboxId != null && !sandboxId.isBlank()) {
                updateRecordSandboxId(isolationKey, sandboxId);
            }
        });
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

    private void updateRecordSandboxId(String isolationKey, String sandboxId) {
        synchronized (store) {
            store.get(isolationKey).ifPresent(record -> {
                if (!Objects.equals(record.getSandboxId(), sandboxId)) {
                    record.setSandboxId(sandboxId);
                    store.set(isolationKey, record);
                }
            });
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
}

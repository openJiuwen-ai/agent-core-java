/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.core.common.concurrent.InterruptSignals;
import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Mirrors Python's helper classes and functions in
 * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
 *
 * <p>Shared sandbox lifecycle: {@link #SHARED_SANDBOX_IDS} is the per-scope published cache for
 * directly constructed providers. Gateway-managed providers receive an opaque
 * {@link SandboxLifecycleProvider.ProviderScope}; its {@code sharedSandboxIds()} map is the cache
 * for exactly one executable generation shared by the FS/shell/code providers of that generation.
 * Cold create and sandbox-lost recreate share one per-scope single-flight future in
 * {@link #SHARED_KEY_STATES}; each state is reference counted and detached once its last caller
 * finishes, so unbounded task-level keys do not leak. A managed single-flight key is the logical
 * shared key plus the generation cohort, so a released generation's held create can never block or
 * poison the next generation. The static {@link #SHARED_LOCK} only guards
 * short cache mutations and is never held across HTTP calls, preserve uploads, future
 * completion, or user callbacks. Recreate no longer uses a global recreate lock, so different
 * scopes recreate in parallel while a concurrent cold create for the same scope either publishes
 * the adopted id or waits for it. Deletes invalidate the cache only when the removed value matches
 * the deleted physical id, which keeps late deletes of an older sandbox from clearing a newer one.
 * An explicit env/launcher/direct-endpoint pin outranks a gateway endpoint history hint and the
 * shared cache, but only seeds an empty cache so it never overwrites a newer published id. A
 * historical gateway endpoint id is used for the current operation only and never re-seeded into
 * the shared cache, so a cleared or deleted id cannot resurrect itself. Callers that find an
 * in-flight create/recreate for their scope wait for it before reading the cache, so a cold caller
 * cannot observe an id that a recreate has already declared stale.</p>
 */
final class JiuwenBoxProviderSupport {

    private static final ObjectMapper SORTED_JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private static final Pattern SANDBOX_NOT_FOUND_RE =
            Pattern.compile("^\\s*Sandbox\\b.*\\bnot found\\b", Pattern.CASE_INSENSITIVE);

    private static final int DEFAULT_PROVIDER_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_RECREATE_RETRIES = 3;
    private static final long RECREATE_RETRY_SLEEP_MILLIS = 1_000L;

    /**
     * Guards compound read/write sequences on {@link #SHARED_SANDBOX_IDS}. It is never held while
     * creating a sandbox, uploading files, completing a shared future, or invoking a user callback.
     */
    private static final Object SHARED_LOCK = new Object();
    private static final Object IDLE_TIMEOUT_CACHE_LOCK = new Object();
    private static final java.util.concurrent.Executor LOCAL_PROCESS_IO_EXECUTOR =
            OpenJiuwenExecutors.newBoundedModulePool("jiuwenbox-local-process-io", true);
    private static final ConcurrentMap<String, String> SHARED_SANDBOX_IDS = new ConcurrentHashMap<>();

    /**
     * Per shared-scope single-flight state. A scope with an in-flight create/recreate is
     * represented by one {@link SandboxKeyState}; callers for other scopes never contend on it.
     * Each state's mutable field is guarded by that state's own monitor, not by {@link #SHARED_LOCK}.
     * A directly constructed provider uses its logical shared key (a {@code String}); a managed
     * provider uses a {@link ManagedFlightKey} that also carries its generation cohort.
     */
    private static final Map<Object, SandboxKeyState> SHARED_KEY_STATES = new ConcurrentHashMap<>();
    private static final Map<String, TimeoutConfig> IDLE_TIMEOUT_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CompletableFuture<Boolean>> IDLE_TIMEOUT_INFLIGHT =
            new ConcurrentHashMap<>();

    private JiuwenBoxProviderSupport() {
    }

    static int resolveProviderTimeoutSeconds(SandboxGatewayConfig config) {
        if (config == null || config.getTimeoutSeconds() <= 0) {
            return DEFAULT_PROVIDER_TIMEOUT_SECONDS;
        }
        return config.getTimeoutSeconds();
    }

    static <R> R buildFsErrorResult(String execution, String errorMessage, Class<R> resultClass) {
        return AioProviderSupport.buildFsErrorResult(execution, errorMessage, resultClass);
    }

    static <T, R> R buildFsErrorResult(String execution, String errorMessage, Class<R> resultClass, T data) {
        return AioProviderSupport.buildFsErrorResult(execution, errorMessage, resultClass, data);
    }

    static <R> R buildShellErrorResult(String execution, String errorMessage, Class<R> resultClass) {
        return AioProviderSupport.buildShellErrorResult(execution, errorMessage, resultClass);
    }

    static <T, R> R buildShellErrorResult(String execution, String errorMessage, Class<R> resultClass, T data) {
        return AioProviderSupport.buildShellErrorResult(execution, errorMessage, resultClass, data);
    }

    static <R> R buildCodeErrorResult(String execution, String errorMessage, Class<R> resultClass) {
        return AioProviderSupport.buildCodeErrorResult(execution, errorMessage, resultClass);
    }

    static <T, R> R buildCodeErrorResult(String execution, String errorMessage, Class<R> resultClass, T data) {
        return AioProviderSupport.buildCodeErrorResult(execution, errorMessage, resultClass, data);
    }

    static boolean isSandboxNotFoundError(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof JiuwenBoxHttpException httpException && httpException.getStatusCode() == 404) {
                String detail = httpException.getDetail();
                if (detail != null && SANDBOX_NOT_FOUND_RE.matcher(detail).find()) {
                    return true;
                }
            }
            String message = cursor.getMessage();
            if (message != null && SANDBOX_NOT_FOUND_RE.matcher(message).find() && message.contains("404")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    static List<String> readExcludedCommands(Map<String, Object> extra) {
        if (extra == null) {
            return null;
        }
        Object raw = extra.get("excluded_commands");
        if (!(raw instanceof List<?> rawList)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (Object item : rawList) {
            if (item instanceof String text && !text.isBlank()) {
                values.add(text);
            }
        }
        return values.isEmpty() ? null : values;
    }

    static boolean commandMatchesExclude(String command, List<String> patterns) {
        if (command == null || command.isBlank() || patterns == null || patterns.isEmpty()) {
            return false;
        }
        String stripped = command.trim();
        String firstToken = firstToken(stripped);
        for (String pattern : patterns) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            if (matchesGlob(stripped, pattern) || matchesGlob(firstToken, pattern)) {
                return true;
            }
        }
        return false;
    }

    static List<String> shellCommand(String command) {
        if (isExecutableOnPath("bash")) {
            return List.of("bash", "-lc", command);
        }
        if (isWindows()) {
            return List.of("powershell", "-NoProfile", "-Command", command);
        }
        return List.of("sh", "-lc", command);
    }

    static LocalProcessResult runLocalSubprocess(
            List<String> argv,
            String cwd,
            Map<String, String> env,
            Integer timeoutSeconds,
            String stdin) {
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.redirectErrorStream(false);
        if (cwd != null && !cwd.isBlank()) {
            builder.directory(new java.io.File(cwd));
        }
        if (env != null && !env.isEmpty()) {
            builder.environment().putAll(env);
        }
        Process process = null;
        try {
            process = builder.start();
            Process running = process;
            CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(
                    () -> readStreamSafely(running.getInputStream()),
                    LOCAL_PROCESS_IO_EXECUTOR);
            CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(
                    () -> readStreamSafely(running.getErrorStream()),
                    LOCAL_PROCESS_IO_EXECUTOR);
            if (stdin != null) {
                try (OutputStream outputStream = process.getOutputStream()) {
                    outputStream.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                process.getOutputStream().close();
            }

            boolean finished;
            if (timeoutSeconds != null && timeoutSeconds > 0) {
                finished = process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
            } else {
                process.waitFor();
                finished = true;
            }
            if (!finished) {
                process.destroyForcibly();
                String stdout = stdoutFuture.join();
                String stderr = stderrFuture.join() + "\n[local timeout after " + timeoutSeconds + "s]";
                return new LocalProcessResult(stdout, stderr, 124);
            }
            return new LocalProcessResult(stdoutFuture.join(), stderrFuture.join(), process.exitValue());
        } catch (Exception exception) {
            if (process != null) {
                process.destroyForcibly();
            }
            return new LocalProcessResult("", "local subprocess error: " + exception.getMessage(), 1);
        }
    }

    static FileSystemItem itemFromPayload(Map<String, Object> item) {
        String name = String.valueOf(item.getOrDefault("name", ""));
        return FileSystemItem.builder()
                .name(name)
                .path(String.valueOf(item.getOrDefault("path", "")))
                .size(asInt(item.get("size"), 0))
                .isDirectory(asBoolean(item.get("is_directory"), false))
                .modifiedTime(String.valueOf(item.getOrDefault("modified_time", "0")))
                .type(item.get("type") == null ? extensionOf(name) : String.valueOf(item.get("type")))
                .build();
    }

    static String extensionOf(String fileName) {
        if (fileName == null) {
            return null;
        }
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? null : fileName.substring(dot);
    }

    static List<UploadPair> iterHostFilesForUpload(Object uploadEntries) {
        if (!(uploadEntries instanceof List<?> rawList)) {
            return List.of();
        }
        List<UploadPair> pairs = new ArrayList<>();
        for (Object item : rawList) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            String hostPath = stringValue(rawMap.get("host_path"));
            String sandboxPath = stringValue(rawMap.get("sandbox_path"));
            String kind = stringValue(rawMap.get("kind")).toLowerCase();
            if (hostPath.isBlank() || sandboxPath.isBlank()) {
                continue;
            }
            Path hostRoot = Paths.get(hostPath);
            if ("directory".equals(kind) || Files.isDirectory(hostRoot)) {
                if (!Files.isDirectory(hostRoot)) {
                    continue;
                }
                try (var stream = Files.walk(hostRoot)) {
                    stream.filter(Files::isRegularFile).forEach(subPath -> {
                        Path relative = hostRoot.relativize(subPath);
                        String sandboxChild = sandboxPath.replace('\\', '/');
                        if (!sandboxChild.endsWith("/")) {
                            sandboxChild = sandboxChild + "/";
                        }
                        sandboxChild = sandboxChild + relative.toString().replace('\\', '/');
                        pairs.add(new UploadPair(subPath, sandboxChild));
                    });
                } catch (IOException ignored) {
                    // Best-effort upload path mirrors Python's skip-on-error behavior.
                }
                continue;
            }
            if (Files.isRegularFile(hostRoot)) {
                pairs.add(new UploadPair(hostRoot, sandboxPath));
            }
        }
        return pairs;
    }

    static int uploadPreserveFilesSync(
            JiuwenBoxClient client,
            String sandboxId,
            Object uploadEntries) {
        List<UploadPair> pairs = iterHostFilesForUpload(uploadEntries);
        int uploaded = 0;
        for (UploadPair pair : pairs) {
            try {
                client.uploadBytes(sandboxId, pair.sandboxPath(), Files.readAllBytes(pair.hostPath()));
                uploaded++;
            } catch (Exception ignored) {
                // Python also treats preserve-file upload as best effort.
            }
        }
        return uploaded;
    }

    static void uploadPreserveFilesBestEffort(
            JiuwenBoxClient client,
            String sandboxId,
            Object uploadEntries) {
        uploadPreserveFilesSync(client, sandboxId, uploadEntries);
    }

    static void registerSharedSandboxId(String sharedKey, String sandboxId) {
        seedSharedSandboxId(SHARED_SANDBOX_IDS, sharedKey, sandboxId);
    }

    /**
     * Seeds one cache only when that key has no published id yet.
     *
     * @param sandboxIds cache owned by the provider's cohort (or the static direct cache)
     * @param sharedKey logical shared-scope key
     * @param sandboxId explicitly pinned physical id
     */
    private static void seedSharedSandboxId(
            ConcurrentMap<String, String> sandboxIds, String sharedKey, String sandboxId) {
        if (sharedKey == null || sharedKey.isBlank() || sandboxId == null || sandboxId.isBlank()) {
            return;
        }
        // Seeding the cache from an explicit env/launcher/endpoint pin must never overwrite an id
        // that another provider already published for the same scope: a stale local/endpoint
        // history id would otherwise resurrect itself after a recreate.
        synchronized (SHARED_LOCK) {
            sandboxIds.putIfAbsent(sharedKey, sandboxId);
        }
    }

    private static void publishSharedSandboxId(
            ConcurrentMap<String, String> sandboxIds, String sharedKey, String sandboxId) {
        synchronized (SHARED_LOCK) {
            sandboxIds.put(sharedKey, sandboxId);
        }
    }

    private static void invalidateSharedSandboxId(
            ConcurrentMap<String, String> sandboxIds, String sharedKey, String physicalSandboxId) {
        if (sharedKey == null || sharedKey.isBlank()
                || physicalSandboxId == null || physicalSandboxId.isBlank()) {
            return;
        }
        // Physical-id conditional invalidation: a late DELETE for a previous sandbox must not
        // remove the id that a concurrent create/recreate already published for this scope.
        synchronized (SHARED_LOCK) {
            sandboxIds.remove(sharedKey, physicalSandboxId);
        }
    }

    private static boolean isUsableSharedSandboxId(String sandboxId, Set<String> staleSandboxIds) {
        return sandboxId != null && !sandboxId.isBlank()
                && (staleSandboxIds == null || !staleSandboxIds.contains(sandboxId));
    }

    /**
     * Single-flight create/recreate for one shared scope.
     *
     * <p>Only one caller (the leader) runs {@code creator}; concurrent callers for the same scope
     * wait on the leader's future without owning any global lock. Callers for different scopes
     * never share a lock or a future, so their create calls can overlap on the wire.</p>
     *
     * <p>The in-flight check always precedes cache adoption. A recreate keeps the stale id in the
     * cache while its create is blocked; a cold caller with an empty stale set must therefore wait
     * for the replacement instead of racing ahead with the id the recreate already rejected.</p>
     *
     * <p>The leader publishes the new id only after the creator has finished preserve uploads.
     * A failed creator completes the future exceptionally and removes the in-flight entry, so a
     * later call can retry. A waiter that is interrupted aborts alone; it never cancels the
     * shared future.</p>
     *
     * <p>A completed future is validated against the cache before its value is returned. If a
     * DELETE/clear removed that id while a caller was waiting, the caller retires the stale slot
     * and retries instead of returning the deleted id; if another caller published a newer id
     * meanwhile, the newer id is adopted without another create.</p>
     *
     * @param scope cache and single-flight identity of the provider generation
     * @param sharedKey shared-scope key that names the sandbox generation
     * @param staleSandboxIds ids that the calling operation already declared unusable
     * @param creator leader-only callback that creates the sandbox and finishes preserve uploads
     * @param publisher callback that publishes the created id into the generation cache
     * @return the usable published sandbox id
     * @throws Exception when the creator or the publication fails
     */
    private static String acquireSharedSandbox(
            SandboxScope scope,
            String sharedKey,
            Set<String> staleSandboxIds,
            SandboxCreator creator,
            SandboxPublisher publisher) throws Exception {
        SandboxKeyState keyState = acquireKeyState(scope.flightKey());
        try {
            while (true) {
                SharedAttempt attempt = beginSharedAttempt(scope, keyState, sharedKey, staleSandboxIds);
                if (attempt.cachedSandboxId().isPresent()) {
                    return attempt.cachedSandboxId().get();
                }
                CompletableFuture<String> inFlight = attempt.inFlight().orElseThrow();
                if (!attempt.isLeader()) {
                    Optional<String> resolved = awaitPublishedSharedSandbox(
                            scope, keyState, inFlight, sharedKey, staleSandboxIds);
                    if (resolved.isPresent()) {
                        return resolved.get();
                    }
                    continue;
                }
                String created;
                try {
                    created = createAndPublishSandbox(sharedKey, staleSandboxIds, creator, publisher);
                    inFlight.complete(created);
                } catch (Exception exception) {
                    inFlight.completeExceptionally(exception);
                    throw exception;
                } catch (Error error) {
                    inFlight.completeExceptionally(error);
                    throw error;
                } finally {
                    // Retire the slot before validating: once the future is completed, later
                    // callers must not read its value after a concurrent DELETE/clear.
                    retireLeaderSlot(keyState, inFlight);
                }
                Optional<String> resolved = resolveSharedSandboxAfterCompletion(scope, sharedKey, created,
                        staleSandboxIds);
                if (resolved.isPresent()) {
                    return resolved.get();
                }
                // A DELETE/clear invalidated the id we just published. Abandon it and rebuild (or
                // adopt a newer id published by a concurrent caller).
                continue;
            }
        } finally {
            releaseKeyState(scope.flightKey(), keyState);
        }
    }

    /**
     * Direct-provider entry point: the process-static cache and a plain logical-key flight slot.
     *
     * @param sharedKey shared-scope key that names the sandbox generation
     * @param staleSandboxIds ids that the calling operation already declared unusable
     * @param creator leader-only callback that creates the sandbox and finishes preserve uploads
     * @return the usable published sandbox id
     * @throws Exception when the creator or the publication fails
     */
    private static String acquireSharedSandbox(
            String sharedKey,
            Set<String> staleSandboxIds,
            SandboxCreator creator) throws Exception {
        return acquireSharedSandbox(
                SandboxScope.direct(sharedKey),
                sharedKey,
                staleSandboxIds,
                creator,
                (key, sandboxId) -> publishSharedSandboxId(SHARED_SANDBOX_IDS, key, sandboxId));
    }

    /**
     * Starts or joins the single-flight attempt for the scope.
     *
     * <p>Every result object is allocated before the leader slot is installed, so an allocation
     * failure can never leave an installed future without a leader responsible for completing it
     * and retiring the slot.</p>
     *
     * @param scope cache and single-flight identity of the provider generation
     * @param keyState per-scope state whose monitor guards the leader slot
     * @param sharedKey shared-scope cache key
     * @param staleSandboxIds ids that the calling operation already declared unusable
     * @return the cached usable id, or the future to lead or wait on
     */
    private static SharedAttempt beginSharedAttempt(
            SandboxScope scope, SandboxKeyState keyState, String sharedKey, Set<String> staleSandboxIds) {
        synchronized (keyState) {
            if (keyState.inFlight != null) {
                return new SharedAttempt(Optional.of(keyState.inFlight), false, Optional.empty());
            }
            String cached = scope.sandboxIds().get(sharedKey);
            if (isUsableSharedSandboxId(cached, staleSandboxIds)) {
                return new SharedAttempt(Optional.empty(), false, Optional.of(cached));
            }
            CompletableFuture<String> inFlight = new CompletableFuture<>();
            SharedAttempt attempt = new SharedAttempt(Optional.of(inFlight), true, Optional.empty());
            keyState.inFlight = inFlight;
            return attempt;
        }
    }

    /**
     * Creates the sandbox, rejects an empty or already-stale id, and publishes the new id.
     *
     * @param sharedKey shared-scope cache key
     * @param staleSandboxIds ids that the calling operation already declared unusable
     * @param creator callback that creates the sandbox and finishes preserve uploads
     * @param publisher callback that publishes the created id into the generation cache
     * @return the fresh physical sandbox id
     * @throws Exception when the creator or the publisher fails
     */
    private static String createAndPublishSandbox(
            String sharedKey,
            Set<String> staleSandboxIds,
            SandboxCreator creator,
            SandboxPublisher publisher) throws Exception {
        String created = creator.create();
        if (created == null || created.isBlank()) {
            throw new IOException("JiuwenBox create returned an empty sandbox id");
        }
        if (staleSandboxIds != null && staleSandboxIds.contains(created)) {
            // A recreate that receives the same id it already declared stale cannot
            // make progress by looping another POST: fail this single-flight attempt
            // explicitly and let the outer retry semantics decide what happens next.
            throw new IOException("JiuwenBox create returned the stale sandbox id " + created);
        }
        publisher.publish(sharedKey, created);
        return created;
    }

    /**
     * Retires the leader slot before the created id is validated.
     *
     * <p>The identity check leaves a newer leader's slot untouched when a waiter already retired
     * this attempt.</p>
     *
     * @param keyState per-scope state whose monitor guards the slot
     * @param inFlight future installed by this attempt
     */
    private static void retireLeaderSlot(SandboxKeyState keyState, CompletableFuture<String> inFlight) {
        synchronized (keyState) {
            if (keyState.inFlight == inFlight) {
                keyState.inFlight = null;
            }
        }
    }

    /**
     * Waits for another caller's single-flight result and re-validates it against the cache.
     *
     * <p>The future may have completed with an id that a DELETE/clear removed before this waiter
     * resumed. Never return that id just because it is the future's value: re-read the published
     * cache and adopt a newer id. When nothing usable remains, retire the completed slot so this
     * caller can lead the rebuild instead of waiting forever on a stale completed future.</p>
     *
     * @param scope cache and single-flight identity of the provider generation
     * @param keyState per-scope single-flight state that owns {@code inFlight}
     * @param inFlight future created by the current leader
     * @param sharedKey shared-scope cache key
     * @param staleSandboxIds ids that the calling operation already declared unusable
     * @return the usable published id, or empty when the caller must retry
     * @throws Exception when the leader failed or this waiter was interrupted
     */
    private static Optional<String> awaitPublishedSharedSandbox(
            SandboxScope scope,
            SandboxKeyState keyState,
            CompletableFuture<String> inFlight,
            String sharedKey,
            Set<String> staleSandboxIds) throws Exception {
        String sharedId = awaitSharedSandbox(inFlight);
        Optional<String> resolved = resolveSharedSandboxAfterCompletion(
                scope, sharedKey, sharedId, staleSandboxIds);
        if (resolved.isEmpty()) {
            retireCompletedSharedFuture(keyState, inFlight);
        }
        return resolved;
    }

    /**
     * Registers one caller against the single-flight state of a shared scope.
     *
     * <p>The mapping is reference counted: the last caller releases the state so the table does not
     * grow with every scope (task-level keys are effectively unbounded). A caller that fetched a
     * state just as its previous owner retired it sees {@link SandboxKeyState#isRetired} and retries
     * with a fresh state, so two state instances can never serve the same scope concurrently.</p>
     *
     * @param flightKey logical key for a direct provider, or the cohort-qualified managed key
     * @return the registered state with one more caller reference
     */
    private static SandboxKeyState acquireKeyState(Object flightKey) {
        while (true) {
            SandboxKeyState keyState = SHARED_KEY_STATES.computeIfAbsent(
                    flightKey, ignored -> new SandboxKeyState());
            synchronized (keyState) {
                if (keyState.isRetired) {
                    continue;
                }
                keyState.references++;
                return keyState;
            }
        }
    }

    /**
     * Releases one caller. The state is detached from {@link #SHARED_KEY_STATES} only when the last
     * caller finishes and no leader is in flight; removal happens under the state monitor so a
     * concurrent caller cannot observe the retired state and a fresh state at the same time.
     *
     * @param flightKey key previously used by {@link #acquireKeyState(Object)}
     * @param keyState state previously returned by {@link #acquireKeyState(Object)}
     */
    private static void releaseKeyState(Object flightKey, SandboxKeyState keyState) {
        synchronized (keyState) {
            keyState.references--;
            if (keyState.references == 0 && keyState.inFlight == null && !keyState.isRetired) {
                keyState.isRetired = true;
                SHARED_KEY_STATES.remove(flightKey, keyState);
            }
        }
    }

    private static String awaitSharedSandbox(CompletableFuture<String> inFlight) throws Exception {
        try {
            return inFlight.get();
        } catch (InterruptedException exception) {
            // Keep the shared future alive: only this waiter is interrupted.
            InterruptSignals.restoreCurrentThread();
            throw exception;
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof Exception checkedException) {
                throw checkedException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        }
    }

    /**
     * Validates a completed single-flight result against the cache that is current <em>now</em>.
     *
     * <p>A completed future is only a hint. Between {@code complete} and the caller resuming, a
     * DELETE/clear can invalidate the id the future carries, and a concurrent caller can publish
     * a replacement. Returning the cached id when it still matches keeps the fast path; adopting a
     * different usable id keeps callers on the newest generation; an empty result abandons an id
     * that is gone (or stale for this operation) so the caller retries.</p>
     *
     * @param scope cache and single-flight identity of the provider generation
     * @param sharedKey shared-scope cache key
     * @param completedSandboxId id carried by the completed single-flight future
     * @param staleSandboxIds ids that the calling operation already declared unusable
     * @return the usable current id, or empty when the caller must retry
     */
    private static Optional<String> resolveSharedSandboxAfterCompletion(
            SandboxScope scope, String sharedKey, String completedSandboxId, Set<String> staleSandboxIds) {
        String current = scope.sandboxIds().get(sharedKey);
        if (Objects.equals(current, completedSandboxId)) {
            return isUsableSharedSandboxId(current, staleSandboxIds)
                    ? Optional.of(current) : Optional.empty();
        }
        // A different id is newer by publication order; adopt it instead of returning the
        // completed id. An empty/missing cache means the completed id was deleted or cleared.
        return isUsableSharedSandboxId(current, staleSandboxIds)
                ? Optional.of(current) : Optional.empty();
    }

    /**
     * Detaches a completed future that no longer carries a usable id, so the next loop iteration
     * can become the leader instead of re-reading the same stale value. The future is not
     * cancelled: waiters already registered on it still observe the original outcome.
     *
     * @param keyState per-scope single-flight state that owns {@code completedFuture}
     * @param completedFuture completed future to detach when it is still the current slot
     */
    private static void retireCompletedSharedFuture(
            SandboxKeyState keyState, CompletableFuture<String> completedFuture) {
        synchronized (keyState) {
            if (keyState.inFlight == completedFuture && completedFuture.isDone()) {
                keyState.inFlight = null;
            }
        }
    }

    /**
     * Resolves a gateway history endpoint without ever creating a sandbox.
     *
     * <p>A gateway-stored history id may only be used when this call starts with no in-flight
     * create/recreate and no published replacement. If an in-flight operation exists, this caller
     * waits and shares its new id or failure instead of reading the cache directly and racing past
     * it. Once this caller has waited, an emptied cache means the shared id was deleted, so it
     * fails explicitly rather than falling back to (and resurrecting) the history id. The history
     * id is never written back into the shared cache.</p>
     *
     * @param scope cache and single-flight identity of the provider generation
     * @param sharedKey shared-scope cache key
     * @param historySandboxId gateway-stored historical id used only when nothing else resolves
     * @return the shared id, the history id for a first call, or a freshly resolved replacement
     * @throws Exception when an in-flight create/recreate fails or this caller is interrupted
     */
    private static String resolveSharedSandboxWithoutCreating(
            SandboxScope scope, String sharedKey, String historySandboxId) throws Exception {
        SandboxKeyState keyState = acquireKeyState(scope.flightKey());
        boolean hasWaited = false;
        try {
            while (true) {
                CompletableFuture<String> inFlight;
                synchronized (keyState) {
                    inFlight = keyState.inFlight;
                    if (inFlight == null) {
                        String cached = scope.sandboxIds().get(sharedKey);
                        if (isUsableSharedSandboxId(cached, Set.of())) {
                            return cached;
                        }
                        if (hasWaited) {
                            throw new IOException("Shared JiuwenBox sandbox was deleted while resolving the "
                                    + "gateway history endpoint; refusing to fall back to " + historySandboxId);
                        }
                        return historySandboxId;
                    }
                }
                String sharedId = awaitSharedSandbox(inFlight);
                hasWaited = true;
                Optional<String> resolved = resolveSharedSandboxAfterCompletion(
                        scope, sharedKey, sharedId, Set.of());
                if (resolved.isPresent()) {
                    return resolved.get();
                }
                retireCompletedSharedFuture(keyState, inFlight);
            }
        } finally {
            releaseKeyState(scope.flightKey(), keyState);
        }
    }

    private static String createSandboxWithPreservedFiles(
            JiuwenBoxClient client,
            Map<String, Object> createOptions,
            Object preserveFilesUpload) throws Exception {
        String sandboxId = client.createSandbox(createOptions);
        // Preserve files are part of the sandbox readiness contract; finish them before the id is
        // published so other providers cannot execute against a half-prepared sandbox.
        uploadPreserveFilesSync(client, sandboxId, preserveFilesUpload);
        return sandboxId;
    }

    private static void deleteStaleSandboxes(
            JiuwenBoxClient client,
            SandboxScope scope,
            String sharedKey,
            List<String> staleSandboxIds,
            String currentSandboxId) {
        if (staleSandboxIds == null || staleSandboxIds.isEmpty()) {
            return;
        }
        for (String staleSandboxId : staleSandboxIds) {
            if (staleSandboxId == null || staleSandboxId.isBlank()
                    || Objects.equals(staleSandboxId, currentSandboxId)) {
                continue;
            }
            try {
                client.deleteSandbox(staleSandboxId);
            } catch (InterruptedException exception) {
                InterruptSignals.restoreCurrentThread();
                invalidateSharedSandboxId(scope.sandboxIds(), sharedKey, staleSandboxId);
                return;
            } catch (Exception ignored) {
                // Keep the new sandbox even if stale cleanup partially fails.
            }
            invalidateSharedSandboxId(scope.sandboxIds(), sharedKey, staleSandboxId);
        }
    }

    static List<String> clearSharedSandbox(String baseUrl) {
        String sharedKey = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        List<String> removed = new ArrayList<>();
        synchronized (SHARED_LOCK) {
            List<String> keysToDelete = SHARED_SANDBOX_IDS.keySet().stream()
                    .filter(key -> key.startsWith(sharedKey))
                    .toList();
            for (String key : keysToDelete) {
                String sandboxId = SHARED_SANDBOX_IDS.remove(key);
                if (sandboxId != null && !sandboxId.isBlank() && !removed.contains(sandboxId)) {
                    removed.add(sandboxId);
                }
            }
        }
        return removed;
    }

    static String forceRecreateJiuwenBoxSandbox(
            SandboxRecreationRequest request) throws Exception {
        List<String> staleSandboxIds = new ArrayList<>();
        if (request.extraStaleSandboxIds() != null) {
            for (String sandboxId : request.extraStaleSandboxIds()) {
                if (sandboxId != null && !sandboxId.isBlank() && !staleSandboxIds.contains(sandboxId)) {
                    staleSandboxIds.add(sandboxId);
                }
            }
        }
        Set<String> staleIdSet = staleSandboxIds.isEmpty()
                ? Set.of()
                : Set.copyOf(staleSandboxIds);
        try (JiuwenBoxClient client = new JiuwenBoxClient(request.baseUrl(), request.timeoutSeconds())) {
            String sandboxId = acquireSharedSandbox(
                    request.sharedKey(),
                    staleIdSet,
                    () -> createSandboxWithPreservedFiles(
                            client,
                            request.createOptions(),
                            request.preserveFilesUpload()));
            deleteStaleSandboxes(client, SandboxScope.direct(request.sharedKey()), request.sharedKey(),
                    staleSandboxIds, sandboxId);
            return sandboxId;
        }
    }

    static String buildSharedScopeKey(String baseUrl, Map<String, Object> createOptions) {
        String normalizedBase = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        if (createOptions == null || createOptions.isEmpty()) {
            return normalizedBase;
        }
        try {
            return normalizedBase + "|" + SORTED_JSON.writeValueAsString(new TreeMap<>(createOptions));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize sandbox create options", exception);
        }
    }

    static int resolveRecreateRetries() {
        String raw = System.getenv("JIUWENBOX_SANDBOX_RECREATE_RETRIES");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_RECREATE_RETRIES;
        }
        try {
            return Math.max(Integer.parseInt(raw), 0);
        } catch (NumberFormatException exception) {
            return DEFAULT_RECREATE_RETRIES;
        }
    }

    private static String readStreamSafely(InputStream inputStream) {
        try (InputStream in = inputStream; ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            in.transferTo(outputStream);
            return outputStream.toString(StandardCharsets.UTF_8);
        } catch (IOException exception) {
            return "";
        }
    }

    private static String firstToken(String command) {
        int whitespace = command.indexOf(' ');
        return whitespace < 0 ? command : command.substring(0, whitespace);
    }

    private static boolean matchesGlob(String text, String pattern) {
        StringBuilder regex = new StringBuilder("^");
        for (int index = 0; index < pattern.length(); index++) {
            char ch = pattern.charAt(index);
            switch (ch) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                case '.', '(', ')', '[', ']', '{', '}', '^', '$', '+', '|', '\\' -> regex.append('\\').append(ch);
                default -> regex.append(ch);
            }
        }
        regex.append('$');
        return text.matches(regex.toString());
    }

    private static boolean isExecutableOnPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return false;
        }
        String[] pathEntries = path.split(Pattern.quote(java.io.File.pathSeparator));
        List<String> suffixes = isWindows()
                ? List.of(".exe", ".cmd", ".bat", "")
                : List.of("");
        for (String entry : pathEntries) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            for (String suffix : suffixes) {
                Path candidate = Paths.get(entry, executable + suffix);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static boolean asBoolean(Object value, boolean defaultValue) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value == null) {
            return defaultValue;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    static int asInt(Object value, int defaultValue) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    record TimeoutConfig(Integer idleTimeout, Integer idleCheckInterval) {
    }

    record SandboxRecreationRequest(
            String sharedKey,
            String baseUrl,
            Map<String, Object> createOptions,
            double timeoutSeconds,
            Object preserveFilesUpload,
            List<String> extraStaleSandboxIds) {
    }

    record LocalProcessResult(String stdout, String stderr, int exitCode) {
    }

    record UploadPair(Path hostPath, String sandboxPath) {
    }

    @FunctionalInterface
    interface CheckedFunction<T, R> {
        R apply(T value) throws Exception;
    }

    @FunctionalInterface
    private interface SandboxCreator {
        /**
         * Creates one sandbox and finishes preserve-file uploads before returning.
         *
         * @return the physical sandbox id; must not be blank
         * @throws Exception when the create or preserve upload fails
         */
        String create() throws Exception;
    }

    @FunctionalInterface
    private interface SandboxPublisher {
        /**
         * Publishes a created sandbox id for the shared scope.
         *
         * @param sharedKey shared-scope cache key
         * @param sandboxId physical sandbox id that was just created
         * @throws Exception when publication rejects the id
         */
        void publish(String sharedKey, String sandboxId) throws Exception;
    }

    /**
     * Cache and single-flight identity for one provider.
     *
     * <p>Directly constructed providers (no gateway scope) keep the historical process-static
     * cache and a plain logical-key flight slot. Gateway-managed providers use the cohort map
     * carried by their {@link SandboxLifecycleProvider.ProviderScope} and a
     * {@link ManagedFlightKey}, so providers of the same executable generation share one create
     * while a rotated generation never joins (or receives the failure of) a released generation's
     * in-flight create.</p>
     *
     * @param sandboxIds published-id cache of this provider's generation
     * @param flightKey key used to register the single-flight create/recreate slot
     */
    private record SandboxScope(ConcurrentMap<String, String> sandboxIds, Object flightKey) {

        static SandboxScope direct(String sharedKey) {
            return new SandboxScope(SHARED_SANDBOX_IDS, sharedKey);
        }

        static SandboxScope managed(String sharedKey, SandboxLifecycleProvider.ProviderScope generation) {
            return new SandboxScope(generation.sharedSandboxIds(), new ManagedFlightKey(sharedKey, generation));
        }
    }

    /** ProviderScope is an opaque identity even when two generations contain identical cached IDs. */
    private record ManagedFlightKey(String sharedKey, SandboxLifecycleProvider.ProviderScope generation) {
    }

    // One leader election result: a cached id, or the future to lead or wait on.
    private record SharedAttempt(
            Optional<CompletableFuture<String>> inFlight,
            boolean isLeader,
            Optional<String> cachedSandboxId) {
    }

    /** In-flight create/recreate slot for one shared scope; guarded by its own monitor. */
    private static final class SandboxKeyState {
        private CompletableFuture<String> inFlight;
        private int references;
        private boolean isRetired;
    }

    /**
     * Mirrors Python's {@code _JiuwenBoxProviderMixin} in
     * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
     */
    static final class ProviderState {

        private final SandboxEndpoint endpoint;
        private final SandboxGatewayConfig config;
        private final int timeoutSeconds;

        /**
         * Gateway generation scope this provider belongs to; empty for a directly constructed
         * provider that keeps the process-static cache.
         */
        private final Optional<SandboxLifecycleProvider.ProviderScope> providerScope;
        private JiuwenBoxClient client;
        private volatile String sandboxId;

        /** True once a create/recreate resolved the id locally instead of an explicit pin. */
        private volatile boolean isSandboxIdResolved;

        /** Number of gateway hook calls whose tentative publication has not settled; guarded by this. */
        private int tentativePublicationsInFlight;

        ProviderState(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
            this.config = config;
            this.timeoutSeconds = resolveProviderTimeoutSeconds(config);
            this.providerScope = resolveProviderScope(config);
            this.sandboxId = endpoint.sandboxId();
        }

        /**
         * Extracts the gateway generation scope from the internal provider parameters.
         *
         * <p>A scope is present only on providers the gateway created for a managed sandbox. It is
         * one opaque cohort for every executable provider (FS/shell/code) of the same generation;
         * its map must be used for every managed cached-id operation so a released generation can
         * never read, publish over, or invalidate the next generation's id. Directly constructed
         * providers carry no scope and keep the historical static cache behavior.</p>
         *
         * @param config provider configuration supplied by the gateway or by a direct caller
         * @return the generation scope, or empty for a direct provider
         */
        private static Optional<SandboxLifecycleProvider.ProviderScope> resolveProviderScope(
                SandboxGatewayConfig config) {
            if (config == null || config.getParams() == null) {
                return Optional.empty();
            }
            Object rawScope = config.getParams().get(SandboxLifecycleProvider.SANDBOX_PROVIDER_SCOPE_PARAM);
            return rawScope instanceof SandboxLifecycleProvider.ProviderScope scope
                    ? Optional.of(scope)
                    : Optional.empty();
        }

        /**
         * Builds the cache and single-flight identity for this provider generation.
         *
         * @param sharedKey logical shared-scope key
         * @return the managed cohort scope, or the direct static scope
         */
        private SandboxScope sandboxScope(String sharedKey) {
            return providerScope
                    .map(scope -> SandboxScope.managed(sharedKey, scope))
                    .orElseGet(() -> SandboxScope.direct(sharedKey));
        }

        JiuwenBoxClient getClient() {
            if (client == null) {
                String baseUrl = baseUrl();
                if (baseUrl == null || baseUrl.isBlank()) {
                    throw new IllegalArgumentException("jiuwenbox provider requires endpoint.base_url");
                }
                client = new JiuwenBoxClient(baseUrl, timeoutSeconds, resolveInjectedHttpClient(),
                    resolveAuthHeaders());
            }
            return client;
        }

        private java.net.http.HttpClient resolveInjectedHttpClient() {
            if (config == null || config.getParams() == null) {
                return null;
            }
            Object injected = config.getParams().get("_ojw_http_client");
            return injected instanceof java.net.http.HttpClient httpClient ? httpClient : null;
        }

        @SuppressWarnings("unchecked")
        private Map<String, String> resolveAuthHeaders() {
            if (config == null || config.getParams() == null) {
                return Map.of();
            }
            Object headers = config.getParams().get("_ojw_auth_headers");
            return headers instanceof Map<?, ?> map ? (Map<String, String>) map : Map.of();
        }

        Map<String, Object> launcherExtraParams() {
            SandboxLauncherConfig launcherConfig = config == null ? null : config.getLauncherConfig();
            if (launcherConfig == null) {
                return Map.of();
            }
            Map<String, Object> extraParams = launcherConfig.getExtraParams();
            if (extraParams != null) {
                return extraParams;
            }
            return Map.of();
        }

        Map<String, Object> sandboxCreateOptionsFromLauncherExtraParams() {
            Map<String, Object> extraParams = launcherExtraParams();
            Map<String, Object> options = new LinkedHashMap<>();
            Object policy = extraParams.get("policy");
            if (policy instanceof Map<?, ?> rawMap) {
                options.put("policy", new LinkedHashMap<>((Map<?, ?>) rawMap));
            }
            Object policyMode = extraParams.get("policy_mode");
            if (policyMode instanceof String text && !text.isBlank()) {
                options.put("policy_mode", text);
            } else if (policyMode instanceof Enum<?> enumValue) {
                options.put("policy_mode", enumValue.name().toLowerCase());
            }
            return options;
        }

        String sharedScopeKey() {
            return sharedScopeKey(sandboxCreateOptionsFromLauncherExtraParams());
        }

        private String sharedScopeKey(Map<String, Object> createOptions) {
            String sharedKey = buildSharedScopeKey(baseUrl(), createOptions);
            Object isolationKey = config == null || config.getParams() == null
                    ? null
                    : config.getParams().get(SandboxLifecycleProvider.ISOLATION_KEY_PARAM);
            if (isolationKey == null || String.valueOf(isolationKey).isBlank()) {
                return sharedKey;
            }
            String scope = String.valueOf(isolationKey);
            return sharedKey + "|scope=" + scope.length() + ":" + scope;
        }

        String currentSandboxId() {
            return sandboxId;
        }

        CompletableFuture<Void> deleteSandbox(String physicalSandboxId, Executor executor) {
            if (physicalSandboxId == null || physicalSandboxId.isBlank()) {
                return CompletableFuture.completedFuture(null);
            }
            return CompletableFuture.runAsync(() -> deleteSandboxSync(physicalSandboxId), executor);
        }

        private void deleteSandboxSync(String physicalSandboxId) {
            try {
                getClient().deleteSandbox(physicalSandboxId);
            } catch (InterruptedException exception) {
                // End this asynchronous operation and propagate interruption through its future.
                throw new CompletionException("Interrupted while deleting JiuwenBox sandbox", exception);
            } catch (IOException exception) {
                throw new CompletionException("Failed to delete JiuwenBox sandbox", exception);
            }
            String sharedKey = sharedScopeKey();
            invalidateSharedSandboxId(sandboxScope(sharedKey).sandboxIds(), sharedKey, physicalSandboxId);
        }

        String sandboxIdFromLauncherExtraParams() {
            Object value = launcherExtraParams().get("sandbox_id");
            return value instanceof String text && !text.isBlank() ? text : null;
        }

        TimeoutConfig idleTimeoutFromLauncher() {
            SandboxLauncherConfig launcherConfig = config == null ? null : config.getLauncherConfig();
            Integer idleTimeout = launcherConfig == null ? null : launcherConfig.getIdleTtlSeconds();
            Object rawCheck = launcherExtraParams().get("idle_check_interval");
            Integer idleCheckInterval = rawCheck instanceof Boolean
                    ? null
                    : rawCheck instanceof Number number ? number.intValue() : null;
            return new TimeoutConfig(idleTimeout, idleCheckInterval);
        }

        void configureServerIdleTimeout() {
            TimeoutConfig timeoutConfig = idleTimeoutFromLauncher();
            if (timeoutConfig.idleTimeout() == null && timeoutConfig.idleCheckInterval() == null) {
                return;
            }
            String baseUrl = baseUrl();
            String cacheKey = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
            while (true) {
                CompletableFuture<Boolean> inFlight;
                boolean isLeader = false;
                synchronized (IDLE_TIMEOUT_CACHE_LOCK) {
                    if (Objects.equals(IDLE_TIMEOUT_CACHE.get(cacheKey), timeoutConfig)) {
                        return;
                    }
                    inFlight = IDLE_TIMEOUT_INFLIGHT.get(cacheKey);
                    if (inFlight == null) {
                        inFlight = new CompletableFuture<>();
                        IDLE_TIMEOUT_INFLIGHT.put(cacheKey, inFlight);
                        isLeader = true;
                    }
                }
                if (!isLeader) {
                    if (!awaitIdleTimeoutApplication(inFlight)) {
                        // The leader already failed; do not turn every waiter into another PUT.
                        return;
                    }
                    // The leader may have applied a different TimeoutConfig; re-check and apply
                    // this one sequentially if needed.
                    continue;
                }
                boolean isApplied = false;
                try {
                    getClient().setIdleTimeout(timeoutConfig.idleTimeout(), timeoutConfig.idleCheckInterval());
                    synchronized (IDLE_TIMEOUT_CACHE_LOCK) {
                        IDLE_TIMEOUT_CACHE.put(cacheKey, timeoutConfig);
                    }
                    isApplied = true;
                } catch (InterruptedException exception) {
                    InterruptSignals.restoreCurrentThread();
                    // Idle-timeout propagation is hygiene, not a hard blocker.
                } catch (Exception ignored) {
                    // Idle-timeout propagation is hygiene, not a hard blocker.
                } finally {
                    inFlight.complete(isApplied);
                    synchronized (IDLE_TIMEOUT_CACHE_LOCK) {
                        if (IDLE_TIMEOUT_INFLIGHT.get(cacheKey) == inFlight) {
                            IDLE_TIMEOUT_INFLIGHT.remove(cacheKey);
                        }
                    }
                }
                return;
            }
        }

        /**
         * Waits for the leader's per-base-URL timeout PUT to finish.
         *
         * @param inFlight future completed with whether the leader applied its configuration
         * @return {@code true} when the leader applied a configuration, {@code false} otherwise
         */
        private boolean awaitIdleTimeoutApplication(CompletableFuture<Boolean> inFlight) {
            try {
                // Wait for the single per-base-URL PUT instead of issuing a duplicate one.
                return inFlight.get();
            } catch (InterruptedException exception) {
                InterruptSignals.restoreCurrentThread();
                return false;
            } catch (ExecutionException exception) {
                return false;
            }
        }

        String getSandboxId() throws Exception {
            String sharedKey = sharedScopeKey();
            SandboxScope scope = sandboxScope(sharedKey);
            Optional<String> explicitPin = explicitSandboxId();
            if (explicitPin.isPresent()) {
                // An explicit env/launcher/direct-endpoint pin is a deliberate target. It outranks
                // a gateway endpoint history hint and the shared cache, so the operation never
                // lands on a different sandbox for the same scope. A locally created/recreated id
                // stays authoritative so a recovered pin is not re-applied over it.
                String resolvedSandboxId;
                synchronized (this) {
                    // A publication action may already have exposed its tentative B locally. Wait
                    // for the hook and any failure cleanup before adopting or calling back that id.
                    awaitTentativePublications();
                    if (!isSandboxIdResolved || sandboxId == null || sandboxId.isBlank()) {
                        sandboxId = explicitPin.get();
                        // A pin only seeds an empty cache; a newer id published by create/recreate
                        // wins because the seed uses putIfAbsent.
                        seedSharedSandboxId(scope.sandboxIds(), sharedKey, explicitPin.get());
                    }
                    // Callback and return the exact id accepted under the monitor. A later
                    // publication can change the field, but cannot turn this call into a callback
                    // for its own still-tentative id.
                    resolvedSandboxId = sandboxId;
                }
                publishSandboxId(resolvedSandboxId);
                return resolvedSandboxId;
            }

            String gatewayHistoryId = endpoint.sandboxId();
            if (gatewayHistoryId == null || gatewayHistoryId.isBlank()) {
                String resolved = acquireSharedSandbox(
                        scope,
                        sharedKey,
                        Set.of(),
                        () -> {
                            configureServerIdleTimeout();
                            return createSandboxWithPreservedFiles(
                                    getClient(),
                                    sandboxCreateOptionsFromLauncherExtraParams(),
                                    launcherExtraParams().get("preserve_files_upload"));
                        },
                        sharedSandboxPublisher(scope));
                adoptSharedSandboxResolution(scope, sharedKey, resolved);
            } else {
                // A gateway endpoint id is a historical hint. Never read the cache directly here:
                // that would bypass an in-flight create/recreate and could resurrect a deleted id.
                // The resolve helper waits for in-flight work without creating, and only falls
                // back to the history id when this call started with nothing in flight.
                String resolved = resolveSharedSandboxWithoutCreating(scope, sharedKey, gatewayHistoryId);
                adoptSharedSandboxResolution(scope, sharedKey, resolved);
            }
            publishSandboxId();
            return sandboxId;
        }

        /**
         * Returns the sandbox id this provider was explicitly asked to use, or an empty result
         * when the only endpoint id is a gateway-issued historical hint.
         *
         * <p>The gateway stores the physical id it last observed and hands it back as an endpoint
         * on a later process start. That hint may already be stale, so it must not outrank a pin
         * (env or launcher {@code sandbox_id}) or an id later published by a create/recreate. A
         * directly constructed endpoint, by contrast, is an explicit pin.</p>
         *
         * @return the explicit pin, or empty when no explicit pin exists
         */
        private Optional<String> explicitSandboxId() {
            String envSandboxId = System.getenv("JIUWENBOX_SANDBOX_ID");
            if (envSandboxId != null && !envSandboxId.isBlank()) {
                return Optional.of(envSandboxId);
            }
            String launcherSandboxId = sandboxIdFromLauncherExtraParams();
            if (launcherSandboxId != null) {
                return Optional.of(launcherSandboxId);
            }
            if (endpointIdIsGatewayHistory()) {
                return Optional.empty();
            }
            String endpointSandboxId = endpoint.sandboxId();
            return endpointSandboxId == null || endpointSandboxId.isBlank()
                    ? Optional.empty() : Optional.of(endpointSandboxId);
        }

        /**
         * The gateway attaches this internal callback to every provider it creates from a stored
         * sandbox record ({@code SandboxGateway.providerConfig}); a directly constructed endpoint
         * never carries it. Its presence marks {@link SandboxEndpoint#sandboxId()} as gateway
         * history rather than an explicit pin.
         *
         * @return {@code true} when the endpoint id came from gateway history
         */
        private boolean endpointIdIsGatewayHistory() {
            return config != null && config.getParams() != null
                    && config.getParams()
                            .get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM) instanceof Consumer<?>;
        }

        <T> T executeWithSandboxRetry(CheckedFunction<String, T> operation) throws Exception {
            int maxRetries = resolveRecreateRetries();
            Exception last = null;
            String staleSandboxId = getSandboxId();
            for (int attempt = 0; attempt <= maxRetries; attempt++) {
                String currentSandboxId = attempt == 0 ? staleSandboxId : recreateSandboxAfterLoss(staleSandboxId);
                if (attempt > 0) {
                    Thread.sleep(RECREATE_RETRY_SLEEP_MILLIS);
                }
                try {
                    return operation.apply(currentSandboxId);
                } catch (Exception exception) {
                    if (!isSandboxNotFoundError(exception)) {
                        throw exception;
                    }
                    last = exception;
                    staleSandboxId = currentSandboxId;
                }
            }
            throw last == null ? new IllegalStateException("sandbox retry failed") : last;
        }

        String recreateSandboxAfterLoss(String staleSandboxId) throws Exception {
            String baseUrl = baseUrl();
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalArgumentException("jiuwenbox provider requires endpoint.base_url");
            }
            Map<String, Object> createOptions = sandboxCreateOptionsFromLauncherExtraParams();
            Object preserveFilesUpload = launcherExtraParams().get("preserve_files_upload");
            String sharedKey = sharedScopeKey(createOptions);
            return recreateSandboxAfterLoss(staleSandboxId, createOptions, preserveFilesUpload, sharedKey);
        }

        private String recreateSandboxAfterLoss(
                String staleSandboxId,
                Map<String, Object> createOptions,
                Object preserveFilesUpload,
                String sharedKey) throws Exception {
            Set<String> staleSandboxIds = staleSandboxId == null || staleSandboxId.isBlank()
                    ? Set.of()
                    : Set.of(staleSandboxId);
            String current = sandboxIdFromLauncherExtraParams();
            if (current != null && !current.isBlank() && !staleSandboxIds.contains(current)) {
                synchronized (this) {
                    sandboxId = current;
                    isSandboxIdResolved = true;
                }
                publishSandboxId();
                return current;
            }
            // Recreate shares the same per-scope single-flight slot as a cold create: a concurrent
            // cold create either publishes the id this recreate adopts, or waits for this recreate.
            SandboxScope scope = sandboxScope(sharedKey);
            String newId = acquireSharedSandbox(
                    scope,
                    sharedKey,
                    staleSandboxIds,
                    () -> createSandboxWithPreservedFiles(getClient(), createOptions, preserveFilesUpload),
                    sharedSandboxPublisher(scope));
            adoptSharedSandboxResolution(scope, sharedKey, newId);
            String adoptedId = sandboxId;
            publishSandboxId();
            if (!staleSandboxIds.isEmpty()) {
                deleteStaleSandboxes(getClient(), scope, sharedKey,
                        new ArrayList<>(staleSandboxIds), adoptedId);
            }
            return adoptedId;
        }

        /**
         * Waits with the provider monitor held; {@code wait()} releases it for the publication
         * action and cleanup. The loop re-checks after every wake-up, including spurious ones.
         *
         * @throws InterruptedException if this waiter is interrupted; its interrupt status is restored
         */
        private void awaitTentativePublications() throws InterruptedException {
            while (tentativePublicationsInFlight > 0) {
                try {
                    wait();
                } catch (InterruptedException exception) {
                    InterruptSignals.restoreCurrentThread();
                    throw exception;
                }
            }
        }

        private void markTentativePublicationInFlight() {
            synchronized (this) {
                tentativePublicationsInFlight++;
            }
        }

        private void clearTentativePublicationInFlight() {
            synchronized (this) {
                tentativePublicationsInFlight--;
                if (tentativePublicationsInFlight == 0) {
                    notifyAll();
                }
            }
        }

        /**
         * Publishes a created id through the gateway hook when present. The hook validates, under
         * the gateway store lock, that this provider is still cached and no release is pending;
         * only then does it publish the shared cache and update the record. A rejected publication
         * means a release detached this provider while it was creating, so the physical sandbox is
         * deleted best effort and this generation is failed instead of being resurrected.
         *
         * @param scope shared cache of the provider generation
         * @return the publisher that either forwards to the generation cache or runs the gateway hook
         */
        private SandboxPublisher sharedSandboxPublisher(SandboxScope scope) {
            Optional<SandboxLifecycleProvider.SandboxPublicationHook> hook = publicationHook();
            if (hook.isEmpty()) {
                // Directly constructed providers keep the original publication path.
                return (key, createdSandboxId) ->
                        publishSharedSandboxId(scope.sandboxIds(), key, createdSandboxId);
            }
            SandboxLifecycleProvider.SandboxPublicationHook gatewayHook = hook.get();
            return (sharedKey, createdSandboxId) -> {
                markTentativePublicationInFlight();
                try {
                    boolean isPublished;
                    try {
                        // The action runs inside the gateway store critical section together with the
                        // generation-cache publish and record update. Advancing the local provider state
                        // there closes the window where a release between complete() and acquire()
                        // would still see the old id and fail to find/delete the freshly published B.
                        isPublished = gatewayHook.publish(createdSandboxId, () -> {
                            // Same monitor as the post-acquire resolution commit: a delayed old call
                            // can never roll the provider's local id back after this publication.
                            synchronized (ProviderState.this) {
                                sandboxId = createdSandboxId;
                                isSandboxIdResolved = true;
                                // The released generation writes into its own cohort cache; a rotated
                                // generation has a different map and can never observe this id.
                                publishSharedSandboxId(scope.sandboxIds(), sharedKey, createdSandboxId);
                            }
                        });
                    } catch (SandboxLifecycleProvider.PublicationCommitUnknownException exception) {
                        // The gateway could not prove whether its store committed B. Keep the
                        // physical sandbox: compensation could delete the authoritative generation.
                        throw new IOException("JiuwenBox sandbox publication commit outcome is unknown for "
                                + createdSandboxId, exception);
                    } catch (RuntimeException exception) {
                        discardRejectedSandbox(scope, sharedKey, createdSandboxId);
                        throw new IOException("Failed to publish JiuwenBox sandbox " + createdSandboxId, exception);
                    }
                    if (!isPublished) {
                        discardRejectedSandbox(scope, sharedKey, createdSandboxId);
                        throw new IOException("JiuwenBox sandbox " + createdSandboxId
                                + " was created after its provider was released; publication rejected");
                    }
                } finally {
                    clearTentativePublicationInFlight();
                }
            };
        }

        /**
         * Commits a resolved shared id into the provider-local state under the same monitor used
         * by the gateway publication action. Directly constructed providers (no gateway hook)
         * keep their original assignment semantics. Gateway-managed providers adopt the current
         * generation cache when it is usable, so a delayed older call cannot roll the local id back
         * from a published B to an old A, while a genuinely newer C is still adopted. The read is
         * always scoped to this provider's cohort, never to another generation's cache.
         *
         * @param scope cache and single-flight identity of the provider generation
         * @param sharedKey shared-scope cache key
         * @param acquiredSandboxId id resolved by the single-flight create/recreate
         */
        private void adoptSharedSandboxResolution(
                SandboxScope scope, String sharedKey, String acquiredSandboxId) {
            if (publicationHook().isEmpty()) {
                synchronized (this) {
                    sandboxId = acquiredSandboxId;
                    isSandboxIdResolved = true;
                }
                return;
            }
            synchronized (this) {
                String cached = scope.sandboxIds().get(sharedKey);
                if (isUsableSharedSandboxId(cached, Set.of())) {
                    sandboxId = cached;
                    isSandboxIdResolved = true;
                    return;
                }
                if (isSandboxIdResolved && isUsableSharedSandboxId(sandboxId, Set.of())) {
                    return;
                }
                if (isUsableSharedSandboxId(acquiredSandboxId, Set.of())) {
                    sandboxId = acquiredSandboxId;
                    isSandboxIdResolved = true;
                    return;
                }
                sandboxId = acquiredSandboxId;
                isSandboxIdResolved = true;
            }
        }

        private Optional<SandboxLifecycleProvider.SandboxPublicationHook> publicationHook() {
            if (config == null || config.getParams() == null) {
                return Optional.empty();
            }
            Object hook = config.getParams().get(SandboxLifecycleProvider.SANDBOX_PUBLICATION_HOOK_PARAM);
            return hook instanceof SandboxLifecycleProvider.SandboxPublicationHook publicationHook
                    ? Optional.of(publicationHook)
                    : Optional.empty();
        }

        private void discardRejectedSandbox(
                SandboxScope scope, String sharedKey, String createdSandboxId) {
            // Undo only this tentative publication. A newer resolved id must remain intact.
            synchronized (ProviderState.this) {
                if (Objects.equals(sandboxId, createdSandboxId)) {
                    sandboxId = null;
                    isSandboxIdResolved = false;
                }
                invalidateSharedSandboxId(scope.sandboxIds(), sharedKey, createdSandboxId);
            }
            // Network cleanup stays outside both the provider and shared-cache monitors.
            try {
                getClient().deleteSandbox(createdSandboxId);
            } catch (InterruptedException exception) {
                InterruptSignals.restoreCurrentThread();
            } catch (Exception ignored) {
                // Best effort: the publication is already rejected and the id stays out of caches.
            }
        }

        private void publishSandboxId() {
            publishSandboxId(sandboxId);
        }

        @SuppressWarnings("unchecked")
        private void publishSandboxId(String publishedSandboxId) {
            if (config == null || config.getParams() == null
                    || publishedSandboxId == null || publishedSandboxId.isBlank()) {
                return;
            }
            Object callback = config.getParams().get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM);
            if (callback instanceof Consumer<?> consumer) {
                ((Consumer<String>) consumer).accept(publishedSandboxId);
            }
        }

        String baseUrl() {
            if (endpoint.baseUrl() != null && !endpoint.baseUrl().isBlank()) {
                return endpoint.baseUrl();
            }
            SandboxLauncherConfig launcherConfig = config == null ? null : config.getLauncherConfig();
            if (launcherConfig instanceof PreDeployLauncherConfig preDeployLauncherConfig) {
                return preDeployLauncherConfig.getBaseUrl();
            }
            return null;
        }
    }

    /**
     * Mirrors Python's {@code _JiuwenBoxClient} in
     * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
     */
    static final class JiuwenBoxClient implements AutoCloseable {

        private final String baseUrl;
        private final double timeoutSeconds;
        private final HttpClient httpClient;
        private final Map<String, String> authHeaders;

        JiuwenBoxClient(String baseUrl, double timeoutSeconds) {
            this(baseUrl, timeoutSeconds, null, Map.of());
        }

        JiuwenBoxClient(String baseUrl, double timeoutSeconds, HttpClient injectedClient,
            Map<String, String> authHeaders) {
            this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl").replaceAll("/+$", "");
            this.timeoutSeconds = timeoutSeconds <= 0 ? 30.0d : timeoutSeconds;
            // Sandbox services are plain HTTP/1.1; the JDK default (HTTP/2) would attempt an
            // h2c upgrade on every fresh cleartext connection, which HTTP/1.1-only servers reject.
            this.httpClient = injectedClient != null ? injectedClient : HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(30))
                    .build();
            this.authHeaders = authHeaders != null ? Map.copyOf(authHeaders) : Map.of();
        }

        private HttpRequest.Builder applyAuth(HttpRequest.Builder builder) {
            for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
            }
            return builder;
        }

        String createSandbox(Map<String, Object> createOptions) throws IOException, InterruptedException {
            Map<String, Object> body = createOptions == null ? Map.of() : createOptions;
            HttpRequest request = applyAuth(HttpRequest.newBuilder(resolveUri("/api/v1/sandboxes", Map.of()))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(AioProviderSupport.JSON.writeValueAsString(body), StandardCharsets.UTF_8)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            ensureSuccess(response.statusCode(), response.body(), "POST", request.uri());
            JsonNode payload = AioProviderSupport.JSON.readTree(response.body());
            return payload.path("id").asText();
        }

        void setIdleTimeout(Integer idleTimeout, Integer idleCheckInterval) throws IOException, InterruptedException {
            Map<String, Object> body = new LinkedHashMap<>();
            if (idleTimeout != null) {
                body.put("idle_timeout", idleTimeout);
            }
            if (idleCheckInterval != null) {
                body.put("idle_check_interval", idleCheckInterval);
            }
            if (body.isEmpty()) {
                return;
            }
            HttpRequest request = applyAuth(HttpRequest.newBuilder(resolveUri("/api/v1/timeout", Map.of()))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .header("content-type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(AioProviderSupport.JSON.writeValueAsString(body), StandardCharsets.UTF_8)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            ensureSuccess(response.statusCode(), response.body(), "PUT", request.uri());
        }

        void deleteSandbox(String sandboxId) throws IOException, InterruptedException {
            if (sandboxId == null || sandboxId.isBlank()) {
                return;
            }
            HttpRequest request = applyAuth(HttpRequest.newBuilder(
                            resolveUri("/api/v1/sandboxes/" + urlPath(sandboxId), Map.of()))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .DELETE())
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 404) {
                return;
            }
            ensureSuccess(response.statusCode(), response.body(), "DELETE", request.uri());
        }

        Map<String, Object> exec(
                String sandboxId,
                List<String> command,
                String cwd,
                Integer timeoutSeconds,
                Map<String, String> environment,
                String stdin) throws IOException, InterruptedException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("command", command);
            if (cwd != null && !cwd.isBlank()) {
                body.put("workdir", cwd);
            }
            if (environment != null && !environment.isEmpty()) {
                body.put("env", environment);
            }
            if (stdin != null) {
                body.put("stdin", stdin);
            }
            if (timeoutSeconds != null && timeoutSeconds > 0) {
                body.put("timeout_seconds", timeoutSeconds);
            }
            int requestTimeout = Math.max(timeoutSeconds == null ? 30 : timeoutSeconds, 30);
            HttpRequest request = applyAuth(HttpRequest.newBuilder(
                            resolveUri("/api/v1/sandboxes/" + urlPath(sandboxId) + "/exec", Map.of()))
                    .timeout(Duration.ofSeconds(requestTimeout))
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            AioProviderSupport.JSON.writeValueAsString(body),
                            StandardCharsets.UTF_8)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            ensureSuccess(response.statusCode(), response.body(), "POST", request.uri());
            return parseJsonMap(response.body(), request.uri().toString());
        }

        void uploadBytes(String sandboxId, String sandboxPath, byte[] content) throws IOException, InterruptedException {
            String boundary = "----openjiuwen-jiuwenbox-" + System.nanoTime();
            String fileName = Path.of(sandboxPath).getFileName() == null
                    ? "upload.bin"
                    : Path.of(sandboxPath).getFileName().toString();
            List<byte[]> parts = new ArrayList<>();
            parts.add(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            parts.add(content == null ? new byte[0] : content);
            parts.add(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpRequest request = applyAuth(HttpRequest.newBuilder(resolveUri(
                            "/api/v1/sandboxes/" + urlPath(sandboxId) + "/upload",
                            Map.of("sandbox_path", sandboxPath)))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .header("content-type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArrays(parts)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            ensureSuccess(response.statusCode(), response.body(), "POST", request.uri());
        }

        void appendBytes(String sandboxId, String sandboxPath, byte[] content) throws IOException, InterruptedException {
            String encodedContent = Base64.getEncoder().encodeToString(content == null ? new byte[0] : content);
            Map<String, Object> result = exec(
                    sandboxId,
                    List.of(
                            "bash",
                            "-lc",
                            "set -euo pipefail; target=\"$1\"; parent=$(dirname -- \"$target\"); mkdir -p -- \"$parent\"; base64 -d >> \"$target\"",
                            "jiuwenbox-append",
                            sandboxPath),
                    null,
                    null,
                    null,
                    encodedContent);
            if (asInt(result.get("exit_code"), 0) != 0) {
                throw new IOException(String.valueOf(result.getOrDefault("stderr",
                        result.getOrDefault("stdout", "append file failed"))));
            }
        }

        byte[] downloadBytes(String sandboxId, String sandboxPath) throws IOException, InterruptedException {
            HttpRequest request = applyAuth(HttpRequest.newBuilder(resolveUri(
                            "/api/v1/sandboxes/" + urlPath(sandboxId) + "/download",
                            Map.of("sandbox_path", sandboxPath)))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .GET())
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            ensureSuccess(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8), "GET", request.uri());
            return response.body();
        }

        List<Map<String, Object>> listFiles(
                String sandboxId,
                String path,
                boolean recursive,
                Integer maxDepth,
                boolean includeFiles,
                boolean includeDirs) throws IOException, InterruptedException {
            Map<String, String> queryParams = new LinkedHashMap<>();
            queryParams.put("sandbox_path", path);
            queryParams.put("recursive", Boolean.toString(recursive));
            queryParams.put("include_files", Boolean.toString(includeFiles));
            queryParams.put("include_dirs", Boolean.toString(includeDirs));
            if (maxDepth != null) {
                queryParams.put("max_depth", Integer.toString(maxDepth));
            }
            HttpRequest request = applyAuth(HttpRequest.newBuilder(resolveUri(
                            "/api/v1/sandboxes/" + urlPath(sandboxId) + "/files",
                            queryParams))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .GET())
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            ensureSuccess(response.statusCode(), response.body(), "GET", request.uri());
            return parseJsonItems(response.body(), "items", request.uri().toString());
        }

        List<Map<String, Object>> searchFiles(
                String sandboxId,
                String path,
                String pattern,
                List<String> excludePatterns) throws IOException, InterruptedException {
            Map<String, String> queryParams = new LinkedHashMap<>();
            queryParams.put("sandbox_path", path);
            queryParams.put("pattern", pattern);
            if (excludePatterns != null && !excludePatterns.isEmpty()) {
                queryParams.put("exclude_patterns", String.join("\u0000", excludePatterns));
            }
            HttpRequest request = applyAuth(HttpRequest.newBuilder(resolveUri(
                            "/api/v1/sandboxes/" + urlPath(sandboxId) + "/search",
                            queryParams))
                    .timeout(Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d)))
                    .GET())
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            ensureSuccess(response.statusCode(), response.body(), "GET", request.uri());
            return parseJsonItems(response.body(), "items", request.uri().toString());
        }

        boolean pathExists(String sandboxId, String sandboxPath) throws IOException, InterruptedException {
            Path path = Paths.get(sandboxPath);
            String parent = path.getParent() == null ? "/" : path.getParent().toString().replace('\\', '/');
            try {
                return listFiles(sandboxId, parent, false, null, true, true).stream()
                        .anyMatch(item -> Objects.equals(String.valueOf(item.get("path")), sandboxPath));
            } catch (JiuwenBoxHttpException exception) {
                if (exception.getStatusCode() == 404 && !isSandboxNotFoundError(exception)) {
                    return false;
                }
                throw exception;
            }
        }

        @Override
        public void close() {
            // java.net.http.HttpClient does not require explicit cleanup.
        }

        private URI resolveUri(String path, Map<String, String> queryParams) {
            String normalizedPath = path.startsWith("/") ? path : "/" + path;
            if (queryParams == null || queryParams.isEmpty()) {
                return URI.create(baseUrl + normalizedPath);
            }
            StringBuilder query = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                if (entry.getValue() == null) {
                    continue;
                }
                if (entry.getKey().equals("exclude_patterns") && entry.getValue().contains("\u0000")) {
                    for (String item : entry.getValue().split("\u0000")) {
                        if (!first) {
                            query.append('&');
                        }
                        first = false;
                        query.append(urlEncode(entry.getKey())).append('=').append(urlEncode(item));
                    }
                    continue;
                }
                if (!first) {
                    query.append('&');
                }
                first = false;
                query.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
            }
            return URI.create(baseUrl + normalizedPath + "?" + query);
        }

        private Map<String, Object> parseJsonMap(String body, String path) throws IOException {
            try {
                return AioProviderSupport.JSON.readValue(body == null ? "{}" : body, Map.class);
            } catch (JsonProcessingException exception) {
                throw new IOException("Invalid JSON response from " + path + ": " + body, exception);
            }
        }

        private List<Map<String, Object>> parseJsonItems(String body, String field, String path) throws IOException {
            try {
                JsonNode payload = AioProviderSupport.JSON.readTree(body == null ? "{}" : body);
                List<Map<String, Object>> items = new ArrayList<>();
                for (JsonNode itemNode : payload.path(field)) {
                    items.add(AioProviderSupport.JSON.convertValue(itemNode, Map.class));
                }
                return items;
            } catch (JsonProcessingException exception) {
                throw new IOException("Invalid JSON response from " + path + ": " + body, exception);
            }
        }

        private void ensureSuccess(int statusCode, String body, String method, URI uri) throws JiuwenBoxHttpException {
            if (statusCode >= 200 && statusCode < 300) {
                return;
            }
            String detail = responseErrorDetail(body);
            String message = "HTTP " + statusCode + " for " + method + " " + uri;
            if (!detail.isBlank()) {
                message = message + ": " + detail;
            }
            throw new JiuwenBoxHttpException(statusCode, detail, message);
        }

        private String responseErrorDetail(String body) {
            if (body == null || body.isBlank()) {
                return "";
            }
            try {
                JsonNode payload = AioProviderSupport.JSON.readTree(body);
                if (payload.isObject()) {
                    for (String key : List.of("error", "detail", "message")) {
                        JsonNode value = payload.get(key);
                        if (value != null && !value.isNull()) {
                            return value.isTextual() ? value.asText() : value.toString();
                        }
                    }
                    return payload.toString();
                }
                return payload.isTextual() ? payload.asText() : payload.toString();
            } catch (JsonProcessingException exception) {
                return body.strip();
            }
        }

        private String urlEncode(String value) {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
        }

        private String urlPath(String value) {
            return urlEncode(value).replace("+", "%20");
        }
    }

    /**
     * Mirrors Python's HTTP status failures in
     * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
     */
    static final class JiuwenBoxHttpException extends IOException {

        private final int statusCode;
        private final String detail;

        JiuwenBoxHttpException(int statusCode, String detail, String message) {
            super(message);
            this.statusCode = statusCode;
            this.detail = detail;
        }

        int getStatusCode() {
            return statusCode;
        }

        String getDetail() {
            return detail;
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJob;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJobRequest;
import com.openjiuwen.core.sysop.sandbox.model.SandboxInfo;
import com.openjiuwen.core.sysop.sandbox.model.SandboxKillJobResult;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPhase;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Mirrors Python's helper classes and functions in
 * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
 */
final class JiuwenBoxProviderSupport {

    /** Gateway {@code params} key carrying runtime-injected outbound auth headers. */
    static final String PARAM_AUTH_HEADERS = "_ojw_auth_headers";

    private static final Logger LOG = LoggerFactory.getLogger(JiuwenBoxProviderSupport.class);

    private static final ObjectMapper SORTED_JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private static final Pattern SANDBOX_NOT_FOUND_RE =
            Pattern.compile("^\\s*Sandbox\\b.*\\bnot found\\b", Pattern.CASE_INSENSITIVE);

    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String ENV_API_TOKEN = "JIUWENBOX_API_TOKEN";

    private static final int DEFAULT_PROVIDER_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_RECREATE_RETRIES = 3;
    private static final long RECREATE_RETRY_SLEEP_MILLIS = 1_000L;
    private static final Object SHARED_LOCK = new Object();
    private static final Object RECREATE_LOCK = new Object();
    private static final Object IDLE_TIMEOUT_CACHE_LOCK = new Object();
    private static final java.util.concurrent.Executor LOCAL_PROCESS_IO_EXECUTOR =
            OpenJiuwenExecutors.newBoundedModulePool("jiuwenbox-local-process-io", true);
    private static final Map<String, String> SHARED_SANDBOX_IDS = new ConcurrentHashMap<>();
    private static final Map<String, TimeoutConfig> IDLE_TIMEOUT_CACHE = new ConcurrentHashMap<>();

    private JiuwenBoxProviderSupport() {
    }

    static int resolveProviderTimeoutSeconds(SandboxGatewayConfig config) {
        if (config == null || config.getTimeoutSeconds() <= 0) {
            return DEFAULT_PROVIDER_TIMEOUT_SECONDS;
        }
        return config.getTimeoutSeconds();
    }

    /**
     * Resolves the Bearer token from the same two sources as Python's jiuwenbox provider:
     * the explicit value handed to {@link JiuwenBoxClient} (highest priority) and the
     * {@code JIUWENBOX_API_TOKEN} environment variable. A blank explicit value counts as
     * "not configured" and does not fall back to the environment, mirroring Python's
     * {@code _resolve_api_token}.
     *
     * @param apiToken explicit token handed to the client, may be {@code null}
     * @return the trimmed token, or {@link Optional#empty()} when no token should be sent
     * @since 0.1.19
     */
    static Optional<String> resolveApiToken(String apiToken) {
        String raw = apiToken != null ? apiToken : System.getenv(ENV_API_TOKEN);
        if (raw == null) {
            return Optional.empty();
        }
        String token = raw.trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    /**
     * Reads runtime-injected outbound auth headers from {@code params["_ojw_auth_headers"]}.
     *
     * <p>This restores the Issue #25 outbound injection contract: the runtime (or any caller)
     * places a header map in the gateway params and every jiuwenbox request carries it. The
     * bearer token fallback is resolved later by {@link JiuwenBoxClient}, so a non-Authorization
     * header set never suppresses the token.</p>
     *
     * @param config gateway config carrying the params, may be {@code null}
     * @return immutable header map, possibly empty
     * @since 0.1.19
     */
    static Map<String, String> resolveAuthHeaders(SandboxGatewayConfig config) {
        if (config == null || config.getParams() == null) {
            return Map.of();
        }
        Object raw = config.getParams().get(PARAM_AUTH_HEADERS);
        if (!(raw instanceof Map<?, ?> headers) || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> resolved = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            if (entry.getKey() instanceof String name && entry.getValue() instanceof String value) {
                resolved.put(name, value);
            }
        }
        return Map.copyOf(resolved);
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
        synchronized (SHARED_LOCK) {
            SHARED_SANDBOX_IDS.put(sharedKey, sandboxId);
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
        synchronized (SHARED_LOCK) {
            String cachedSandboxId = SHARED_SANDBOX_IDS.remove(request.sharedKey());
            if (cachedSandboxId != null && !cachedSandboxId.isBlank()) {
                staleSandboxIds.add(cachedSandboxId);
            }
        }
        if (request.extraStaleSandboxIds() != null) {
            for (String sandboxId : request.extraStaleSandboxIds()) {
                if (sandboxId != null && !sandboxId.isBlank() && !staleSandboxIds.contains(sandboxId)) {
                    staleSandboxIds.add(sandboxId);
                }
            }
        }
        try (JiuwenBoxClient client = new JiuwenBoxClient(request.baseUrl(), request.timeoutSeconds())) {
            String sandboxId = client.createSandbox(request.createOptions());
            if (request.preserveFilesUpload() != null) {
                uploadPreserveFilesSync(client, sandboxId, request.preserveFilesUpload());
            }
            for (String oldId : staleSandboxIds) {
                if (oldId == null || oldId.isBlank() || Objects.equals(oldId, sandboxId)) {
                    continue;
                }
                try {
                    client.deleteSandbox(oldId);
                } catch (Exception ignored) {
                    // Keep the new sandbox even if stale cleanup partially fails.
                }
            }
            registerSharedSandboxId(request.sharedKey(), sandboxId);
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

    /**
     * Mirrors Python's {@code _JiuwenBoxProviderMixin} in
     * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
     */
    static final class ProviderState {

        private final SandboxEndpoint endpoint;
        private final SandboxGatewayConfig config;
        private final int timeoutSeconds;
        private JiuwenBoxClient client;
        private volatile String sandboxId;

        ProviderState(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
            this.config = config;
            this.timeoutSeconds = resolveProviderTimeoutSeconds(config);
            this.sandboxId = endpoint.sandboxId();
        }

        JiuwenBoxClient getClient() {
            if (client == null) {
                String baseUrl = baseUrl();
                if (baseUrl == null || baseUrl.isBlank()) {
                    throw new IllegalArgumentException("jiuwenbox provider requires endpoint.base_url");
                }
                client = new JiuwenBoxClient(baseUrl, timeoutSeconds, resolveInjectedHttpClient(),
                        resolveAuthHeaders(config));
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

            copyMap(extraParams, options, "env");
            copyString(extraParams, options, "stdout");
            copyString(extraParams, options, "stderr");
            copyStringList(extraParams, options, "command");
            copyMap(extraParams, options, "policy");
            copyPolicyMode(extraParams, options);

            // Align with Python: api_sandbox_runtime takes precedence over sandbox_runtime.
            Object runtime = extraParams.get("api_sandbox_runtime");
            if (!(runtime instanceof String apiRuntime) || apiRuntime.isBlank()) {
                runtime = extraParams.get("sandbox_runtime");
            }
            if (runtime instanceof String runtimeText && !runtimeText.isBlank()) {
                options.put("sandbox_runtime", normalizeRuntime(runtimeText));
            }

            // The create body always mirrors extra_params.sandbox_id; whether a create
            // happens at all is decided by resolveReusableSandboxId().
            copyString(extraParams, options, "sandbox_id");

            validateRedirectPath(options, "stdout");
            validateRedirectPath(options, "stderr");
            return options;
        }

        private static void copyMap(
                Map<String, Object> source, Map<String, Object> target, String key) {
            Object value = source.get(key);
            if (!(value instanceof Map<?, ?> raw)) {
                return;
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    copy.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            if (!copy.isEmpty()) {
                target.put(key, copy);
            }
        }

        private static void copyString(
                Map<String, Object> source, Map<String, Object> target, String key) {
            Object value = source.get(key);
            if (value instanceof String text && !text.isBlank()) {
                target.put(key, text);
            }
        }

        private static void copyStringList(
                Map<String, Object> source, Map<String, Object> target, String key) {
            Object value = source.get(key);
            if (!(value instanceof List<?> raw)) {
                return;
            }
            List<String> copy = new ArrayList<>();
            for (Object item : raw) {
                if (item instanceof String text && !text.isBlank()) {
                    copy.add(text);
                }
            }
            if (!copy.isEmpty()) {
                target.put(key, copy);
            }
        }

        private static void copyPolicyMode(Map<String, Object> source, Map<String, Object> target) {
            Object policyMode = source.get("policy_mode");
            if (policyMode instanceof String text && !text.isBlank()) {
                target.put("policy_mode", text);
            } else if (policyMode instanceof Enum<?> enumValue) {
                target.put("policy_mode", enumValue.name().toLowerCase(Locale.ROOT));
            }
        }

        private static String normalizeRuntime(String runtime) {
            String normalized = runtime.trim().toLowerCase(Locale.ROOT);
            return "bwrap".equals(normalized) ? "process" : normalized;
        }

        private static void validateRedirectPath(Map<String, Object> options, String key) {
            Object raw = options.get(key);
            if (!(raw instanceof String text) || text.isBlank()) {
                return;
            }
            if (!text.startsWith("/") || text.contains("\n") || text.contains("\r")
                    || text.indexOf('\0') >= 0) {
                throw new IllegalArgumentException(
                        key + " must be an absolute host path without control characters");
            }
        }

        String sharedScopeKey() {
            String sharedKey = buildSharedScopeKey(baseUrl(), sandboxCreateOptionsFromLauncherExtraParams());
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
            synchronized (SHARED_LOCK) {
                SHARED_SANDBOX_IDS.remove(sharedScopeKey(), physicalSandboxId);
            }
        }

        String sandboxIdFromLauncherExtraParams() {
            Object value = launcherExtraParams().get("sandbox_id");
            return value instanceof String text && !text.isBlank() ? text : null;
        }

        /**
         * Resolves the sandbox id that should be reused, or {@code null} when a new sandbox
         * must be created.
         *
         * <p>Precedence: {@code JIUWENBOX_SANDBOX_ID} env var &gt; resolved field (seeded from
         * {@code endpoint.sandbox_id} at construction) &gt; {@code extra_params.sandbox_id} &gt;
         * {@code endpoint.sandbox_id}. An endpoint id therefore always wins over the create
         * switch: the gateway already pinned a physical sandbox, so creating another one would
         * leave an orphan behind.
         *
         * <p>When {@code create_with_sandbox_id} is enabled, {@code extra_params.sandbox_id} is
         * the target of the create call instead of a reuse target, so neither it nor the
         * endpoint fallback may be consumed here.
         *
         * @return the reusable sandbox id, or {@code null} when a new sandbox must be created
         */
        private String resolveReusableSandboxId() {
            String envSandboxId = System.getenv("JIUWENBOX_SANDBOX_ID");
            if (!isBlank(envSandboxId)) {
                return envSandboxId;
            }
            if (!isBlank(sandboxId)) {
                return sandboxId;
            }
            if (Boolean.TRUE.equals(launcherExtraParams().get("create_with_sandbox_id"))) {
                return null;
            }
            String extraSandboxId = sandboxIdFromLauncherExtraParams();
            return extraSandboxId != null ? extraSandboxId : endpoint.sandboxId();
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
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
            String cacheKey = baseUrl().replaceAll("/+$", "");
            synchronized (IDLE_TIMEOUT_CACHE_LOCK) {
                if (Objects.equals(IDLE_TIMEOUT_CACHE.get(cacheKey), timeoutConfig)) {
                    return;
                }
            }
            try {
                getClient().setIdleTimeout(timeoutConfig.idleTimeout(), timeoutConfig.idleCheckInterval());
                synchronized (IDLE_TIMEOUT_CACHE_LOCK) {
                    IDLE_TIMEOUT_CACHE.put(cacheKey, timeoutConfig);
                }
            } catch (Exception ignored) {
                // Idle-timeout propagation is hygiene, not a hard blocker.
            }
        }

        String getSandboxId() throws Exception {
            String reusableSandboxId = resolveReusableSandboxId();
            if (!isBlank(reusableSandboxId)) {
                sandboxId = reusableSandboxId;
            }
            SandboxInfo created = null;
            if (isBlank(sandboxId)) {
                synchronized (SHARED_LOCK) {
                    sandboxId = SHARED_SANDBOX_IDS.get(sharedScopeKey());
                    if (isBlank(sandboxId)) {
                        configureServerIdleTimeout();
                        created = getClient().createSandboxRef(
                                sandboxCreateOptionsFromLauncherExtraParams());
                        if (created.id() == null || created.id().isBlank()) {
                            throw new IllegalStateException("jiuwenbox create response missing sandbox id");
                        }
                        sandboxId = created.id();
                    }
                    SHARED_SANDBOX_IDS.put(sharedScopeKey(), sandboxId);
                }
                if (created != null) {
                    // Polling must happen outside the shared lock, otherwise one slow
                    // provisioning sandbox blocks creation for every other isolation key.
                    // A create response that is already ready needs no extra status polling.
                    if (!created.ready()) {
                        awaitReady(created);
                    }
                    uploadPreserveFilesBestEffort(
                            getClient(),
                            sandboxId,
                            launcherExtraParams().get("preserve_files_upload"));
                }
            } else {
                synchronized (SHARED_LOCK) {
                    SHARED_SANDBOX_IDS.put(sharedScopeKey(), sandboxId);
                }
            }
            publishSandboxId();
            return sandboxId;
        }

        SandboxInfo describe(String sandboxId) throws IOException, InterruptedException {
            return getClient().getSandbox(sandboxId);
        }

        SandboxInfo stopSandbox(String sandboxId) throws Exception {
            return getClient().stopSandbox(sandboxId);
        }

        SandboxInfo awaitReady(String sandboxId) throws Exception {
            return awaitReady(sandboxId, provisioningTimeout(), provisioningPollInterval());
        }

        SandboxInfo awaitReady(String sandboxId, Duration timeout, Duration interval) throws Exception {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                SandboxInfo info = describe(sandboxId);
                switch (info.phase()) {
                    case READY:
                        return info;
                    case ERROR:
                        throw new IllegalStateException(
                                "Sandbox " + sandboxId + " entered error: " + info.errorMessage());
                    default:
                        Thread.sleep(Math.max(interval.toMillis(), 50L));
                }
            }
            bestEffortDelete(sandboxId);
            throw new TimeoutException(
                    "Sandbox " + sandboxId + " not ready within " + timeout.toSeconds() + "s");
        }

        private void awaitReady(SandboxInfo created) throws Exception {
            if (created.phase() == SandboxPhase.ERROR) {
                bestEffortDelete(created.id());
                throw new IllegalStateException(
                        "Sandbox " + created.id() + " entered error: " + created.errorMessage());
            }
            awaitReady(created.id());
        }

        void ensureReady(String sandboxId) throws Exception {
            SandboxInfo info = describe(sandboxId);
            switch (info.phase()) {
                case READY:
                    return;
                case PROVISIONING:
                    awaitReady(sandboxId);
                    return;
                case STOPPED:
                    startAndAwait(sandboxId);
                    return;
                case ERROR:
                    restartAndAwait(sandboxId);
                    return;
                default:
                    // An externally deleted sandbox must self-heal: wait for it to disappear, then recreate.
                    awaitGone(sandboxId);
                    awaitReady(recreateSandboxAfterLoss(sandboxId));
            }
        }

        SandboxInfo startAndAwait(String sandboxId) throws Exception {
            getClient().startSandbox(sandboxId);
            return awaitReady(sandboxId);
        }

        SandboxInfo restartAndAwait(String sandboxId) throws Exception {
            getClient().restartSandbox(sandboxId);
            return awaitReady(sandboxId);
        }

        private void bestEffortDelete(String sandboxId) {
            try {
                getClient().deleteSandbox(sandboxId);
            } catch (Exception ignored) {
                // Cleanup failure must not mask the original error.
            }
        }

        private void awaitGone(String sandboxId) throws Exception {
            long deadline = System.nanoTime() + provisioningTimeout().toNanos();
            while (System.nanoTime() < deadline) {
                try {
                    SandboxInfo info = describe(sandboxId);
                    if (info.phase() != SandboxPhase.DELETING) {
                        return;
                    }
                    Thread.sleep(provisioningPollInterval().toMillis());
                } catch (JiuwenBoxHttpException exception) {
                    if (isSandboxNotFoundError(exception)) {
                        return;
                    }
                    throw exception;
                }
            }
        }

        private Duration provisioningTimeout() {
            Object raw = launcherExtraParams().get("provisioning_timeout_seconds");
            long seconds = raw instanceof Number number ? number.longValue() : 60L;
            return seconds > 0 ? Duration.ofSeconds(seconds) : Duration.ofSeconds(60);
        }

        private Duration provisioningPollInterval() {
            Object raw = launcherExtraParams().get("provisioning_poll_interval_ms");
            long millis = raw instanceof Number number ? number.longValue() : 200L;
            return millis > 0 ? Duration.ofMillis(millis) : Duration.ofMillis(200);
        }

        <T> T executeWithSandboxRetry(CheckedFunction<String, T> operation) throws Exception {
            int maxRetries = resolveRecreateRetries();
            String current = getSandboxId();
            Exception last = null;
            for (int attempt = 0; attempt <= maxRetries; attempt++) {
                try {
                    ensureReady(current);
                    return operation.apply(current);
                } catch (Exception exception) {
                    last = exception;
                    if (exception instanceof JiuwenBoxHttpException http
                            && http.getStatusCode() == 409 && attempt < maxRetries) {
                        // Conflict caused by a non-ready sandbox: recover state and retry once.
                        continue;
                    }
                    if (!isSandboxNotFoundError(exception)) {
                        throw exception;
                    }
                    current = recreateSandboxAfterLoss(current);
                    awaitReady(current);
                }
                Thread.sleep(RECREATE_RETRY_SLEEP_MILLIS);
            }
            throw last == null ? new IllegalStateException("sandbox retry failed") : last;
        }

        SandboxBackgroundJob execBackground(
                String command,
                String cwd,
                Map<String, String> environment,
                String jobId) throws Exception {
            if (command == null || command.isBlank()) {
                throw new IllegalArgumentException("command can not be empty");
            }
            String physicalSandboxId = getSandboxId();
            ensureReady(physicalSandboxId);
            SandboxBackgroundJobRequest request = new SandboxBackgroundJobRequest(
                    shellCommand(command),
                    jobId,
                    cwd == null || ".".equals(cwd) ? null : cwd,
                    environment,
                    null);
            try {
                return getClient().execBackground(physicalSandboxId, request);
            } catch (JiuwenBoxHttpException exception) {
                if (exception.getStatusCode() != 409) {
                    throw exception;
                }
                // A ready sandbox with 409 means the custom job_id is already in use.
                // A non-ready sandbox only needs one recovery attempt.
                if (describe(sandboxId).ready()) {
                    throw exception;
                }
                String recoveredId = getSandboxId();
                ensureReady(recoveredId);
                return getClient().execBackground(recoveredId, request);
            }
        }

        SandboxBackgroundJob getBackgroundJob(String jobId) throws Exception {
            return getClient().getBackgroundJob(requireSandboxId(), jobId);
        }

        List<SandboxBackgroundJob> listBackgroundJobs(boolean isRunningOnly) throws Exception {
            return getClient().listBackgroundJobs(requireSandboxId(), isRunningOnly);
        }

        SandboxKillJobResult killBackgroundJob(String jobId, Integer signal) throws Exception {
            return getClient().killBackgroundJob(requireSandboxId(), jobId, signal);
        }

        String requireSandboxId() {
            if (sandboxId == null || sandboxId.isBlank()) {
                throw new IllegalStateException("Sandbox has not been created yet");
            }
            return sandboxId;
        }

        String recreateSandboxAfterLoss(String staleSandboxId) throws Exception {
            String baseUrl = baseUrl();
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalArgumentException("jiuwenbox provider requires endpoint.base_url");
            }
            Map<String, Object> createOptions = sandboxCreateOptionsFromLauncherExtraParams();
            Object preserveFilesUpload = launcherExtraParams().get("preserve_files_upload");
            synchronized (RECREATE_LOCK) {
                String current = sandboxIdFromLauncherExtraParams();
                String cached;
                synchronized (SHARED_LOCK) {
                    cached = SHARED_SANDBOX_IDS.get(sharedScopeKey());
                }
                for (String candidate : Arrays.asList(current, cached)) {
                    if (candidate != null && !candidate.isBlank() && !Objects.equals(candidate, staleSandboxId)) {
                        sandboxId = candidate;
                        publishSandboxId();
                        return candidate;
                    }
                }
                SandboxRecreationRequest recreationRequest = new SandboxRecreationRequest(
                        sharedScopeKey(),
                        baseUrl,
                        createOptions,
                        timeoutSeconds,
                        preserveFilesUpload,
                        List.of(staleSandboxId));
                String newId = forceRecreateJiuwenBoxSandbox(recreationRequest);
                sandboxId = newId;
                publishSandboxId();
                return newId;
            }
        }

        @SuppressWarnings("unchecked")
        private void publishSandboxId() {
            if (config == null || config.getParams() == null || sandboxId == null || sandboxId.isBlank()) {
                return;
            }
            Object callback = config.getParams().get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM);
            if (callback instanceof Consumer<?> consumer) {
                ((Consumer<String>) consumer).accept(sandboxId);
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
        private final HttpClient injectedClient;
        private final Map<String, String> authHeaders;
        private final JiuwenBoxTransport transport;

        JiuwenBoxClient(String baseUrl, double timeoutSeconds) {
            this(baseUrl, timeoutSeconds, null, null, Map.of());
        }

        JiuwenBoxClient(String baseUrl, double timeoutSeconds, HttpClient injectedClient,
            Map<String, String> authHeaders) {
            this(baseUrl, timeoutSeconds, injectedClient, null, authHeaders);
        }

        JiuwenBoxClient(String baseUrl, double timeoutSeconds, HttpClient injectedClient,
            String apiToken, Map<String, String> authHeaders) {
            this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl").replaceAll("/+$", "");
            this.timeoutSeconds = timeoutSeconds <= 0 ? 30.0d : timeoutSeconds;
            this.injectedClient = injectedClient;
            this.authHeaders = mergeAuthHeaders(apiToken, authHeaders);
            this.transport = createTransport(this.baseUrl, injectedClient);
        }

        /**
         * Merges the runtime-injected headers with the Bearer token fallback.
         *
         * <p>Priority: {@code Authorization} from {@code _ojw_auth_headers} wins; otherwise the
         * explicit constructor token is used; otherwise {@code JIUWENBOX_API_TOKEN}. Non-auth
         * headers from the injected map are always preserved. Merging into one map keeps a single
         * {@code Authorization} header on the wire.</p>
         *
         * @param apiToken explicit constructor token, may be {@code null}
         * @param authHeaders runtime-injected headers, may be {@code null}
         * @return immutable merged headers containing at most one {@code Authorization} entry
         */
        private static Map<String, String> mergeAuthHeaders(
                String apiToken, Map<String, String> authHeaders) {
            Map<String, String> merged = new LinkedHashMap<>();
            String authorization = mergeInjectedHeaders(merged, authHeaders);
            if (authorization == null) {
                Optional<String> token = resolveApiToken(apiToken);
                if (token.isPresent()) {
                    authorization = "Bearer " + token.get();
                }
            }
            if (authorization != null) {
                merged.put(HEADER_AUTHORIZATION, authorization);
            }
            return Map.copyOf(merged);
        }

        /**
         * Copies non-authorization headers and extracts the last non-blank {@code Authorization}.
         *
         * @param merged destination map receiving non-authorization headers
         * @param authHeaders runtime-injected headers, may be {@code null}
         * @return trimmed {@code Authorization} value, or {@code null} when absent or blank
         */
        private static String mergeInjectedHeaders(
                Map<String, String> merged, Map<String, String> authHeaders) {
            String authorization = null;
            if (authHeaders == null) {
                return null;
            }
            for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
                String name = entry.getKey();
                String value = entry.getValue();
                if (name == null || value == null) {
                    continue;
                }
                if (!HEADER_AUTHORIZATION.equalsIgnoreCase(name)) {
                    merged.put(name, value);
                    continue;
                }
                String trimmed = value.trim();
                if (!trimmed.isEmpty()) {
                    authorization = trimmed;
                }
            }
            return authorization;
        }

        private HttpRequest.Builder applyAuth(HttpRequest.Builder builder) {
            for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
            }
            return builder;
        }

        String createSandbox(Map<String, Object> createOptions) throws IOException, InterruptedException {
            return createSandboxRef(createOptions).id();
        }

        SandboxInfo createSandboxRef(Map<String, Object> createOptions)
                throws IOException, InterruptedException {
            JsonNode payload = requestJson(
                    "POST",
                    "/api/v1/sandboxes",
                    createOptions == null ? Map.of() : createOptions);
            return toSandboxInfo(payload);
        }

        SandboxInfo getSandbox(String sandboxId) throws IOException, InterruptedException {
            return toSandboxInfo(requestJson(
                    "GET", "/api/v1/sandboxes/" + urlPath(sandboxId), null));
        }

        SandboxInfo startSandbox(String sandboxId) throws IOException, InterruptedException {
            return lifecycleAction(sandboxId, "start");
        }

        SandboxInfo stopSandbox(String sandboxId) throws IOException, InterruptedException {
            return lifecycleAction(sandboxId, "stop");
        }

        SandboxInfo restartSandbox(String sandboxId) throws IOException, InterruptedException {
            return lifecycleAction(sandboxId, "restart");
        }

        private SandboxInfo lifecycleAction(String sandboxId, String action)
                throws IOException, InterruptedException {
            return toSandboxInfo(requestJson(
                    "POST", "/api/v1/sandboxes/" + urlPath(sandboxId) + "/" + action, null));
        }

        private SandboxInfo toSandboxInfo(JsonNode node) {
            return AioProviderSupport.JSON.convertValue(node, SandboxInfo.class);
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
            requestJson("PUT", "/api/v1/timeout", body);
        }

        void deleteSandbox(String sandboxId) throws IOException, InterruptedException {
            if (sandboxId == null || sandboxId.isBlank()) {
                return;
            }
            try {
                requestJson("DELETE", "/api/v1/sandboxes/" + urlPath(sandboxId), null);
            } catch (JiuwenBoxHttpException exception) {
                if (exception.getStatusCode() == 404) {
                    return;
                }
                throw exception;
            }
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
            long requestTimeout = Math.max(timeoutSeconds == null ? 30 : timeoutSeconds, 30);
            JsonNode payload = requestJsonWithTimeout(
                    "POST",
                    "/api/v1/sandboxes/" + urlPath(sandboxId) + "/exec",
                    body,
                    Duration.ofSeconds(requestTimeout));
            return AioProviderSupport.JSON.convertValue(payload, Map.class);
        }

        SandboxBackgroundJob execBackground(String sandboxId, SandboxBackgroundJobRequest request)
                throws IOException, InterruptedException {
            JsonNode payload = requestJson(
                    "POST",
                    "/api/v1/sandboxes/" + urlPath(sandboxId) + "/exec_background",
                    request);
            return AioProviderSupport.JSON.convertValue(payload, SandboxBackgroundJob.class);
        }

        SandboxBackgroundJob getBackgroundJob(String sandboxId, String jobId)
                throws IOException, InterruptedException {
            JsonNode payload = requestJson(
                    "GET",
                    "/api/v1/sandboxes/" + urlPath(sandboxId) + "/background/" + urlPath(jobId),
                    null);
            return AioProviderSupport.JSON.convertValue(payload, SandboxBackgroundJob.class);
        }

        List<SandboxBackgroundJob> listBackgroundJobs(String sandboxId, boolean isRunningOnly)
                throws IOException, InterruptedException {
            JsonNode payload = requestJson(
                    "GET",
                    "/api/v1/sandboxes/" + urlPath(sandboxId) + "/background",
                    Map.of("running_only", Boolean.toString(isRunningOnly)),
                    null);
            List<SandboxBackgroundJob> jobs = new ArrayList<>();
            for (JsonNode item : payload.path("items")) {
                jobs.add(AioProviderSupport.JSON.convertValue(item, SandboxBackgroundJob.class));
            }
            return jobs;
        }

        SandboxKillJobResult killBackgroundJob(String sandboxId, String jobId, Integer signal)
                throws IOException, InterruptedException {
            Map<String, Object> body = new LinkedHashMap<>();
            if (signal != null && signal > 0) {
                body.put("signal", signal);
            }
            JsonNode payload = requestJson(
                    "POST",
                    "/api/v1/sandboxes/" + urlPath(sandboxId)
                            + "/background/" + urlPath(jobId) + "/kill",
                    body);
            return AioProviderSupport.JSON.convertValue(payload, SandboxKillJobResult.class);
        }

        Map<String, Object> getDefaultPolicy() throws IOException, InterruptedException {
            return toMap(requestJson("GET", "/api/v1/policies", null));
        }

        Map<String, Object> updateDefaultPolicy(SandboxPolicyUpdateRequest request)
                throws IOException, InterruptedException {
            return toMap(requestJson("PUT", "/api/v1/policies", request));
        }

        Map<String, Object> getSandboxPolicy(String sandboxId)
                throws IOException, InterruptedException {
            return toMap(requestJson(
                    "GET", "/api/v1/policies/" + urlPath(sandboxId), null));
        }

        Map<String, Object> updateSandboxPolicy(
                String sandboxId, SandboxPolicyUpdateRequest request)
                throws IOException, InterruptedException {
            return toMap(requestJson(
                    "PUT", "/api/v1/policies/" + urlPath(sandboxId), request));
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> toMap(JsonNode payload) {
            return AioProviderSupport.JSON.convertValue(payload, Map.class);
        }

        private JsonNode requestJson(String method, String path, Object body)
                throws IOException, InterruptedException {
            return requestJson(method, path, Map.of(), body, null);
        }

        private JsonNode requestJsonWithTimeout(
                String method, String path, Object body, Duration requestTimeout)
                throws IOException, InterruptedException {
            return requestJson(method, path, Map.of(), body, requestTimeout);
        }

        private JsonNode requestJson(
                String method, String path, Map<String, String> queryParams, Object body)
                throws IOException, InterruptedException {
            return requestJson(method, path, queryParams, body, null);
        }

        private JsonNode requestJson(
                String method,
                String path,
                Map<String, String> queryParams,
                Object body,
                Duration requestTimeout) throws IOException, InterruptedException {
            Map<String, String> headers = new LinkedHashMap<>(authHeaders);
            byte[] payload = null;
            if (body != null) {
                headers.put("content-type", "application/json");
                payload = AioProviderSupport.JSON.writeValueAsBytes(body);
            }
            String requestPath = buildPath(path, queryParams);
            Duration timeout = requestTimeout != null
                    ? requestTimeout
                    : Duration.ofSeconds((long) Math.max(timeoutSeconds, 30.0d));
            TransportResponse response = transport.send(
                    new TransportRequest(method, requestPath, headers, payload, timeout));
            URI uri = URI.create(baseUrl + requestPath);
            ensureSuccess(response.statusCode(), response.bodyText(), method, uri);
            String text = response.bodyText();
            return text.isBlank()
                    ? AioProviderSupport.JSON.createObjectNode()
                    : AioProviderSupport.JSON.readTree(text);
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
            HttpResponse<String> response = sendHttp(
                    injectedClient, request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
            HttpResponse<byte[]> response = sendHttp(
                    injectedClient, request, HttpResponse.BodyHandlers.ofByteArray());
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
            JsonNode payload = requestJson(
                    "GET",
                    "/api/v1/sandboxes/" + urlPath(sandboxId) + "/files",
                    queryParams,
                    null);
            return jsonItems(payload, "items");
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
            JsonNode payload = requestJson(
                    "GET",
                    "/api/v1/sandboxes/" + urlPath(sandboxId) + "/search",
                    queryParams,
                    null);
            return jsonItems(payload, "items");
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
            return URI.create(baseUrl + buildPath(path, queryParams));
        }

        private String buildPath(String path, Map<String, String> queryParams) {
            String normalizedPath = path.startsWith("/") ? path : "/" + path;
            if (queryParams == null || queryParams.isEmpty()) {
                return normalizedPath;
            }
            StringBuilder query = new StringBuilder();
            boolean isFirst = true;
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                if (entry.getValue() == null) {
                    continue;
                }
                if (entry.getKey().equals("exclude_patterns") && entry.getValue().contains("\u0000")) {
                    for (String item : entry.getValue().split("\u0000")) {
                        isFirst = appendQuery(query, isFirst, entry.getKey(), item);
                    }
                    continue;
                }
                isFirst = appendQuery(query, isFirst, entry.getKey(), entry.getValue());
            }
            return normalizedPath + "?" + query;
        }

        private boolean appendQuery(StringBuilder query, boolean isFirst, String key, String value) {
            if (!isFirst) {
                query.append('&');
            }
            query.append(urlEncode(key)).append('=').append(urlEncode(value));
            return false;
        }

        private List<Map<String, Object>> jsonItems(JsonNode payload, String field) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (JsonNode itemNode : payload.path(field)) {
                items.add(AioProviderSupport.JSON.convertValue(itemNode, Map.class));
            }
            return items;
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
                            return describeErrorValue(value);
                        }
                    }
                    return payload.toString();
                }
                return payload.isTextual() ? payload.asText() : payload.toString();
            } catch (JsonProcessingException exception) {
                return body.strip();
            }
        }

        /**
         * Flattens FastAPI request-validation payloads ({@code {"detail":[{"loc":..,"msg":..}]}})
         * into readable text so a server-side rejection such as a reserved env key surfaces as
         * {@code env: Value error, SANDBOX_IP is reserved by the sandbox runtime}.
         *
         * @param value the {@code detail} node of the error payload
         * @return readable error text
         */
        private String describeErrorValue(JsonNode value) {
            if (!value.isArray()) {
                return value.isTextual() ? value.asText() : value.toString();
            }
            List<String> parts = new ArrayList<>();
            for (JsonNode item : value) {
                if (!item.isObject()) {
                    parts.add(item.asText());
                    continue;
                }
                String msg = item.path("msg").asText("");
                String field = errorField(item.path("loc"));
                if (msg.isBlank()) {
                    parts.add(item.toString());
                } else {
                    parts.add(field.isBlank() ? msg : field + ": " + msg);
                }
            }
            return parts.isEmpty() ? value.toString() : String.join("; ", parts);
        }

        private String errorField(JsonNode loc) {
            if (!loc.isArray()) {
                return "";
            }
            List<String> segments = new ArrayList<>();
            for (JsonNode segment : loc) {
                segments.add(segment.asText());
            }
            if (!segments.isEmpty() && "body".equals(segments.get(0))) {
                segments.remove(0);
            }
            return String.join(".", segments);
        }

        private String urlEncode(String value) {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
        }

        private String urlPath(String value) {
            return urlEncode(value).replace("+", "%20");
        }
    }

    /**
     * Transport abstraction so the same client works over TCP and conditionally over UDS.
     *
     * @since 0.1.19
     */
    interface JiuwenBoxTransport extends AutoCloseable {

        /**
         * Sends one buffered request and returns the buffered response.
         *
         * @param request request to send
         * @return buffered response
         * @throws IOException when the request cannot be sent or the response is malformed
         * @throws InterruptedException when the calling thread is interrupted
         * @since 0.1.19
         */
        TransportResponse send(TransportRequest request) throws IOException, InterruptedException;

        @Override
        default void close() throws IOException {
        }
    }

    /**
     * A single HTTP request handed to a {@link JiuwenBoxTransport}.
     *
     * @param method HTTP method
     * @param path request path including query string
     * @param headers request headers, including authorization
     * @param body request body, or {@code null} when the request has no body
     * @param timeout per-request timeout
     * @since 0.1.19
     */
    record TransportRequest(
            String method,
            String path,
            Map<String, String> headers,
            byte[] body,
            Duration timeout) {
    }

    /**
     * A buffered HTTP response produced by a {@link JiuwenBoxTransport}.
     *
     * @param statusCode HTTP status code
     * @param body raw response body
     * @since 0.1.19
     */
    record TransportResponse(int statusCode, byte[] body) {

        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /**
     * Sends an HTTP request through the shared sandbox transport.
     *
     * <p>An injected client wins and stays caller-owned. Otherwise the shared
     * {@link AioProviderSupport.DefaultTransport#SHARED} client is used: it drops only the
     * instance whose selector manager was closed, lets the next request rebuild it, and never
     * replays the current request (the server may already have executed it).</p>
     *
     * @param injectedClient caller-injected client, or {@code null} to use the shared one
     * @param request request to send
     * @param handler response body handler
     * @param <T> response body type
     * @return the HTTP response
     * @throws IOException when the request cannot be sent
     * @throws InterruptedException when the calling thread is interrupted
     * @since 0.1.19
     */
    static <T> HttpResponse<T> sendHttp(HttpClient injectedClient, HttpRequest request,
            HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        return injectedClient != null
                ? injectedClient.send(request, handler)
                : AioProviderSupport.DefaultTransport.SHARED.send(request, handler);
    }

    /**
     * HTTP/1.1 transport over TCP.
     *
     * @since 0.1.19
     */
    static final class TcpTransport implements JiuwenBoxTransport {

        private final String baseUrl;
        private final HttpClient injectedClient;

        TcpTransport(String baseUrl, HttpClient injectedClient) {
            this.baseUrl = baseUrl;
            this.injectedClient = injectedClient;
        }

        @Override
        public TransportResponse send(TransportRequest request)
                throws IOException, InterruptedException {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + request.path()))
                    .timeout(request.timeout() != null
                            ? request.timeout() : Duration.ofSeconds(30))
                    .method(
                            request.method(),
                            request.body() == null
                                    ? HttpRequest.BodyPublishers.noBody()
                                    : HttpRequest.BodyPublishers.ofByteArray(request.body()));
            request.headers().forEach(builder::header);
            HttpResponse<String> response = sendHttp(
                    injectedClient,
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new TransportResponse(
                    response.statusCode(), response.body().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * HTTP/1.1 transport over a Unix domain socket, implemented with a single keep-alive
     * connection guarded by a lock. Bounded because the gateway issues potentially large
     * uploads and byte-for-byte downloads on the same client.
     *
     * @since 0.1.19
     */
    static final class UnixTransport implements JiuwenBoxTransport {

        private static final byte[] LOCAL_HOST = "Host: localhost\r\n".getBytes(StandardCharsets.US_ASCII);

        private final Path socketPath;
        private SocketChannel channel;
        private InputStream input;
        private OutputStream output;
        private final Object lock = new Object();

        UnixTransport(Path socketPath) {
            this.socketPath = socketPath;
        }

        @Override
        public TransportResponse send(TransportRequest request) throws IOException {
            synchronized (lock) {
                ensureConnected();
                try {
                    writeRequest(request);
                    return readResponse();
                } catch (IOException exception) {
                    // A reused keep-alive connection may have been closed by the peer; retry once.
                    closeQuietly();
                    ensureConnected();
                    writeRequest(request);
                    return readResponse();
                }
            }
        }

        private void ensureConnected() throws IOException {
            if (channel != null && channel.isOpen()) {
                return;
            }
            if (!Files.exists(socketPath)) {
                throw new IOException("Unix domain socket not found: " + socketPath);
            }
            channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            channel.connect(UnixDomainSocketAddress.of(socketPath));
            input = new java.io.BufferedInputStream(Channels.newInputStream(channel));
            output = new java.io.BufferedOutputStream(Channels.newOutputStream(channel));
        }

        private void writeRequest(TransportRequest request) throws IOException {
            boolean hasBody = request.body() != null;
            StringBuilder head = new StringBuilder();
            head.append(request.method()).append(' ').append(request.path()).append(" HTTP/1.1\r\n");
            head.append(new String(LOCAL_HOST, StandardCharsets.US_ASCII));
            for (Map.Entry<String, String> header : request.headers().entrySet()) {
                head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
            }
            head.append("Content-Length: ")
                    .append(hasBody ? request.body().length : 0)
                    .append("\r\n");
            head.append("Connection: keep-alive\r\n\r\n");
            output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            if (hasBody) {
                output.write(request.body());
            }
            output.flush();
        }

        private TransportResponse readResponse() throws IOException {
            int statusCode = parseStatusLine(readLine());
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            String line;
            while (!(line = readLine()).isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
                }
            }
            return new TransportResponse(statusCode, readBody(headers));
        }

        private byte[] readBody(Map<String, String> headers) throws IOException {
            byte[] body = "chunked".equalsIgnoreCase(headers.get("Transfer-Encoding"))
                    ? readChunkedBody()
                    : readFully(input, parseContentLength(headers.get("Content-Length")));
            if (shouldClose(headers)) {
                closeQuietly();
            }
            return body;
        }

        private static int parseStatusLine(String statusLine) throws IOException {
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2) {
                throw new IOException("Malformed HTTP status line: " + statusLine);
            }
            try {
                return Integer.parseInt(parts[1]);
            } catch (NumberFormatException exception) {
                throw new IOException("Malformed HTTP status code: " + statusLine, exception);
            }
        }

        private static int parseContentLength(String raw) throws IOException {
            if (raw == null || raw.isBlank()) {
                return 0;
            }
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException exception) {
                throw new IOException("Malformed Content-Length: " + raw, exception);
            }
        }

        private static boolean shouldClose(Map<String, String> headers) {
            return "close".equalsIgnoreCase(headers.getOrDefault("Connection", ""));
        }

        private byte[] readChunkedBody() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readLine();
                int semicolon = sizeLine.indexOf(';');
                String hex = semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine;
                int size;
                try {
                    size = Integer.parseInt(hex.trim(), 16);
                } catch (NumberFormatException exception) {
                    throw new IOException("Malformed chunk size: " + sizeLine, exception);
                }
                if (size == 0) {
                    readLine();
                    break;
                }
                out.write(readFully(input, size));
                readLine();
            }
            return out.toByteArray();
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int current;
            while ((current = input.read()) != -1) {
                if (current == '\n') {
                    break;
                }
                if (current != '\r') {
                    line.write(current);
                }
            }
            if (current == -1 && line.size() == 0) {
                throw new IOException("Unexpected end of stream from Unix domain socket");
            }
            return new String(line.toByteArray(), StandardCharsets.UTF_8);
        }

        private static byte[] readFully(InputStream stream, int length) throws IOException {
            byte[] buffer = new byte[length];
            int read = 0;
            while (read < length) {
                int count = stream.read(buffer, read, length - read);
                if (count < 0) {
                    throw new IOException("Unexpected end of stream from Unix domain socket");
                }
                read += count;
            }
            return buffer;
        }

        private void closeQuietly() {
            close();
        }

        @Override
        public void close() {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // Closing a broken socket is best effort.
                }
            }
            channel = null;
            input = null;
            output = null;
        }
    }

    static JiuwenBoxTransport createTransport(String baseUrl, HttpClient injectedClient) {
        Path udsPath = resolveUdsPath(baseUrl);
        if (udsPath == null) {
            return new TcpTransport(baseUrl, injectedClient);
        }
        if (isWindows()) {
            // Never silently fall back to TCP when a UDS endpoint is configured: that would
            // talk to the wrong server (or nothing) while looking like a successful setup.
            throw new UnsupportedOperationException(
                    "Unix domain socket transport is not supported on Windows: " + udsPath);
        }
        return new UnixTransport(udsPath);
    }

    static Path resolveUdsPath(String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String value = baseUrl.trim();
        if (value.startsWith("/")) {
            return Paths.get(value);
        }
        if (value.startsWith("http://") || value.startsWith("https://")) {
            return null;
        }
        // Accept the three UDS spellings used by JiuwenBox: http+unix://, unix:/// and unix:/.
        for (String prefix : new String[]{"http+unix://", "unix://", "unix:"}) {
            if (value.startsWith(prefix)) {
                value = value.substring(prefix.length());
                break;
            }
        }
        if (value.startsWith("/")) {
            return Paths.get(URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        int slash = value.indexOf('/');
        String path = slash >= 0 ? value.substring(0, slash) : value;
        if (path.isBlank()) {
            return null;
        }
        return Paths.get(URLDecoder.decode(path, StandardCharsets.UTF_8));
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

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
import com.openjiuwen.core.common.utils.IsolatedActions;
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
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.UnixDomainSocketAddress;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Mirrors Python's helper classes and functions in
 * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
 */
final class JiuwenBoxProviderSupport {

    /** Gateway {@code params} key carrying runtime-injected outbound auth headers. */
    static final String PARAM_AUTH_HEADERS = "_ojw_auth_headers";

    static final String WAIT_BUDGET_MILLIS_PARAM = "_ojw_sandbox_wait_budget_ms";
    static final String RECREATE_RETRY_DELAY_MILLIS_PARAM = "_ojw_recreate_retry_delay_ms";
    static final String SCOPE_COORDINATOR_PARAM = "_ojw_sandbox_scope_coordinator";
    static final String ENV_READER_PARAM = "_ojw_sandbox_env_reader";
    static final JiuwenBoxScopeCoordinator DEFAULT_COORDINATOR = new JiuwenBoxScopeCoordinator();

    private static final Logger LOGGER = LoggerFactory.getLogger(JiuwenBoxProviderSupport.class);

    private static final ObjectMapper SORTED_JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private static final Pattern SANDBOX_NOT_FOUND_RE =
            Pattern.compile("^\\s*Sandbox\\b.*\\bnot found\\b", Pattern.CASE_INSENSITIVE);

    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String ENV_API_TOKEN = "JIUWENBOX_API_TOKEN";

    private static final int DEFAULT_PROVIDER_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_RECREATE_RETRIES = 3;
    private static final int MAX_EXCEPTION_CAUSE_DEPTH = 16;
    private static final long RECREATE_RETRY_SLEEP_MILLIS = 1_000L;
    private static final String DEFAULT_OPERATION_FAILURE = "sandbox operation failed";
    private static final String CONNECTION_FAILURE = "sandbox service connection failed";
    private static final java.util.concurrent.Executor LOCAL_PROCESS_IO_EXECUTOR =
            OpenJiuwenExecutors.newBoundedModulePool("jiuwenbox-local-process-io", true);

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

    /**
     * Builds a non-empty failure reason for sandbox operations.
     *
     * <p>Mirrors Python's {@code str(exc)} usage in
     * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py},
     * and falls back when the JVM leaves the exception message empty.
     *
     * @param exception failure thrown by the sandbox provider
     * @return a non-blank reason suitable for the operation error template
     */
    static String exceptionReason(Throwable exception) {
        if (exception == null) {
            return DEFAULT_OPERATION_FAILURE;
        }
        String message = firstNonBlankExceptionMessage(exception);
        if (message != null) {
            return message;
        }
        if (isConnectionFailure(exception)) {
            return CONNECTION_FAILURE;
        }
        String text = exception.toString();
        if (text != null && !text.isBlank()) {
            return text;
        }
        return DEFAULT_OPERATION_FAILURE;
    }

    private static String firstNonBlankExceptionMessage(Throwable exception) {
        Throwable cursor = exception;
        for (int depth = 0; cursor != null && depth < MAX_EXCEPTION_CAUSE_DEPTH; depth++) {
            String message = cursor.getMessage();
            if (message != null && !message.isBlank()) {
                return message;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    private static boolean isConnectionFailure(Throwable exception) {
        Throwable cursor = exception;
        for (int depth = 0; cursor != null && depth < MAX_EXCEPTION_CAUSE_DEPTH; depth++) {
            if (cursor instanceof ConnectException
                    || cursor instanceof HttpConnectTimeoutException
                    || cursor instanceof ClosedChannelException
                    || cursor instanceof UnknownHostException
                    || cursor instanceof NoRouteToHostException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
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

    static List<String> clearSharedSandbox(String baseUrl) {
        return DEFAULT_COORDINATOR.clearDirectCacheByBaseUrl(baseUrl);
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

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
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
        private final SandboxLifecycleProvider.ProviderGenerationContext managedContext;
        private final JiuwenBoxScopeCoordinator coordinator;
        private final Function<String, String> envReader;
        private final String initialEndpointSandboxId;
        private final long waitBudgetMillis;
        private final long recreateRetryDelayMillis;
        private final Object stateLock = new Object();
        private volatile JiuwenBoxClient client;
        private volatile String sandboxId;
        private volatile boolean isResolved;

        @SuppressWarnings("unchecked")
        ProviderState(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
            this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
            this.config = config;
            this.timeoutSeconds = resolveProviderTimeoutSeconds(config);
            this.managedContext = param(config, SandboxLifecycleProvider.MANAGED_COORDINATOR_PARAM)
                    .filter(SandboxLifecycleProvider.ProviderGenerationContext.class::isInstance)
                    .map(SandboxLifecycleProvider.ProviderGenerationContext.class::cast)
                    .orElse(null);
            this.coordinator = param(config, SCOPE_COORDINATOR_PARAM)
                    .filter(JiuwenBoxScopeCoordinator.class::isInstance)
                    .map(JiuwenBoxScopeCoordinator.class::cast)
                    .orElse(DEFAULT_COORDINATOR);
            this.envReader = param(config, ENV_READER_PARAM)
                    .filter(Function.class::isInstance)
                    .map(value -> (Function<String, String>) value)
                    .orElse(System::getenv);
            this.initialEndpointSandboxId = endpoint.sandboxId();
            this.sandboxId = endpoint.sandboxId();
            long defaultWaitBudgetMillis =
                    2L * Math.max(this.timeoutSeconds, DEFAULT_PROVIDER_TIMEOUT_SECONDS) * 1_000L;
            this.waitBudgetMillis = param(config, WAIT_BUDGET_MILLIS_PARAM)
                    .filter(Number.class::isInstance)
                    .map(Number.class::cast)
                    .map(Number::longValue)
                    .filter(value -> value > 0L)
                    .orElse(defaultWaitBudgetMillis);
            this.recreateRetryDelayMillis = param(config, RECREATE_RETRY_DELAY_MILLIS_PARAM)
                    .filter(Number.class::isInstance)
                    .map(Number.class::cast)
                    .map(Number::longValue)
                    .filter(value -> value >= 0L)
                    .orElse(RECREATE_RETRY_SLEEP_MILLIS);
        }

        private static Optional<Object> param(SandboxGatewayConfig config, String key) {
            if (config == null || config.getParams() == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(config.getParams().get(key));
        }

        JiuwenBoxClient getClient() {
            JiuwenBoxClient current = client;
            if (current != null) {
                return current;
            }
            synchronized (stateLock) {
                if (client == null) {
                    String baseUrl = baseUrl();
                    if (!isNonBlank(baseUrl)) {
                        throw new IllegalArgumentException("jiuwenbox provider requires endpoint.base_url");
                    }
                    client = new JiuwenBoxClient(
                            baseUrl,
                            timeoutSeconds,
                            resolveInjectedHttpClient().orElse(null),
                            resolveAuthHeaders());
                }
                return client;
            }
        }

        private Optional<HttpClient> resolveInjectedHttpClient() {
            return param(config, "_ojw_http_client")
                    .filter(HttpClient.class::isInstance)
                    .map(HttpClient.class::cast);
        }

        private Map<String, String> resolveAuthHeaders() {
            return JiuwenBoxProviderSupport.resolveAuthHeaders(config);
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

            // The create body always mirrors extra_params.sandbox_id; cold acquisition decides
            // whether it is a requested create target or an explicit pin to reuse.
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
            return runtime.trim().toLowerCase(Locale.ROOT);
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
            Map<String, Object> scopeOptions = new LinkedHashMap<>(sandboxCreateOptionsFromLauncherExtraParams());
            if (managedContext != null) {
                scopeOptions.remove("sandbox_id");
            }
            String sharedKey = buildSharedScopeKey(baseUrl(), scopeOptions);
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
            // Lifecycle getters must remain non-blocking: release calls them while holding the
            // generation monitor that a leader may need for its atomic publish/cleanup section.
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
                // G.CON.10: surface interruption via CompletionException without self-interrupt.
                throw new CompletionException("Interrupted while deleting JiuwenBox sandbox", exception);
            } catch (IOException exception) {
                throw new CompletionException("Failed to delete JiuwenBox sandbox", exception);
            }
            coordinator.invalidateDirectCacheIfMatch(sharedScopeKey(), physicalSandboxId);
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
            coordinator.ensureServerIdleTimeout(
                    baseUrl(),
                    timeoutConfig,
                    () -> getClient().setIdleTimeout(timeoutConfig.idleTimeout(), timeoutConfig.idleCheckInterval()));
        }

        String getSandboxId() throws Exception {
            if (managedContext != null) {
                return resolveManagedSandboxId();
            }
            return resolveDirectSandboxId();
        }

        private String resolveManagedSandboxId() throws Exception {
            SandboxLifecycleProvider.GenerationScope scope = managedContext.generationScope();
            if (scope.isInvalidated()) {
                throw new IOException("Sandbox generation is no longer active");
            }
            Optional<String> existingId = resolveExistingManagedSandboxId(scope);
            if (existingId.isPresent()) {
                return existingId.get();
            }
            String envPin = envReader.apply("JIUWENBOX_SANDBOX_ID");
            if (isNonBlank(envPin)) {
                return acquireManaged(scope, null,
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate(envPin, false), null, true);
            }
            if (isNonBlank(initialEndpointSandboxId)) {
                synchronized (stateLock) {
                    if (!isResolved) {
                        this.sandboxId = initialEndpointSandboxId;
                    }
                }
                return initialEndpointSandboxId;
            }
            String launcherPin = sandboxIdFromLauncherExtraParams();
            boolean isCreateTarget = Boolean.TRUE.equals(launcherExtraParams().get("create_with_sandbox_id"));
            if (isNonBlank(launcherPin) && !isCreateTarget) {
                return acquireManaged(scope, null,
                        () -> new JiuwenBoxScopeCoordinator.CreateCandidate(launcherPin, false), null, true);
            }
            return acquireManaged(scope, null,
                    this::reuseKeptOrCreateColdManagedSandbox, this::compensateDeleteDynamicSandbox, false);
        }

        private Optional<String> resolveExistingManagedSandboxId(
                SandboxLifecycleProvider.GenerationScope scope) throws Exception {
            Optional<String> awaited = coordinator.awaitInFlightIfPresent(
                    scope, waitBudgetMillis, scope::authoritativeSandboxId);
            if (awaited.isPresent()) {
                return Optional.of(adoptAndPublish(awaited.get()));
            }
            String authoritative = scope.authoritativeSandboxId();
            if (isNonBlank(authoritative)) {
                return Optional.of(adoptAndPublish(authoritative));
            }
            if (isResolved && isNonBlank(sandboxId)) {
                publishSandboxId();
                return Optional.of(sandboxId);
            }
            return Optional.empty();
        }

        private String acquireManaged(
                SandboxLifecycleProvider.GenerationScope scope,
                String staleSandboxId,
                JiuwenBoxScopeCoordinator.CheckedSupplier creator,
                Consumer<String> compensator,
                boolean isExplicitPinLeader) throws Exception {
            return acquireManaged(
                    scope, staleSandboxId, creator, compensator, isExplicitPinLeader, false);
        }

        private String acquireManaged(
                SandboxLifecycleProvider.GenerationScope scope,
                String staleSandboxId,
                JiuwenBoxScopeCoordinator.CheckedSupplier creator,
                Consumer<String> compensator,
                boolean isExplicitPinLeader,
                boolean isSameIdRecreationAllowed) throws Exception {
            return acquireManaged(
                    scope,
                    staleSandboxId,
                    creator,
                    compensator,
                    isExplicitPinLeader,
                    isSameIdRecreationAllowed,
                    Long.MAX_VALUE);
        }

        private String acquireManaged(
                SandboxLifecycleProvider.GenerationScope scope,
                String staleSandboxId,
                JiuwenBoxScopeCoordinator.CheckedSupplier creator,
                Consumer<String> compensator,
                boolean isExplicitPinLeader,
                boolean isSameIdRecreationAllowed,
                long observedPublishEpoch) throws Exception {
            JiuwenBoxScopeCoordinator.AcquireRequest request = new JiuwenBoxScopeCoordinator.AcquireRequest(
                    scope,
                    scope,
                    staleSandboxId,
                    waitBudgetMillis,
                    () -> !scope.isInvalidated(),
                    scope::authoritativeSandboxId,
                    creator,
                    this::publishManagedCandidate,
                    compensator,
                    this::deleteStaleSandboxBestEffort,
                    isSameIdRecreationAllowed,
                    observedPublishEpoch);
            String resolvedId = isExplicitPinLeader
                    ? coordinator.acquireExplicitPinOrCreate(request)
                    : coordinator.acquireOrCreate(request);
            return adoptAndPublish(resolvedId);
        }

        private String acquireDirect(
                String sharedKey,
                String staleSandboxId,
                JiuwenBoxScopeCoordinator.CheckedSupplier creator) throws Exception {
            return acquireDirect(sharedKey, staleSandboxId, creator, false);
        }

        private String acquireDirect(
                String sharedKey,
                String staleSandboxId,
                JiuwenBoxScopeCoordinator.CheckedSupplier creator,
                boolean isSameIdRecreationAllowed) throws Exception {
            return acquireDirect(sharedKey, staleSandboxId, creator, isSameIdRecreationAllowed, Long.MAX_VALUE);
        }

        private String acquireDirect(
                String sharedKey,
                String staleSandboxId,
                JiuwenBoxScopeCoordinator.CheckedSupplier creator,
                boolean isSameIdRecreationAllowed,
                long observedPublishEpoch) throws Exception {
            String resolvedId = coordinator.acquireOrCreate(new JiuwenBoxScopeCoordinator.AcquireRequest(
                    sharedKey,
                    null,
                    staleSandboxId,
                    waitBudgetMillis,
                    null,
                    () -> coordinator.getDirectSandboxId(sharedKey),
                    creator,
                    candidate -> publishDirectCandidate(sharedKey, candidate),
                    this::compensateDeleteDynamicSandbox,
                    this::deleteStaleSandboxBestEffort,
                    isSameIdRecreationAllowed,
                    observedPublishEpoch));
            return adoptAndPublish(resolvedId);
        }

        private JiuwenBoxScopeCoordinator.CreateCandidate reuseKeptOrCreateColdManagedSandbox() throws Exception {
            String keptId = coordinator.getDirectSandboxId(sharedScopeKey());
            if (isNonBlank(keptId)) {
                return new JiuwenBoxScopeCoordinator.CreateCandidate(keptId, false);
            }
            return createAndUploadNewSandbox(null);
        }

        private String resolveDirectSandboxId() throws Exception {
            if (isResolved && isNonBlank(sandboxId)) {
                publishSandboxId();
                return sandboxId;
            }
            String envPin = envReader.apply("JIUWENBOX_SANDBOX_ID");
            String pinId = isNonBlank(envPin) ? envPin : initialEndpointSandboxId;
            boolean isCreateTarget = Boolean.TRUE.equals(launcherExtraParams().get("create_with_sandbox_id"));
            if (!isNonBlank(pinId) && !isCreateTarget) {
                pinId = sandboxIdFromLauncherExtraParams();
            }
            if (isNonBlank(pinId)) {
                coordinator.seedDirectSandboxIdIfAbsent(sharedScopeKey(), pinId);
                return adoptAndPublish(pinId);
            }
            return acquireDirect(sharedScopeKey(), null, () -> createAndUploadNewSandbox(null));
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
            return awaitReady(sandboxId, timeout, interval, false, null);
        }

        private SandboxInfo awaitReady(
                String sandboxId,
                Duration timeout,
                Duration interval,
                boolean isNewDynamicCandidate,
                DynamicCreationCleanupGuard cleanupGuard) throws Exception {
            boolean isManagedExisting = managedContext != null && !isNewDynamicCandidate;
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                SandboxInfo info = describeExistingGeneration(sandboxId, isManagedExisting);
                switch (info.phase()) {
                    case READY:
                        return info;
                    case ERROR:
                        if (isNewDynamicCandidate) {
                            compensateNewCandidateOnError(sandboxId, cleanupGuard);
                        }
                        throw new IllegalStateException(
                                "Sandbox " + sandboxId + " entered error: " + info.errorMessage());
                    default:
                        Thread.sleep(Math.max(interval.toMillis(), 50L));
                }
            }
            if (isManagedExisting) {
                bestEffortDeleteManagedExisting(sandboxId);
            } else if (cleanupGuard != null && cleanupGuard.isEligible) {
                cleanupGuard.compensate();
            } else {
                bestEffortDelete(sandboxId);
            }
            throw new TimeoutException(
                    "Sandbox " + sandboxId + " not ready within " + timeout.toSeconds() + "s");
        }

        private void compensateNewCandidateOnError(
                String sandboxId, DynamicCreationCleanupGuard cleanupGuard) {
            if (cleanupGuard == null || !cleanupGuard.isEligible) {
                bestEffortDelete(sandboxId);
                return;
            }
            cleanupGuard.compensate();
        }

        private SandboxInfo describeExistingGeneration(String sandboxId, boolean shouldCheckGeneration)
                throws IOException, InterruptedException {
            if (!shouldCheckGeneration) {
                return describe(sandboxId);
            }
            requireManagedGenerationActive();
            SandboxInfo info;
            try {
                info = describe(sandboxId);
            } catch (JiuwenBoxHttpException exception) {
                requireManagedGenerationActive();
                throw exception;
            }
            requireManagedGenerationActive();
            return info;
        }

        private void requireManagedGenerationActive() throws IOException {
            if (managedContext != null && !managedContext.coordinator().isGenerationActive(managedContext)) {
                throw new IOException("Sandbox generation is no longer active");
            }
        }

        private void awaitReady(SandboxInfo created, DynamicCreationCleanupGuard cleanupGuard) throws Exception {
            if (created.phase() == SandboxPhase.ERROR) {
                compensateNewCandidateOnError(created.id(), cleanupGuard);
                throw new IllegalStateException(
                        "Sandbox " + created.id() + " entered error: " + created.errorMessage());
            }
            awaitReady(created.id(), provisioningTimeout(), provisioningPollInterval(), true, cleanupGuard);
        }

        void ensureReady(String sandboxId) throws Exception {
            long observedPublishEpoch = coordinator.currentPublishEpoch(createFlightKey());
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
                    awaitReady(recreateSandboxAfterLoss(sandboxId, observedPublishEpoch));
            }
        }

        SandboxInfo startAndAwait(String sandboxId) throws Exception {
            JiuwenBoxClient activeClient = getClient();
            if (managedContext != null) {
                synchronized (managedContext.generationScope()) {
                    requireManagedGenerationActive();
                    activeClient.startSandbox(sandboxId);
                }
            } else {
                activeClient.startSandbox(sandboxId);
            }
            return awaitReady(sandboxId);
        }

        SandboxInfo restartAndAwait(String sandboxId) throws Exception {
            JiuwenBoxClient activeClient = getClient();
            if (managedContext != null) {
                synchronized (managedContext.generationScope()) {
                    requireManagedGenerationActive();
                    activeClient.restartSandbox(sandboxId);
                }
            } else {
                activeClient.restartSandbox(sandboxId);
            }
            return awaitReady(sandboxId);
        }

        private void bestEffortDeleteManagedExisting(String sandboxId) {
            try {
                JiuwenBoxClient activeClient = getClient();
                synchronized (managedContext.generationScope()) {
                    if (managedContext.coordinator().isGenerationActive(managedContext)) {
                        activeClient.deleteSandbox(sandboxId);
                    }
                }
            } catch (InterruptedException | IOException ignored) {
                // Cleanup failure or generation rejection must not mask the readiness timeout.
            }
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
                    SandboxInfo info = describeExistingGeneration(sandboxId, managedContext != null);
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

        int resolveRecreateRetries() {
            String raw = envReader.apply("JIUWENBOX_SANDBOX_RECREATE_RETRIES");
            if (raw == null || raw.isBlank()) {
                return DEFAULT_RECREATE_RETRIES;
            }
            try {
                return Math.max(Integer.parseInt(raw), 0);
            } catch (NumberFormatException exception) {
                return DEFAULT_RECREATE_RETRIES;
            }
        }

        <T> T executeWithSandboxRetry(CheckedFunction<String, T> operation) throws Exception {
            return executeWithSandboxRetry(operation, true);
        }

        <T> T executeWithSandboxRetry(
                CheckedFunction<String, T> operation, boolean shouldRetryConflict) throws Exception {
            int maxRetries = resolveRecreateRetries();
            String current = getSandboxId();
            Exception last = null;
            for (int attempt = 0; attempt <= maxRetries; attempt++) {
                long observedPublishEpoch = coordinator.currentPublishEpoch(createFlightKey());
                try {
                    ensureReady(current);
                    return operation.apply(current);
                } catch (Exception exception) {
                    last = exception;
                    if (shouldRetryConflict
                            && exception instanceof JiuwenBoxHttpException http
                            && http.getStatusCode() == 409
                            && attempt < maxRetries) {
                        // Conflict caused by a non-ready sandbox: recover state and retry once.
                        continue;
                    }
                    if (!isSandboxNotFoundError(exception)) {
                        throw exception;
                    }
                    current = recreateSandboxAfterLoss(current, observedPublishEpoch);
                    // Dynamic recreation is ready/uploaded before publication; the next attempt
                    // revalidates an adopted pin without a second generation-fenced poll here.
                }
                if (recreateRetryDelayMillis > 0L) {
                    Thread.sleep(recreateRetryDelayMillis);
                }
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
            SandboxBackgroundJobRequest request = new SandboxBackgroundJobRequest(
                    shellCommand(command),
                    jobId,
                    cwd == null || ".".equals(cwd) ? null : cwd,
                    environment,
                    null);
            // A ready sandbox returning 409 means the custom job id is already in use.
            // That conflict must not be retried by the shared sandbox-not-ready loop.
            return executeWithSandboxRetry(sandboxId -> submitBackgroundJob(sandboxId, request), false);
        }

        private SandboxBackgroundJob submitBackgroundJob(
                String sandboxId, SandboxBackgroundJobRequest request) throws Exception {
            try {
                return getClient().execBackground(sandboxId, request);
            } catch (JiuwenBoxHttpException exception) {
                if (exception.getStatusCode() != 409) {
                    throw exception;
                }
                if (describe(sandboxId).ready()) {
                    throw exception;
                }
                ensureReady(sandboxId);
                return getClient().execBackground(sandboxId, request);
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
            return recreateSandboxAfterLoss(
                    staleSandboxId, coordinator.currentPublishEpoch(createFlightKey()));
        }

        String recreateSandboxAfterLoss(String staleSandboxId, long observedPublishEpoch) throws Exception {
            if (!isNonBlank(baseUrl())) {
                throw new IllegalArgumentException("jiuwenbox provider requires endpoint.base_url");
            }
            String sharedKey = sharedScopeKey();
            boolean isSameIdRecreationAllowed = isRequestedSameSandboxId(
                    sandboxCreateOptionsFromLauncherExtraParams(), staleSandboxId);
            if (managedContext != null) {
                String launcherPin = sandboxIdFromLauncherExtraParams();
                boolean isExplicitPinLeader = isNonBlank(launcherPin) && !Objects.equals(launcherPin, staleSandboxId);
                return acquireManaged(
                        managedContext.generationScope(),
                        staleSandboxId,
                        () -> {
                            coordinator.invalidateDirectCacheIfMatch(sharedKey, staleSandboxId);
                            return resolveOrCreateForRecreate(staleSandboxId);
                        },
                        this::compensateDeleteDynamicSandbox,
                        isExplicitPinLeader,
                        isSameIdRecreationAllowed,
                        observedPublishEpoch);
            }
            return acquireDirect(sharedKey, staleSandboxId, () -> {
                coordinator.invalidateDirectCacheIfMatch(sharedKey, staleSandboxId);
                return resolveOrCreateForRecreate(staleSandboxId);
            }, isSameIdRecreationAllowed, observedPublishEpoch);
        }

        private Object createFlightKey() {
            return managedContext != null ? managedContext.generationScope() : sharedScopeKey();
        }

        private JiuwenBoxScopeCoordinator.CreateCandidate resolveOrCreateForRecreate(String staleSandboxId)
                throws Exception {
            String launcherPin = sandboxIdFromLauncherExtraParams();
            if (isNonBlank(launcherPin) && !Objects.equals(launcherPin, staleSandboxId)) {
                return new JiuwenBoxScopeCoordinator.CreateCandidate(launcherPin, false);
            }
            return createAndUploadNewSandbox(staleSandboxId);
        }

        private static final class DynamicCreationCleanupGuard {
            private final JiuwenBoxClient client;
            private final String sandboxId;
            private final boolean isEligible;
            private boolean isCandidateHandedOff;
            private boolean isCompensationComplete;

            private DynamicCreationCleanupGuard(
                    JiuwenBoxClient client, String sandboxId, boolean isEligible) {
                this.client = client;
                this.sandboxId = sandboxId;
                this.isEligible = isEligible;
            }

            private void markCandidateHandedOff() {
                isCandidateHandedOff = true;
            }

            private void compensate() {
                if (!isEligible || isCandidateHandedOff || isCompensationComplete) {
                    return;
                }
                Optional<Throwable> cleanupFailure = IsolatedActions.runIsolated(() -> {
                    client.deleteSandbox(sandboxId);
                    return null;
                });
                if (cleanupFailure.isEmpty()) {
                    isCompensationComplete = true;
                    return;
                }
                LOGGER.warn("Best-effort pre-candidate delete failed for dynamic sandbox {}",
                        sandboxId, cleanupFailure.get());
            }
        }

        private JiuwenBoxScopeCoordinator.CreateCandidate createAndUploadNewSandbox(String staleSandboxId)
                throws Exception {
            configureServerIdleTimeout();
            JiuwenBoxClient activeClient = getClient();
            Map<String, Object> createOptions = sandboxCreateOptionsFromLauncherExtraParams();
            SandboxInfo created = activeClient.createSandboxRef(createOptions);
            String newId = created.id();
            if (!isAcceptableCreatedSandboxId(newId, staleSandboxId, createOptions)) {
                throw new IOException("JiuwenBox createSandbox returned invalid or stale id: " + newId);
            }
            DynamicCreationCleanupGuard cleanupGuard = new DynamicCreationCleanupGuard(
                    activeClient, newId, !hasCreationMeaningfulSandboxId(createOptions));
            try {
                if (!created.ready()) {
                    awaitReady(created, cleanupGuard);
                }
                uploadPreserveFilesBestEffort(
                        activeClient, newId, launcherExtraParams().get("preserve_files_upload"));
                JiuwenBoxScopeCoordinator.CreateCandidate candidate =
                        new JiuwenBoxScopeCoordinator.CreateCandidate(newId, true);
                cleanupGuard.markCandidateHandedOff();
                return candidate;
            } finally {
                cleanupGuard.compensate();
            }
        }

        private static boolean hasCreationMeaningfulSandboxId(Map<String, Object> createOptions) {
            return createOptions.get("sandbox_id") instanceof String sandboxId && !sandboxId.isBlank();
        }

        private static boolean isRequestedSameSandboxId(Map<String, Object> createOptions, String staleSandboxId) {
            return isNonBlank(staleSandboxId)
                    && hasCreationMeaningfulSandboxId(createOptions)
                    && Objects.equals(createOptions.get("sandbox_id"), staleSandboxId);
        }

        private static boolean isAcceptableCreatedSandboxId(
                String newId, String staleSandboxId, Map<String, Object> createOptions) {
            if (!isNonBlank(newId)) {
                return false;
            }
            if (!Objects.equals(newId, staleSandboxId)) {
                return true;
            }
            return isRequestedSameSandboxId(createOptions, staleSandboxId);
        }

        private SandboxLifecycleProvider.PublishOutcome publishManagedCandidate(
                JiuwenBoxScopeCoordinator.CreateCandidate candidate) {
            String sharedKey = sharedScopeKey();
            String candidateId = candidate.sandboxId();
            JiuwenBoxScopeCoordinator scopeCoordinator = coordinator;
            return managedContext.coordinator().publish(
                    managedContext,
                    candidateId,
                    candidate.isNewlyCreatedDynamicId(),
                    () -> {
                        synchronized (stateLock) {
                            this.sandboxId = candidateId;
                            this.isResolved = true;
                        }
                        scopeCoordinator.putDirectSandboxId(sharedKey, candidateId);
                        managedContext.coordinator().registerEvictionCleanup(
                                managedContext,
                                () -> scopeCoordinator.invalidateDirectCacheIfMatch(sharedKey, candidateId));
                    });
        }

        private SandboxLifecycleProvider.PublishOutcome publishDirectCandidate(
                String sharedKey,
                JiuwenBoxScopeCoordinator.CreateCandidate candidate) {
            coordinator.putDirectSandboxId(sharedKey, candidate.sandboxId());
            synchronized (stateLock) {
                this.sandboxId = candidate.sandboxId();
                this.isResolved = true;
            }
            return SandboxLifecycleProvider.PublishOutcome.COMMITTED;
        }

        private void compensateDeleteDynamicSandbox(String dynamicSandboxId) {
            deleteBestEffort(dynamicSandboxId, "orphan", true);
        }

        private void deleteStaleSandboxBestEffort(String staleSandboxId) {
            deleteBestEffort(staleSandboxId, "stale", false);
        }

        private void deleteBestEffort(String targetSandboxId, String label, boolean shouldWarnOnFailure) {
            if (!isNonBlank(targetSandboxId)) {
                return;
            }
            try {
                getClient().deleteSandbox(targetSandboxId);
            } catch (InterruptedException interrupted) {
                // G.CON.10: best-effort cleanup exits cooperatively without self-interrupt.
                if (shouldWarnOnFailure) {
                    LOGGER.warn("Interrupted while deleting {} sandbox {}", label, targetSandboxId);
                } else {
                    LOGGER.debug("Interrupted while deleting {} sandbox {}", label, targetSandboxId);
                }
            } catch (IOException ex) {
                if (shouldWarnOnFailure) {
                    LOGGER.warn("Best-effort delete failed for {} sandbox {}: {}",
                            label, targetSandboxId, ex.getMessage());
                } else {
                    LOGGER.debug("Best-effort delete failed for {} sandbox {}: {}",
                            label, targetSandboxId, ex.getMessage());
                }
            }
        }

        private String adoptAndPublish(String candidateId) {
            adoptLocalResolvedId(candidateId);
            publishSandboxId();
            return currentSandboxId();
        }

        private void adoptLocalResolvedId(String candidateId) {
            if (!isNonBlank(candidateId)) {
                return;
            }
            synchronized (stateLock) {
                if (managedContext != null) {
                    String authoritative = managedContext.generationScope().authoritativeSandboxId();
                    if (isNonBlank(authoritative) && !Objects.equals(authoritative, candidateId)) {
                        this.sandboxId = authoritative;
                        this.isResolved = true;
                        return;
                    }
                }
                this.sandboxId = candidateId;
                this.isResolved = true;
            }
        }

        @SuppressWarnings("unchecked")
        private void publishSandboxId() {
            String currentId = sandboxId;
            if (config == null || config.getParams() == null || !isNonBlank(currentId)) {
                return;
            }
            Object callback = config.getParams().get(SandboxLifecycleProvider.SANDBOX_ID_CALLBACK_PARAM);
            if (callback instanceof Consumer<?> consumer) {
                ((Consumer<String>) consumer).accept(currentId);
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
            Optional<String> authorization = mergeInjectedHeaders(merged, authHeaders);
            if (authorization.isEmpty()) {
                authorization = resolveApiToken(apiToken).map(token -> "Bearer " + token);
            }
            authorization.ifPresent(value -> merged.put(HEADER_AUTHORIZATION, value));
            return Map.copyOf(merged);
        }

        /**
         * Copies non-authorization headers and extracts the last non-blank {@code Authorization}.
         *
         * @param merged destination map receiving non-authorization headers
         * @param authHeaders runtime-injected headers, may be {@code null}
         * @return trimmed {@code Authorization} value, empty when absent or blank
         */
        private static Optional<String> mergeInjectedHeaders(
                Map<String, String> merged, Map<String, String> authHeaders) {
            if (authHeaders == null) {
                return Optional.empty();
            }
            Optional<String> authorization = Optional.empty();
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
                    authorization = Optional.of(trimmed);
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

    /**
     * Coordinates per-scope single-flight sandbox creation/recreation, direct-mode shared ID caching,
     * and per-backend {@code PUT /api/v1/timeout} deduplication without global blocking locks.
     */
    static final class JiuwenBoxScopeCoordinator {
        private final SlotTable<CreateFlight> createSlots = new SlotTable<>();
        private final SlotTable<TimeoutFlight> timeoutSlots = new SlotTable<>();
        private final ConcurrentHashMap<String, String> directSharedSandboxIds = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Object, AtomicLong> publishEpochs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, TimeoutConfig> appliedTimeouts = new ConcurrentHashMap<>();

        record CreateCandidate(String sandboxId, boolean isNewlyCreatedDynamicId) {
        }

        record AcquireRequest(
                Object flightKey,
                SandboxLifecycleProvider.GenerationScope publicationMonitor,
                String staleSandboxId,
                long waitBudgetMillis,
                BooleanSupplier scopeStillValid,
                Supplier<String> currentCacheReader,
                CheckedSupplier creatorAndUploader,
                CheckedFunction<CreateCandidate, SandboxLifecycleProvider.PublishOutcome> publisher,
                Consumer<String> lateCompensator,
                Consumer<String> staleCleaner,
                boolean isSameIdRecreationAllowed,
                long observedPublishEpoch) {
            AcquireRequest {
                if (publicationMonitor != null) {
                    Objects.requireNonNull(scopeStillValid,
                            "scopeStillValid is required when publicationMonitor is present");
                }
            }

            AcquireRequest(
                    Object flightKey,
                    SandboxLifecycleProvider.GenerationScope publicationMonitor,
                    String staleSandboxId,
                    long waitBudgetMillis,
                    BooleanSupplier scopeStillValid,
                    Supplier<String> currentCacheReader,
                    CheckedSupplier creatorAndUploader,
                    CheckedFunction<CreateCandidate, SandboxLifecycleProvider.PublishOutcome> publisher,
                    Consumer<String> lateCompensator,
                    Consumer<String> staleCleaner) {
                this(
                        flightKey,
                        publicationMonitor,
                        staleSandboxId,
                        waitBudgetMillis,
                        scopeStillValid,
                        currentCacheReader,
                        creatorAndUploader,
                        publisher,
                        lateCompensator,
                        staleCleaner,
                        false,
                        Long.MAX_VALUE);
            }

            AcquireRequest(
                    Object flightKey,
                    SandboxLifecycleProvider.GenerationScope publicationMonitor,
                    String staleSandboxId,
                    long waitBudgetMillis,
                    BooleanSupplier scopeStillValid,
                    Supplier<String> currentCacheReader,
                    CheckedSupplier creatorAndUploader,
                    CheckedFunction<CreateCandidate, SandboxLifecycleProvider.PublishOutcome> publisher,
                    Consumer<String> lateCompensator,
                    Consumer<String> staleCleaner,
                    boolean isSameIdRecreationAllowed) {
                this(
                        flightKey,
                        publicationMonitor,
                        staleSandboxId,
                        waitBudgetMillis,
                        scopeStillValid,
                        currentCacheReader,
                        creatorAndUploader,
                        publisher,
                        lateCompensator,
                        staleCleaner,
                        isSameIdRecreationAllowed,
                        Long.MAX_VALUE);
            }
        }

        private record AcquireAttempt(Optional<String> resolvedId, Optional<CreateFlight> flightToWait) {
            private static AcquireAttempt completed(String resolvedId) {
                return new AcquireAttempt(Optional.of(resolvedId), Optional.empty());
            }

            private static AcquireAttempt follower(CreateFlight flightToWait) {
                return new AcquireAttempt(Optional.empty(), Optional.of(flightToWait));
            }
        }

        @FunctionalInterface
        interface CheckedSupplier {
            /**
             * Creates or resolves a sandbox candidate for publication.
             *
             * @return resolved or newly created sandbox candidate
             * @throws Exception if sandbox creation or upload fails
             */
            CreateCandidate get() throws Exception;
        }

        @FunctionalInterface
        interface CheckedRunnable {
            /**
             * Executes a fallible action within coordinator deduplication.
             *
             * @throws Exception if execution fails
             */
            void run() throws Exception;
        }

        String acquireOrCreate(AcquireRequest request) throws Exception {
            return acquireOrCreate(request, false);
        }

        String acquireExplicitPinOrCreate(AcquireRequest request) throws Exception {
            return acquireOrCreate(request, true);
        }

        private String acquireOrCreate(AcquireRequest request, boolean isExplicitPinLeader) throws Exception {
            Objects.requireNonNull(request, "request");
            Object flightKey = Objects.requireNonNull(request.flightKey(), "flightKey");
            long effectiveBudgetMillis = Math.max(request.waitBudgetMillis(), 1L);
            while (true) {
                checkScopeStillValid(request);
                RefSlot<CreateFlight> slot = createSlots.acquire(flightKey);
                try {
                    CreateFlight toWait;
                    synchronized (slot) {
                        toWait = slot.inFlight;
                    }
                    if (toWait == null) {
                        AcquireAttempt attempt = isExplicitPinLeader
                                ? admitExplicitPinLeader(request, slot)
                                : admitDynamicLeader(request, slot);
                        if (attempt.resolvedId().isPresent()) {
                            return attempt.resolvedId().get();
                        }
                        toWait = attempt.flightToWait().orElseThrow();
                    }
                    Optional<String> awaited = awaitFollower(request, toWait, effectiveBudgetMillis);
                    if (awaited.isPresent()) {
                        return awaited.get();
                    }
                } finally {
                    createSlots.release(flightKey, slot);
                }
            }
        }

        private AcquireAttempt admitExplicitPinLeader(AcquireRequest request, RefSlot<CreateFlight> slot)
                throws Exception {
            Optional<SandboxLifecycleProvider.GenerationScope> scope = scopeMonitor(request);
            if (scope.isEmpty()) {
                return admitDynamicLeader(request, slot);
            }
            synchronized (scope.get()) {
                CreateFlight myFlight = null;
                CreateFlight toWait;
                synchronized (slot) {
                    toWait = slot.inFlight;
                    if (toWait == null) {
                        checkScopeStillValid(request);
                        String cached = request.currentCacheReader().get();
                        if (isAcceptableCachedId(cached, request)) {
                            return AcquireAttempt.completed(cached);
                        }
                        myFlight = new CreateFlight(new CompletableFuture<>());
                        slot.inFlight = myFlight;
                    }
                }
                if (myFlight != null) {
                    return AcquireAttempt.completed(executeAsLeader(request, slot, myFlight));
                }
                return AcquireAttempt.follower(toWait);
            }
        }

        private AcquireAttempt admitDynamicLeader(AcquireRequest request, RefSlot<CreateFlight> slot) throws Exception {
            CreateFlight myFlight = null;
            CreateFlight toWait;
            synchronized (slot) {
                toWait = slot.inFlight;
                if (toWait == null) {
                    String cached = request.currentCacheReader().get();
                    if (isAcceptableCachedId(cached, request)) {
                        return AcquireAttempt.completed(cached);
                    }
                    myFlight = new CreateFlight(new CompletableFuture<>());
                    slot.inFlight = myFlight;
                }
            }
            if (myFlight != null) {
                return AcquireAttempt.completed(executeAsLeader(request, slot, myFlight));
            }
            return AcquireAttempt.follower(toWait);
        }

        private Optional<String> awaitFollower(
                AcquireRequest request, CreateFlight toWait, long effectiveBudgetMillis) throws Exception {
            String publishedId = awaitAttempt(toWait.future(), effectiveBudgetMillis);
            if (request.scopeStillValid() != null && !request.scopeStillValid().getAsBoolean()) {
                throw new IOException("Sandbox generation was invalidated while waiting for creation");
            }
            String latest = request.currentCacheReader().get();
            if (isAcceptablePublishedId(latest, request)) {
                return Optional.of(latest);
            }
            LOGGER.debug("In-flight sandbox {} disappeared before waiter wakeup; re-entering", publishedId);
            return Optional.empty();
        }

        private static void checkScopeStillValid(AcquireRequest request) throws IOException {
            if (request.scopeStillValid() != null && !request.scopeStillValid().getAsBoolean()) {
                throw new IOException("Sandbox generation is no longer active");
            }
        }

        private static Optional<SandboxLifecycleProvider.GenerationScope> scopeMonitor(AcquireRequest request) {
            return Optional.ofNullable(request.publicationMonitor());
        }

        Optional<String> awaitInFlightIfPresent(
                Object flightKey,
                long waitBudgetMillis,
                Supplier<String> currentCacheReader) throws Exception {
            Objects.requireNonNull(flightKey, "flightKey");
            Optional<RefSlot<CreateFlight>> slotOpt = createSlots.find(flightKey);
            if (slotOpt.isEmpty()) {
                return Optional.empty();
            }
            RefSlot<CreateFlight> slot = slotOpt.get();
            CreateFlight toWait;
            synchronized (slot) {
                if (slot.isRemoved || slot.inFlight == null) {
                    return Optional.empty();
                }
                slot.refCount++;
                toWait = slot.inFlight;
            }
            try {
                awaitAttempt(toWait.future(), Math.max(waitBudgetMillis, 1L));
                String latest = currentCacheReader.get();
                if (!isNonBlank(latest)) {
                    throw new IOException("Awaited sandbox was removed before use");
                }
                return Optional.of(latest);
            } finally {
                createSlots.release(flightKey, slot);
            }
        }

        private String executeAsLeader(
                AcquireRequest request,
                RefSlot<CreateFlight> slot,
                CreateFlight myFlight) throws Exception {
            IsolatedActions.IsolatedOutcome<CreateCandidate> creation =
                    IsolatedActions.callIsolated(() -> createCandidate(request));
            Optional<SandboxLifecycleProvider.GenerationScope> scope = scopeMonitor(request);
            if (scope.isEmpty()) {
                return publishAndSettleLeader(request, slot, myFlight, creation);
            }
            synchronized (scope.get()) {
                return publishAndSettleLeader(request, slot, myFlight, creation);
            }
        }

        private String publishAndSettleLeader(
                AcquireRequest request,
                RefSlot<CreateFlight> slot,
                CreateFlight myFlight,
                IsolatedActions.IsolatedOutcome<CreateCandidate> creation) throws Exception {
            LeaderResult result = null;
            Throwable failure = creation.failure();
            String publishedId = null;
            try {
                if (failure == null) {
                    IsolatedActions.IsolatedOutcome<LeaderResult> execution =
                            IsolatedActions.callIsolated(() -> publishLeaderCandidate(request, creation.value()));
                    result = execution.value();
                    failure = execution.hasFailure() ? execution.failure() : result.failure();
                    publishedId = failure == null ? result.publishedId() : null;
                }
                if (failure == null) {
                    bumpPublishEpoch(request.flightKey());
                    return publishedId;
                }
                throw rethrow(failure);
            } finally {
                try {
                    runPostFlightCleanups(request, result);
                } finally {
                    // Clear slot by attempt identity BEFORE completing future (SC-08 / SC-09).
                    synchronized (slot) {
                        if (slot.inFlight == myFlight) {
                            slot.inFlight = null;
                        }
                    }
                    if (failure == null) {
                        myFlight.future().complete(publishedId);
                    } else {
                        myFlight.future().completeExceptionally(failure);
                    }
                }
            }
        }

        private void runPostFlightCleanups(AcquireRequest request, LeaderResult result) {
            if (result == null) {
                return;
            }
            if (result.candidateToCompensate() != null && request.lateCompensator() != null) {
                runBestEffortCleanup(result.candidateToCompensate(), request.lateCompensator(), "compensation");
            }
            if (result.staleIdToDelete() != null && request.staleCleaner() != null) {
                runBestEffortCleanup(result.staleIdToDelete(), request.staleCleaner(), "stale");
            }
        }

        private CreateCandidate createCandidate(AcquireRequest request) throws Exception {
            CreateCandidate candidate = request.creatorAndUploader().get();
            if (candidate == null || !isAcceptablePublishedId(candidate.sandboxId(), request)) {
                throw new IOException("Sandbox provider returned invalid or stale sandbox id: "
                        + (candidate == null ? "null" : candidate.sandboxId()));
            }
            return candidate;
        }

        private LeaderResult publishLeaderCandidate(
                AcquireRequest request, CreateCandidate candidate) throws Exception {
            SandboxLifecycleProvider.PublishOutcome outcome = request.publisher().apply(candidate);
            if (outcome == SandboxLifecycleProvider.PublishOutcome.COMMITTED) {
                String staleToDelete = isNonBlank(request.staleSandboxId())
                        && !Objects.equals(request.staleSandboxId(), candidate.sandboxId())
                        ? request.staleSandboxId() : null;
                return new LeaderResult(candidate.sandboxId(), null, staleToDelete, null);
            }
            String compensateId = candidate.isNewlyCreatedDynamicId()
                    && (outcome == SandboxLifecycleProvider.PublishOutcome.REJECTED
                    || outcome == SandboxLifecycleProvider.PublishOutcome.FAILED_NOT_COMMITTED)
                    ? candidate.sandboxId() : null;
            return new LeaderResult(null, compensateId, null, buildPublishFailure(outcome, candidate.sandboxId()));
        }

        private void runBestEffortCleanup(String targetId, Consumer<String> cleaner, String label) {
            Optional<Throwable> failure = IsolatedActions.runIsolated(() -> cleaner.accept(targetId));
            if (failure.isEmpty()) {
                return;
            }
            Throwable error = failure.get();
            if (error instanceof Error fatal) {
                throw fatal;
            }
            LOGGER.warn("Best-effort {} delete failed for sandbox {}", label, targetId, error);
        }

        void ensureServerIdleTimeout(String baseUrl, TimeoutConfig desiredConfig, CheckedRunnable putAction) {
            if (!isNonBlank(baseUrl) || desiredConfig == null
                    || (desiredConfig.idleTimeout() == null && desiredConfig.idleCheckInterval() == null)) {
                return;
            }
            String canonicalUrl = normalizeBaseUrl(baseUrl);
            while (true) {
                if (!timeoutSlots.containsKey(canonicalUrl)
                        && Objects.equals(appliedTimeouts.get(canonicalUrl), desiredConfig)) {
                    return;
                }
                RefSlot<TimeoutFlight> slot = timeoutSlots.acquire(canonicalUrl);
                TimeoutFlight existing = null;
                TimeoutFlight myFlight = null;
                try {
                    synchronized (slot) {
                        if (slot.inFlight != null) {
                            existing = slot.inFlight;
                        } else {
                            if (Objects.equals(appliedTimeouts.get(canonicalUrl), desiredConfig)) {
                                return;
                            }
                            myFlight = new TimeoutFlight(desiredConfig, new CompletableFuture<>());
                            slot.inFlight = myFlight;
                        }
                    }
                    if (existing != null) {
                        if (awaitTimeoutFlight(existing, desiredConfig)) {
                            return;
                        }
                        continue;
                    }
                    executeTimeoutPut(canonicalUrl, myFlight, putAction, slot);
                    return;
                } finally {
                    timeoutSlots.release(canonicalUrl, slot);
                }
            }
        }

        private boolean awaitTimeoutFlight(TimeoutFlight existing, TimeoutConfig desiredConfig) {
            try {
                existing.future().get();
            } catch (InterruptedException interrupted) {
                // G.CON.10: abort best-effort timeout wait cooperatively without self-interrupt.
                LOGGER.debug("Interrupted while waiting for in-flight PUT /api/v1/timeout: {}",
                        interrupted.getMessage());
                return true;
            } catch (ExecutionException execution) {
                LOGGER.debug("Best-effort PUT /api/v1/timeout waiter observed failure: {}", execution.getMessage());
            }
            return Objects.equals(existing.config(), desiredConfig);
        }

        private void executeTimeoutPut(
                String canonicalUrl,
                TimeoutFlight myFlight,
                CheckedRunnable putAction,
                RefSlot<TimeoutFlight> slot) {
            try {
                Optional<Throwable> outcome = IsolatedActions.runIsolated(() -> {
                    putAction.run();
                    return Boolean.TRUE;
                });
                if (outcome.isEmpty()) {
                    appliedTimeouts.put(canonicalUrl, myFlight.config());
                } else {
                    Throwable failure = outcome.get();
                    if (failure instanceof Error error) {
                        throw error;
                    }
                    LOGGER.debug("Best-effort PUT /api/v1/timeout failed for {}: {}",
                            canonicalUrl, failure.getMessage());
                }
            } finally {
                synchronized (slot) {
                    if (slot.inFlight == myFlight) {
                        slot.inFlight = null;
                    }
                }
                myFlight.future().complete(null);
            }
        }

        private static String awaitAttempt(CompletableFuture<String> future, long waitBudgetMillis) throws Exception {
            try {
                return future.get(waitBudgetMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                // G.CON.10: propagate InterruptedException directly without self-interrupt.
                throw interrupted;
            } catch (TimeoutException timeout) {
                throw new IOException(
                        "Timed out waiting for in-flight sandbox creation after " + waitBudgetMillis + " ms",
                        timeout);
            } catch (ExecutionException execution) {
                throw rethrow(execution.getCause());
            }
        }

        private static IOException buildPublishFailure(
                SandboxLifecycleProvider.PublishOutcome outcome, String sandboxId) {
            return switch (outcome) {
                case REJECTED -> new IOException(
                        "Sandbox publish rejected by gateway generation fence: " + sandboxId);
                case FAILED_NOT_COMMITTED -> new IOException(
                        "Sandbox store write failed before commit: " + sandboxId);
                case FAILED_UNKNOWN -> new IOException(
                        "Sandbox store write outcome unknown after error: " + sandboxId);
                case COMMITTED -> new IOException("Unexpected committed failure state: " + sandboxId);
            };
        }

        private static boolean isUsableCandidate(String candidateId, String staleSandboxId) {
            return isNonBlank(candidateId) && !Objects.equals(candidateId, staleSandboxId);
        }

        private static boolean isAcceptablePublishedId(String candidateId, AcquireRequest request) {
            if (isUsableCandidate(candidateId, request.staleSandboxId())) {
                return true;
            }
            return request.isSameIdRecreationAllowed()
                    && isNonBlank(candidateId)
                    && Objects.equals(candidateId, request.staleSandboxId());
        }

        private boolean isAcceptableCachedId(String cachedId, AcquireRequest request) {
            if (isUsableCandidate(cachedId, request.staleSandboxId())) {
                return true;
            }
            // Same ID in cache may still be the dead pin observed at loss time. Accept it only
            // after a later successful publish, which is the completed same-ID recreation.
            return isAcceptablePublishedId(cachedId, request)
                    && currentPublishEpoch(request.flightKey()) > request.observedPublishEpoch();
        }

        long currentPublishEpoch(Object flightKey) {
            if (flightKey == null) {
                return 0L;
            }
            AtomicLong epoch = publishEpochs.get(flightKey);
            return epoch == null ? 0L : epoch.get();
        }

        private void bumpPublishEpoch(Object flightKey) {
            if (flightKey != null) {
                publishEpochs.computeIfAbsent(flightKey, key -> new AtomicLong()).incrementAndGet();
            }
        }

        private static Exception rethrow(Throwable throwable) throws Exception {
            if (throwable instanceof Exception exception) {
                return exception;
            }
            if (throwable instanceof Error error) {
                throw error;
            }
            return new IOException("Sandbox creation failed", throwable);
        }

        String getDirectSandboxId(String sharedScopeKey) {
            return directSharedSandboxIds.get(sharedScopeKey);
        }

        void putDirectSandboxId(String sharedScopeKey, String sandboxId) {
            if (sharedScopeKey != null && isNonBlank(sandboxId)) {
                directSharedSandboxIds.put(sharedScopeKey, sandboxId);
            }
        }

        void seedDirectSandboxIdIfAbsent(String sharedScopeKey, String sandboxId) {
            if (sharedScopeKey != null && isNonBlank(sandboxId)) {
                directSharedSandboxIds.putIfAbsent(sharedScopeKey, sandboxId);
            }
        }

        boolean invalidateDirectCacheIfMatch(String sharedScopeKey, String physicalSandboxId) {
            return sharedScopeKey != null && isNonBlank(physicalSandboxId)
                    && directSharedSandboxIds.remove(sharedScopeKey, physicalSandboxId);
        }

        List<String> clearDirectCacheByBaseUrl(String baseUrl) {
            String prefix = normalizeBaseUrl(baseUrl);
            List<String> removed = new ArrayList<>();
            for (String key : List.copyOf(directSharedSandboxIds.keySet())) {
                if (key.startsWith(prefix)) {
                    String id = directSharedSandboxIds.remove(key);
                    if (isNonBlank(id) && !removed.contains(id)) {
                        removed.add(id);
                    }
                }
            }
            return removed;
        }

        int activeSlotCount() {
            return createSlots.size();
        }

        int slotRefCount(Object flightKey) {
            return createSlots.refCount(flightKey);
        }

        int activeTimeoutInFlightCount() {
            return timeoutSlots.size();
        }

        int timeoutSlotRefCount(String baseUrl) {
            return timeoutSlots.refCount(normalizeBaseUrl(baseUrl));
        }

        boolean hasTimeoutInFlight(String baseUrl) {
            return timeoutSlots.containsKey(normalizeBaseUrl(baseUrl));
        }

        int appliedTimeoutCacheSize() {
            return appliedTimeouts.size();
        }

        static String normalizeBaseUrl(String baseUrl) {
            return baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        }

        private sealed interface FlightState permits CreateFlight, TimeoutFlight {
        }

        private record CreateFlight(CompletableFuture<String> future) implements FlightState {
        }

        private record LeaderResult(
                String publishedId, String candidateToCompensate, String staleIdToDelete, Throwable failure) {
        }

        private record TimeoutFlight(TimeoutConfig config, CompletableFuture<Void> future) implements FlightState {
        }

        private static final class RefSlot<T extends FlightState> {
            int refCount;
            T inFlight;
            boolean isRemoved;
        }

        private static final class SlotTable<T extends FlightState> {
            private final ConcurrentHashMap<Object, RefSlot<T>> map = new ConcurrentHashMap<>();

            RefSlot<T> acquire(Object key) {
                while (true) {
                    RefSlot<T> candidate = map.computeIfAbsent(key, ignored -> new RefSlot<>());
                    synchronized (candidate) {
                        if (candidate.isRemoved) {
                            continue;
                        }
                        candidate.refCount++;
                        return candidate;
                    }
                }
            }

            void release(Object key, RefSlot<T> slot) {
                boolean shouldRemove = false;
                synchronized (slot) {
                    slot.refCount--;
                    if (slot.refCount == 0 && slot.inFlight == null) {
                        slot.isRemoved = true;
                        shouldRemove = true;
                    }
                }
                if (shouldRemove) {
                    map.remove(key, slot);
                }
            }

            Optional<RefSlot<T>> find(Object key) {
                return Optional.ofNullable(map.get(key));
            }

            boolean containsKey(Object key) {
                return map.containsKey(key);
            }

            int size() {
                return map.size();
            }

            int refCount(Object key) {
                RefSlot<T> slot = map.get(key);
                if (slot == null) {
                    return 0;
                }
                synchronized (slot) {
                    return slot.refCount;
                }
            }
        }
    }
}

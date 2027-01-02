/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.memory;

import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.core.singleagent.rail.RunKind;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * External-memory provider adapter rail.
 *
 * <p>Mirrors Python's {@code ExternalMemoryRail} in
 * {@code openjiuwen/harness/rails/memory/external_memory_rail.py}.</p>
 *
 * <p>Mirrors Python's {@code tests.unit_tests.harness.rails.test_external_memory_rail} in
 * {@code tests/unit_tests/harness/rails/test_external_memory_rail.py}.</p>
 */
public class ExternalMemoryRail extends DeepAgentRail {

    public static final String EXTERNAL_MEMORY_PREFETCH_SECTION = "external_memory_prefetch";
    public static final double PREFETCH_TIMEOUT = 5.0;
    private static final Logger LOG = LoggerFactory.getLogger(ExternalMemoryRail.class);

    private final MemoryProvider provider;
    private final String userId;
    private final String scopeId;
    private final String sessionId;
    private final Set<String> ownedToolNames = new LinkedHashSet<>();
    private final Set<String> ownedToolIds = new LinkedHashSet<>();
    private volatile boolean isInitialized;
    private volatile int syncConsecutiveFailures;
    private volatile CompletableFuture<Void> syncTask;
    private final Object syncLock = new Object();
    private final Map<CallbackContext, String> prefetchByInvoke =
            new java.util.concurrent.ConcurrentHashMap<>();

    public ExternalMemoryRail(MemoryProvider provider) {
        this(provider, "__default__", "__default__", "__default__");
    }

    public ExternalMemoryRail(MemoryProvider provider, String userId, String scopeId, String sessionId) {
        setPriority(75);
        this.provider = provider;
        this.userId = defaultId(userId);
        this.scopeId = defaultId(scopeId);
        this.sessionId = defaultId(sessionId);
    }

    @Override
    public void init(DeepAgent agent) {
        super.init(agent);
        if (provider != null) {
            isInitialized = true;
        }
    }

    @Override
    public void uninit(DeepAgent agent) {
        ownedToolNames.clear();
        ownedToolIds.clear();
        isInitialized = false;
        prefetchByInvoke.clear();
    }

    @Override
    public void beforeInvoke(CallbackContext ctx) {
        if (!isInitialized && provider != null) {
            provider.initialize(Map.of(
                    "user_id", userId,
                    "scope_id", scopeId,
                    "session_id", sessionId
            )).join();
            isInitialized = true;
        }
        if (ctx.get("external_memory_prefetch") != null) {
            prefetchByInvoke.put(ctx, String.valueOf(ctx.get("external_memory_prefetch")));
        }
    }

    @Override
    public void beforeModelCall(CallbackContext ctx) {
        if (!isInitialized) {
            return;
        }
        String rawContext = prefetchByInvoke.get(ctx);
        if (rawContext == null) {
            String query = resolveUserTextForMemory(ctx);
            if (query.isBlank()) {
                return;
            }
            rawContext = prefetchWithTimeout(query);
            prefetchByInvoke.put(ctx, rawContext == null ? "" : rawContext);
        }
        if (rawContext == null || rawContext.isBlank()) {
            return;
        }
        ctx.put(EXTERNAL_MEMORY_PREFETCH_SECTION, buildMemoryContextBlock(rawContext));
    }

    @Override
    public void afterInvoke(CallbackContext ctx) {
        if (!isInitialized || provider == null || isBackgroundRun(ctx)) {
            return;
        }

        String query = resolveUserTextForMemory(ctx);
        String output = extractAssistantOutput(ctx);
        if (query.isBlank() || output.isBlank()) {
            return;
        }

        synchronized (syncLock) {
            if (syncTask != null && !syncTask.isDone()) {
                try {
                    syncTask.get(timeoutMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException timeout) {
                    LOG.warn("[ExternalMemoryRail] previous sync timeout");
                } catch (InterruptedException interrupted) {
                    LOG.warn("[ExternalMemoryRail] previous sync interrupted");
                    return;
                } catch (ExecutionException failure) {
                    LOG.debug("[ExternalMemoryRail] previous sync failed: {}",
                            failure.getCause() == null ? failure.getMessage() : failure.getCause().getMessage());
                }
            }
            syncTask = provider.syncTurn(query, output, Map.of(
                    "user_id", userId,
                    "scope_id", scopeId,
                    "session_id", sessionId
            ));
            syncTask.whenComplete((ignored, error) -> {
                synchronized (syncLock) {
                    if (error == null) {
                        syncConsecutiveFailures = 0;
                    } else {
                        syncConsecutiveFailures += 1;
                    }
                }
            });
        }
    }

    public MemoryProvider getProvider() {
        return provider;
    }

    public String getUserId() {
        return userId;
    }

    public String getScopeId() {
        return scopeId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public int getSyncConsecutiveFailures() {
        return syncConsecutiveFailures;
    }

    public CompletableFuture<Void> getSyncTask() {
        return syncTask;
    }

    public static boolean isBackgroundRun(CallbackContext ctx) {
        Object runKind = ctx.get("run_kind");
        if (runKind == RunKind.HEARTBEAT || runKind == RunKind.CRON) {
            return true;
        }
        String value = Objects.toString(runKind, "").toLowerCase(Locale.ROOT);
        return RunKind.HEARTBEAT.getValue().equals(value) || RunKind.CRON.getValue().equals(value);
    }

    private String prefetchWithTimeout(String query) {
        CompletableFuture<String> future = null;
        try {
            future = provider.prefetch(query, Map.of(
                    "user_id", userId,
                    "scope_id", scopeId
            ));
            long timeoutMillis = timeoutMillis();
            String result = future.get(timeoutMillis, TimeUnit.MILLISECONDS);
            return result == null ? "" : result;
        } catch (TimeoutException timeout) {
            if (future != null) {
                future.cancel(true);
            }
            LOG.warn("[ExternalMemoryRail] prefetch timeout");
            return "";
        } catch (InterruptedException interrupted) {
            LOG.warn("[ExternalMemoryRail] prefetch interrupted");
            return "";
        } catch (ExecutionException | RuntimeException error) {
            Throwable cause = error instanceof ExecutionException execution && execution.getCause() != null
                    ? execution.getCause() : error;
            LOG.error("[ExternalMemoryRail] prefetch failed: {}", cause.getMessage());
            return "";
        }
    }

    public static String resolveUserTextForMemory(CallbackContext ctx) {
        Object query = ctx.get("query");
        if (query instanceof String text && !text.trim().isEmpty()) {
            return text.trim();
        }

        List<?> messages = toList(ctx.get("messages"));
        List<?> reversed = new ArrayList<>(messages);
        Collections.reverse(reversed);
        for (Object message : reversed) {
            if (!"user".equals(messageValue(message, "role"))) {
                continue;
            }
            Object content = rawMessageValue(message, "content");
            if (content instanceof String contentText && !contentText.trim().isEmpty()) {
                return contentText.trim();
            }
            List<String> textParts = new ArrayList<>();
            for (Object part : toList(content)) {
                if ("text".equals(messageValue(part, "type"))) {
                    Object text = rawMessageValue(part, "text");
                    if (text instanceof String partText && !partText.trim().isEmpty()) {
                        textParts.add(partText.trim());
                    }
                }
            }
            if (!textParts.isEmpty()) {
                return String.join(" ", textParts).trim();
            }
        }
        return "";
    }

    public static String extractAssistantOutput(CallbackContext ctx) {
        Object result = ctx.get("result");
        if (result == null) {
            return "";
        }
        if (!(result instanceof Map<?, ?> resultMap)) {
            String text = Objects.toString(result, "");
            return text.trim();
        }

        for (String key : List.of("output", "message", "content", "text", "response")) {
            if (!resultMap.containsKey(key)) {
                continue;
            }
            Object value = resultMap.get(key);
            if (value instanceof String text && !text.trim().isEmpty()) {
                return text.trim();
            }
            if (value instanceof Map<?, ?> nested && nested.get("content") instanceof String content
                    && !content.trim().isEmpty()) {
                return content.trim();
            }
        }
        return "";
    }

    public static String buildMemoryContextBlock(String rawContext) {
        return "<memory-context>\n"
                + "[System note: recalled memory context from long-term memory, NOT new user input.]\n\n"
                + (rawContext == null ? "" : rawContext)
                + "\n</memory-context>";
    }

    private static String defaultId(String value) {
        return value == null || value.isBlank() ? "__default__" : value;
    }

    private static long timeoutMillis() {
        return TimeUnit.SECONDS.toMillis((long) PREFETCH_TIMEOUT);
    }

    private static List<?> toList(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static String messageValue(Object message, String key) {
        Object value = rawMessageValue(message, key);
        return value == null ? null : String.valueOf(value);
    }

    private static Object rawMessageValue(Object message, String key) {
        if (message instanceof Map<?, ?> map) {
            return map.get(key);
        }
        return null;
    }
}

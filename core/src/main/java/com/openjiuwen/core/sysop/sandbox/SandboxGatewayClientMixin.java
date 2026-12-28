/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox;

import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGatewayClient;
import com.openjiuwen.extensions.tracerotel.SemConv;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * Mixin providing gateway client management and invoke/invokeStream for sandbox operations.
 *
 * <p>Mirrors Python's {@code SandboxGatewayClientMixin} in
 * {@code openjiuwen/core/sys_operation/sandbox/sandbox_mixin.py}.</p>
 *
 * <p>Each resolved isolation key owns a gateway client. Session-scoped templates are resolved
 * on every invoke so different conversations that share one {@code SysOperation} reach distinct
 * sandboxes.</p>
 */
public class SandboxGatewayClientMixin {

    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxGatewayClientMixin.class);
    private static final String TEMPLATE_SESSION_PLACEHOLDER = "{session_id}";
    private static final String DEFAULT_SESSION_ID = "default_session";
    private static final String NULL_ISOLATION_CACHE_KEY = "\0null-isolation-key";

    protected SandboxGatewayConfig config;
    protected String isolationKeyTemplate;
    protected String opType;
    private final ConcurrentHashMap<String, SandboxGatewayClient> gatewayClients = new ConcurrentHashMap<>();

    /**
     * Resolve the isolation key template by replacing {@code {session_id}} with the current session id.
     *
     * <p>The current {@link SessionContextHolder} session is preferred so tool-call worker threads
     * keep the request session. Logging context is used only when no session is bound.</p>
     */
    public static String resolveIsolationKeyTemplate(String template) {
        if (template == null) {
            return null;
        }
        if (template.contains(TEMPLATE_SESSION_PLACEHOLDER)) {
            return template.replace(TEMPLATE_SESSION_PLACEHOLDER, resolveCurrentSessionId());
        }
        return template;
    }

    /**
     * Initialize the client context with runtime configuration.
     */
    protected void initClientContext(SandboxRunConfig runConfig, String opType) {
        this.config = runConfig.getConfig();
        this.isolationKeyTemplate = runConfig.getIsolationKeyTemplate();
        this.opType = opType;
    }

    /**
     * Resolve the isolation key template with the current session id.
     */
    protected String getResolvedIsolationKey() {
        return resolveIsolationKeyTemplate(isolationKeyTemplate);
    }

    /**
     * Invoke a provider method through the gateway full-chain routing.
     * Injects sandbox id into OTel Context for observability.
     */
    public CompletableFuture<Object> invoke(String method, Map<String, Object> params) {
        SandboxGatewayClient client = getGatewayClient();
        Context ctx = Context.current();

        try {
            String sandboxId = client.getSandboxId();
            if (sandboxId != null && !sandboxId.isBlank()) {
                ctx = ctx.with(SemConv.CTX_SANDBOX_ID, sandboxId);
            }
        } catch (NullPointerException | CompletionException | CancellationException e) {
            // Gracefully handle sandbox ID retrieval failures (e.g., incomplete config in tests)
            LOGGER.debug("Failed to retrieve sandbox ID for observability context", e);
        }

        Context finalCtx = ctx;
        Span invocationSpan = Span.fromContext(finalCtx);
        try (Scope scope = finalCtx.makeCurrent()) {
            return client.invoke(opType, method, params).exceptionally(error -> {
                recordSandboxErrorMessage(invocationSpan, error);
                Context errorCtx = finalCtx.with(SemConv.CTX_SANDBOX_ERROR_MESSAGE, error.getMessage());
                try (Scope errorScope = errorCtx.makeCurrent()) {
                    // Propagate the exception
                    if (error instanceof CompletionException) {
                        throw (CompletionException) error;
                    }
                    throw new CompletionException("Sandbox invoke failed", error);
                }
            });
        }
    }

    /**
     * Invoke a streaming provider method through the gateway full-chain routing.
     * Injects sandbox id into OTel Context for observability.
     */
    public CompletableFuture<Flow.Publisher<?>> invokeStream(String method, Map<String, Object> params) {
        SandboxGatewayClient client = getGatewayClient();
        Context ctx = Context.current();

        try {
            String sandboxId = client.getSandboxId();
            if (sandboxId != null && !sandboxId.isBlank()) {
                ctx = ctx.with(SemConv.CTX_SANDBOX_ID, sandboxId);
            }
        } catch (NullPointerException | CompletionException | CancellationException e) {
            // Gracefully handle sandbox ID retrieval failures (e.g., incomplete config in tests)
            LOGGER.debug("Failed to retrieve sandbox ID for observability context", e);
        }

        Context finalCtx = ctx;
        Span invocationSpan = Span.fromContext(finalCtx);
        try (Scope scope = finalCtx.makeCurrent()) {
            return client.invokeStream(opType, method, params).exceptionally(error -> {
                recordSandboxErrorMessage(invocationSpan, error);
                Context errorCtx = finalCtx.with(SemConv.CTX_SANDBOX_ERROR_MESSAGE, error.getMessage());
                try (Scope errorScope = errorCtx.makeCurrent()) {
                    // Propagate the exception
                    if (error instanceof CompletionException) {
                        throw (CompletionException) error;
                    }
                    throw new CompletionException("Sandbox invokeStream failed", error);
                }
            });
        }
    }

    private static void recordSandboxErrorMessage(Span span, Throwable error) {
        String errorMessage = error.getMessage();
        if (errorMessage == null || errorMessage.isBlank()) {
            errorMessage = error.getClass().getSimpleName();
        }
        try {
            span.setAttribute(SemConv.OJ_SANDBOX_ERROR_MESSAGE, errorMessage);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException
                | ClassCastException | UnsupportedOperationException e) {
            LOGGER.warn("Failed to record sandbox error message on the active span: {}",
                    e.getClass().getSimpleName());
        }
    }

    protected SandboxGatewayClient createGatewayClient(String isolationKey) {
        return new SandboxGatewayClient(config, isolationKey);
    }

    /**
     * Return the gateway client for the isolation key resolved from the current session.
     */
    protected SandboxGatewayClient getGatewayClient() {
        String isolationKey = getResolvedIsolationKey();
        String cacheKey = isolationKey == null ? NULL_ISOLATION_CACHE_KEY : isolationKey;
        return gatewayClients.computeIfAbsent(cacheKey, ignored -> createGatewayClient(isolationKey));
    }

    private static String resolveCurrentSessionId() {
        String sessionId = SessionContextHolder.resolveSessionId(SessionContextHolder.getCurrentSession());
        if (sessionId != null && !sessionId.isBlank()) {
            return sessionId;
        }
        String loggingSessionId = LoggingUtils.getSessionId();
        if (loggingSessionId == null || loggingSessionId.isBlank()) {
            return DEFAULT_SESSION_ID;
        }
        return loggingSessionId;
    }
}

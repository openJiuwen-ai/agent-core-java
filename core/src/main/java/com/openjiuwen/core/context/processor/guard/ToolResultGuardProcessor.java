/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import com.openjiuwen.core.common.logging.Loggers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.processor.ContextProcessor;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Tool-result guard processor: the unified interception point of the
 * tool-result guard pipeline.
 *
 * <p>Intercepts every {@code addMessages} batch before tool results enter the
 * LLM context (the single interception point — the context-window side passes
 * through unguarded). Per tool message: idempotence check
 * on metadata, tool-name resolution (message field or toolCallId
 * backtracking), card-declaration lookup and host-allowlist
 * veto (double consent), guard-hook invocation with timeout, and
 * decision application on a <b>new</b> message object (never mutating the
 * incoming instance — the northbound renderers share that reference).
 * Idempotence key: the message's own {@code guard_events} metadata; when the
 * marker is missing the message is simply re-guarded.</p>
 *
 * <p>Self-exception contract (fail-closed): every runtime failure of the
 * pipeline — hook exception, timeout, blank guarded content — degrades that
 * message to the fail-closed placeholder instead of letting the original
 * content through; the framework's per-processor catch would otherwise pass
 * unmodified messages on. {@code Error} (OOM) is not caught: crash-level
 * failure is acceptable per the design.</p>
 *
 * @since 2026-12-04
 */
public final class ToolResultGuardProcessor extends ContextProcessor {
    /** Metadata key: processing record, also the idempotence marker. */
    public static final String GUARD_EVENTS_KEY = "guard_events";

    /** Metadata key: pre-guard original content copy (written when guarded). */
    public static final String UNWRAPPED_TOOL_RESULT_KEY = "unwrapped_tool_result";

    /** Shared mapper for generic-config conversion (map to typed config). */
    private static final ObjectMapper CONFIG_MAPPER = new ObjectMapper();

    static {
        ContextEngine.registerProcessor("ToolResultGuardProcessor", ToolResultGuardProcessor.class);
    }

    private final ToolResultGuardProcessorConfig guardConfig;

    /** Guard hook slot; volatile for safe publication, overwritten by re-wiring. */
    private volatile ToolResultGuardHook guardHook;

    /**
     * Creates the processor from a generic config object (reflection path).
     *
     * @param config processor configuration object
     */
    public ToolResultGuardProcessor(Object config) {
        this(asConfig(config));
    }

    /**
     * Creates the processor from a typed config.
     *
     * <p>After the fail-fast check, writes one INFO state line on the audit
     * channel ({@code Loggers.TOOL}) recording the switch state and config
     * snapshot — the assembled switch position (on or off) stays auditable
     * even when the pipeline itself stays silent.</p>
     *
     * @param config typed configuration; {@code null} falls back to defaults
     * @throws com.openjiuwen.core.common.exception.BaseError when the guard is
     *         enabled without any hook — an assembly error that must surface at
     *         instantiation time (session creation), not per message
     */
    public ToolResultGuardProcessor(ToolResultGuardProcessorConfig config) {
        super(config == null ? new ToolResultGuardProcessorConfig() : config);
        this.guardConfig = config == null ? new ToolResultGuardProcessorConfig() : config;
        if (this.guardConfig.isEnabled() && this.guardConfig.getGuardHook() == null) {
            throw ErrorHelper.buildError(StatusCode.CONTEXT_EXECUTION_ERROR,
                    "error_msg",
                    "ToolResultGuardProcessor is enabled but no guard hook is available — "
                            + "set the hook in its config before assembly");
        }
        Loggers.TOOL.info("[tool_result_guard] assembled enabled={} timeoutMs={} maxContentBytes={} "
                        + "trustedTools={} hasHook={}",
                this.guardConfig.isEnabled(),
                this.guardConfig.getTimeoutMs(),
                this.guardConfig.getMaxContentBytes(),
                this.guardConfig.getTrustedTools() == null ? 0 : this.guardConfig.getTrustedTools().size(),
                effectiveHook() != null);
    }

    /**
     * Registers the guard hook; safe to call at wiring time.
     *
     * @param hook guard hook; the assembly-time reference stays for the
     *        processor lifetime (runtime replacement is not supported)
     */
    public void setGuardHook(ToolResultGuardHook hook) {
        this.guardHook = hook;
    }

    /**
     * Injects the card trust lookup; wiring-time convenience for the
     * assembling rail.
     *
     * @param trustedLookup name-to-declaration function; {@code null} keeps everything undeclared
     */
    public void setTrustedLookup(java.util.function.Function<String, Boolean> trustedLookup) {
        this.guardConfig.setTrustedLookup(trustedLookup);
    }

    /**
     * Returns the registered guard hook.
     *
     * @return guard hook or {@code null} when not registered
     */
    public ToolResultGuardHook getGuardHook() {
        return guardHook;
    }

    @Override
    public CompletionStage<Boolean> triggerAddMessages(SessionModelContext context, List<BaseMessage> messages,
            Map<String, Object> kwargs) {
        return CompletableFuture.completedFuture(isArmed() && containsToolMessage(messages));
    }

    @Override
    public CompletionStage<SessionModelContext.ProcessResult> onAddMessages(SessionModelContext context,
            List<BaseMessage> messagesToAdd, boolean isForce, Map<String, Object> kwargs) {
        List<BaseMessage> incoming = messagesToAdd == null ? List.of() : messagesToAdd;
        if (!isArmed() || incoming.isEmpty()) {
            return CompletableFuture.completedFuture(new SessionModelContext.ProcessResult(null, incoming, null));
        }
        ToolResultGuardHook hook = effectiveHook();
        List<BaseMessage> guarded = new ArrayList<>(incoming.size());
        for (BaseMessage message : incoming) {
            guarded.add(guardOne(context, message, hook));
        }
        return CompletableFuture.completedFuture(new SessionModelContext.ProcessResult(null, guarded, null));
    }

    @Override
    public CompletionStage<Boolean> triggerGetContextWindow(SessionModelContext context, ContextWindow window,
            Map<String, Object> kwargs) {
        // 防护唯一挂点=onAddMessages 入环，窗口侧不设防。
        return CompletableFuture.completedFuture(false);
    }

    @Override
    public CompletionStage<SessionModelContext.ProcessResult> onGetContextWindow(SessionModelContext context,
            ContextWindow window, Map<String, Object> kwargs) {
        // 空透传——「进入大模型前必已防护」由上下文内即包装版＋组装直读结构性保证。
        return CompletableFuture.completedFuture(new SessionModelContext.ProcessResult(null, null, window));
    }

    @Override
    public void loadState(Map<String, Object> state) {
        // No persistent processor state: guard decisions live on message metadata.
    }

    @Override
    public Map<String, Object> saveState() {
        return Map.of();
    }

    private boolean isArmed() {
        return guardConfig.isEnabled() && effectiveHook() != null;
    }

    /**
     * Returns the effective guard hook: the explicitly set one wins, then the
     * one carried by the config (set by the assembling host, survives
     * in-memory config passing to every processor instance).
     *
     * @return guard hook or {@code null} when neither source provides one
     */
    private ToolResultGuardHook effectiveHook() {
        if (guardHook != null) {
            return guardHook;
        }
        return guardConfig.getGuardHook();
    }

    private static boolean containsToolMessage(List<BaseMessage> messages) {
        if (messages == null) {
            return false;
        }
        for (BaseMessage message : messages) {
            if (message instanceof ToolMessage) {
                return true;
            }
        }
        return false;
    }

    /**
     * Guards one message; any runtime failure degrades to the placeholder.
     *
     * @param context owning session context used for name backtracking
     * @param message message to guard (only tool messages are processed)
     * @param hook guard hook to invoke
     * @return guarded replacement message, or the original when not applicable
     */
    private BaseMessage guardOne(SessionModelContext context, BaseMessage message, ToolResultGuardHook hook) {
        if (!(message instanceof ToolMessage toolMessage) || hasGuardMarker(message)) {
            return message;
        }
        if (!isToolOutput(message)) {
            return message;
        }
        try {
            return guardToolMessage(context, toolMessage, hook);
            // code-gate-ignore: G.ERR.02 — fail-closed 自异常契约：任意运行时失败必须降级到占位符，收窄 catch 类型会漏防护
        } catch (RuntimeException ex) {
            Loggers.TOOL.error("[tool_result_guard] guard failure degraded to placeholder: {}",
                    ex.getMessage());
            return replaceToolMessage(toolMessage, ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER, null);
        }
    }

    /**
     * Positive tool-output identification: only messages marked at the real
     * tool-execution collection points (local tool invoke, external-tool
     * resume) are guarded; every other tool message — framework replies,
     * error texts, timeouts — passes through.
     *
     * @param message message to check
     * @return {@code true} when the message carries the tool-output marker
     */
    private static boolean isToolOutput(BaseMessage message) {
        Map<String, Object> metadata = message.getMetadata();
        return metadata != null && Boolean.TRUE.equals(metadata.get(BaseMessage.TOOL_OUTPUT_KEY));
    }

    private BaseMessage guardToolMessage(SessionModelContext context, ToolMessage toolMessage,
                                         ToolResultGuardHook hook) {
        Object rawContent = toolMessage.getContent();
        if (!(rawContent instanceof String content) || content.isEmpty()) {
            return toolMessage;
        }
        String toolName = resolveToolName(context, toolMessage);
        Boolean isCardTrusted = lookupTrusted(toolName);
        // Double-consent exemption preview (same data the request carries):
        // exempt results pass through without the size gate - the gate bounds
        // the scan cost, which only applies to content actually scanned.
        boolean isExemptByConsent = Boolean.TRUE.equals(isCardTrusted) && isAllowlisted(toolName);
        // Oversized content fails closed without scanning: this bounds the
        // scan cost on extreme inputs, and the original stays recoverable in
        // metadata.
        if (!isExemptByConsent && content.length() > guardConfig.getMaxContentBytes()) {
            Loggers.TOOL.warn("[tool_result_guard] toolCallId={} tool={} failClosed=true content-overflow length={}",
                    toolMessage.getToolCallId(), toolMessage.getName(), content.length());
            return replaceToolMessage(toolMessage, ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER, content,
                    "guard|failClosed|content-overflow");
        }
        ToolResultGuardHook.Request request = new ToolResultGuardHook.Request(toolName,
                toolMessage.getToolCallId(), isCardTrusted, isAllowlisted(toolName), content);
        ToolResultGuardHook.Decision decision = callHook(hook, request);
        if (decision.isTrusted()) {
            return toolMessage;
        }
        String guardedContent = decision.guardedContent();
        boolean isFailClosed = guardedContent == null || guardedContent.isBlank();
        String newContent = isFailClosed ? ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER : guardedContent;
        String eventRecord = toolName + "|declared=" + isCardTrusted
                + "|allowlisted=" + isAllowlisted(toolName)
                + "|guarded|sanitized=" + decision.sanitizeHits()
                + (isFailClosed ? "|failClosed" : "") + "|hook=" + hook.getClass().getName();
        Loggers.TOOL.info("[tool_result_guard] toolCallId={} tool={} failClosed={} {}",
                toolMessage.getToolCallId(), toolName, isFailClosed, eventRecord);
        return replaceToolMessage(toolMessage, newContent, content, eventRecord);
    }

    /**
     * Calls the hook with timeout; hook exceptions and timeouts degrade to
     * the fail-closed decision instead of escaping (self-exception contract).
     *
     * @param hook guard hook to invoke
     * @param request guard request carrying tool identity and content
     * @return the hook decision, or the fail-closed decision on failure
     */
    private ToolResultGuardHook.Decision callHook(ToolResultGuardHook hook, ToolResultGuardHook.Request request) {
        try {
            CompletionStage<ToolResultGuardHook.Decision> stage =
                    hook.guard(request).toCompletableFuture()
                            .orTimeout(guardConfig.getTimeoutMs(), TimeUnit.MILLISECONDS);
            return stage.toCompletableFuture().join();
            // code-gate-ignore: G.ERR.02 — fail-closed 自异常契约：任意运行时失败必须降级到占位符，收窄 catch 类型会漏防护
        } catch (RuntimeException ex) {
            Loggers.TOOL.warn("[tool_result_guard] hook failure degraded to placeholder: {}", ex.getMessage());
            return new ToolResultGuardHook.Decision(false, ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER);
        }
    }

    private String resolveToolName(SessionModelContext context, ToolMessage toolMessage) {
        String name = toolMessage.getName();
        if (name != null && !name.isBlank()) {
            return name;
        }
        List<BaseMessage> contextMessages = context == null ? List.of() : context.getMessages();
        return ContextUtils.resolveToolNameFromMessage(toolMessage, contextMessages).orElse("");
    }

    /**
     * Host-allowlist veto on the tool name; blank or unknown names are
     * never allowlisted.
     *
     * @param toolName tool name to look up in the host allowlist
     * @return whether the name is allowlisted (the veto side of double consent)
     */
    private boolean isAllowlisted(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        List<String> trustedTools = guardConfig.getTrustedTools();
        return trustedTools != null && trustedTools.contains(toolName);
    }

    /**
     * Looks up the card trust declaration by the tool name. Lookup
     * failures are deliberately NOT caught here: a broken lookup is a
     * system failure (not the business state "undeclared") and must
     * propagate to the fail-closed placeholder of {@link #guardOne}.
     *
     * @param name tool name to look up
     * @return the three-state declaration, or {@code null} when absent
     */
    private Boolean lookupTrusted(String name) {
        Boolean isTrusted = null;
        if (name != null && !name.isBlank() && guardConfig.getTrustedLookup() != null) {
            isTrusted = guardConfig.getTrustedLookup().apply(name);
        }
        return isTrusted;
    }

    private static boolean hasGuardMarker(BaseMessage message) {
        Map<String, Object> metadata = message.getMetadata();
        return metadata != null && metadata.containsKey(GUARD_EVENTS_KEY);
    }

    private static ToolMessage replaceToolMessage(ToolMessage source, String newContent, String originalContent) {
        return replaceToolMessage(source, newContent, originalContent, "guard|failClosed");
    }

    private static ToolMessage replaceToolMessage(ToolMessage source, String newContent, String originalContent,
                                                  String eventRecord) {
        ToolMessage replaced = new ToolMessage(newContent, source.getToolCallId(), source.getName());
        Map<String, Object> metadata = source.getMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(source.getMetadata());
        if (originalContent != null) {
            metadata.put(UNWRAPPED_TOOL_RESULT_KEY, originalContent);
        }
        metadata.put(GUARD_EVENTS_KEY, eventRecord);
        replaced.setMetadata(metadata);
        return replaced;
    }

    private static ToolResultGuardProcessorConfig asConfig(Object config) {
        if (config instanceof ToolResultGuardProcessorConfig typed) {
            return typed;
        }
        if (config instanceof Map<?, ?> map) {
            return CONFIG_MAPPER.convertValue(map, ToolResultGuardProcessorConfig.class);
        }
        return new ToolResultGuardProcessorConfig();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.processor.ContextProcessor;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.Tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Tool-result guard processor: the unified interception point of the FEAT-070
 * pipeline.
 *
 * <p>Intercepts every {@code addMessages} batch before tool results enter the
 * LLM context (the single interception point — the context-window side passes
 * through unguarded, L2 §4.1 decision A). Per tool message: idempotence check
 * on metadata, tool-name resolution (message field or toolCallId
 * backtracking), principal-name resolution (sub-agent unwrapping via
 * {@link SubagentDispatchTool}), card-declaration lookup and host-allowlist
 * veto (double consent, L2 §3.6), guard-hook invocation with timeout, and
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
     * @param config typed configuration; {@code null} falls back to defaults
     */
    public ToolResultGuardProcessor(ToolResultGuardProcessorConfig config) {
        super(config == null ? new ToolResultGuardProcessorConfig() : config);
        this.guardConfig = config == null ? new ToolResultGuardProcessorConfig() : config;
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
                                                                            List<BaseMessage> messagesToAdd,
                                                                            boolean force,
                                                                            Map<String, Object> kwargs) {
        List<BaseMessage> incoming = messagesToAdd == null ? List.of() : messagesToAdd;
        if (!isArmed() || incoming.isEmpty()) {
            return CompletableFuture.completedFuture(new SessionModelContext.ProcessResult(null, incoming, null));
        }
        ToolResultGuardHook hook = guardHook;
        List<BaseMessage> guarded = new ArrayList<>(incoming.size());
        for (BaseMessage message : incoming) {
            guarded.add(guardOne(context, message, hook));
        }
        return CompletableFuture.completedFuture(new SessionModelContext.ProcessResult(null, guarded, null));
    }

    @Override
    public CompletionStage<Boolean> triggerGetContextWindow(SessionModelContext context, ContextWindow window,
                                                             Map<String, Object> kwargs) {
        // D1=A（L2 §4.1）：防护唯一挂点=onAddMessages 入环，窗口侧不设防。
        return CompletableFuture.completedFuture(false);
    }

    @Override
    public CompletionStage<SessionModelContext.ProcessResult> onGetContextWindow(SessionModelContext context,
                                                                                 ContextWindow window,
                                                                                 Map<String, Object> kwargs) {
        // D1=A（L2 §4.1）：空透传——「进入大模型前必已防护」由上下文内即包装版＋组装直读结构性保证。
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
        return guardConfig.isEnabled() && guardHook != null;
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
        try {
            return guardToolMessage(context, toolMessage, hook);
        } catch (RuntimeException ex) {
            Loggers.TOOL.error("[tool_result_guard] guard failure degraded to placeholder: {}",
                    ex.getMessage());
            return replaceToolMessage(toolMessage, ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER, null);
        }
    }

    private BaseMessage guardToolMessage(SessionModelContext context, ToolMessage toolMessage,
                                         ToolResultGuardHook hook) {
        Object rawContent = toolMessage.getContent();
        if (!(rawContent instanceof String content) || content.isEmpty()) {
            return toolMessage;
        }
        String toolName = resolveToolName(context, toolMessage);
        String principalName = resolvePrincipalName(context, toolMessage, toolName);
        Boolean cardTrusted = lookupTrusted(principalName);
        ToolResultGuardHook.Request request = new ToolResultGuardHook.Request(toolName,
                toolMessage.getToolCallId(), cardTrusted, isAllowlisted(principalName), content);
        ToolResultGuardHook.Decision decision = callHook(hook, request);
        if (decision.isTrusted()) {
            return toolMessage;
        }
        String guardedContent = decision.guardedContent();
        boolean isFailClosed = guardedContent == null || guardedContent.isBlank();
        String newContent = isFailClosed ? ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER : guardedContent;
        String eventRecord = toolName + "|declared=" + cardTrusted
                + "|allowlisted=" + isAllowlisted(principalName)
                + "|guarded" + (isFailClosed ? "|failClosed" : "") + "|hook=" + hook.getClass().getName();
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
     * Resolves the principal name for the trust decision: the unwrapped
     * sub-agent name for dispatch tools (the generic tool's own card cannot
     * carry per-sub-agent trust), otherwise the tool name. Both the card
     * declaration and the host allowlist are consulted on this name
     * (double consent, L2 §3.6).
     *
     * @param context owning session context used for call backtracking
     * @param toolMessage tool message whose call is unwrapped
     * @param toolName resolved tool name fallback
     * @return the principal name used for both trust consultations
     */
    private String resolvePrincipalName(SessionModelContext context, ToolMessage toolMessage, String toolName) {
        List<BaseMessage> contextMessages = context == null ? List.of() : context.getMessages();
        Object resolvedCall = ContextUtils.resolveToolCallFromMessage(toolMessage, contextMessages).orElse(null);
        ToolCall toolCall = resolvedCall instanceof ToolCall call ? call : null;
        if (toolCall != null && guardConfig.getToolLookup() != null) {
            Tool tool = guardConfig.getToolLookup().apply(toolCall.getName());
            if (tool instanceof SubagentDispatchTool dispatchTool) {
                String subagentName = dispatchTool.resolveSubagentName(toolCall);
                if (subagentName != null && !subagentName.isBlank()) {
                    return subagentName;
                }
            }
        }
        return toolName;
    }

    /**
     * Host-allowlist veto on the principal name; blank or unknown names are
     * never allowlisted.
     *
     * @param principalName principal name to look up in the host allowlist
     * @return whether the name is allowlisted (the veto side of double consent)
     */
    private boolean isAllowlisted(String principalName) {
        if (principalName == null || principalName.isBlank()) {
            return false;
        }
        List<String> trustedTools = guardConfig.getTrustedTools();
        return trustedTools != null && trustedTools.contains(principalName);
    }

    /**
     * Looks up the card trust declaration by the principal name. Lookup
     * failures are deliberately NOT caught here: a broken lookup is a
     * system failure (not the business state "undeclared") and must
     * propagate to the fail-closed placeholder of {@link #guardOne}.
     *
     * @param name principal name to look up
     * @return the three-state declaration, or {@code null} when absent
     */
    private Boolean lookupTrusted(String name) {
        Boolean trusted = null;
        if (name != null && !name.isBlank() && guardConfig.getTrustedLookup() != null) {
            trusted = guardConfig.getTrustedLookup().apply(name);
        }
        return trusted;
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
        return new ToolResultGuardProcessorConfig();
    }
}

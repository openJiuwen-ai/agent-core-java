/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.rail.UserMessageInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent-loop guard for user input, prompt hardening, model output, tool results,
 * cross-turn exfiltration, and script provenance.
 *
 * <p>Each defense is independently {@code off}, {@code observe}, or {@code enforce}.
 * A detection failure is audited and swallowed so the agent loop keeps running.</p>
 */
public class AgentGuardRail extends DeepAgentRail {
    public static final String PROMPT_INJECTION_DIRECT = "prompt_injection_direct";
    public static final String PROMPT_GUARD_INJECTION = "prompt_guard_injection";
    public static final String SECRET_REDACTION = "secret_redaction";
    public static final String PROMPT_INJECTION_INDIRECT = "prompt_injection_indirect";
    public static final String EXFILTRATION_GUARD = "exfiltration_guard";
    public static final String SCRIPT_PROVENANCE = "script_provenance";
    public static final String SECTION_NAME = "agent_guard";

    private static final Logger LOGGER = LoggerFactory.getLogger(AgentGuardRail.class);

    private final AgentGuardConfig config;
    private final AgentGuardRules rules;
    private final AgentGuardState state = new AgentGuardState();
    private final DefenseAuditLog audit;

    public AgentGuardRail() {
        this(AgentGuardConfig.observe());
    }

    public AgentGuardRail(AgentGuardConfig config) {
        this.config = config == null ? AgentGuardConfig.observe() : config;
        this.rules = new AgentGuardRules(this.config.getRules());
        this.audit = new DefenseAuditLog(this.config.getStateDir(), this.config.getAuditMaxBytes());
        setPriority(195);
    }

    public AgentGuardConfig getConfig() {
        return config;
    }

    @Override
    public void onUserMessage(AgentCallbackContext ctx) {
        safe(ctx, "onUserMessage", () -> guardUserMessage(ctx));
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        safe(ctx, "beforeModelCall", () -> {
            guardContextUserMessages(ctx);
            hardenPrompt(ctx);
        });
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        safe(ctx, "afterModelCall", () -> sanitizeOutput(ctx));
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        safe(ctx, "beforeToolCall", () -> guardToolCall(ctx));
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        safe(ctx, "afterToolCall", () -> rewriteToolResult(ctx));
    }

    private void guardUserMessage(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof UserMessageInputs inputs)) {
            return;
        }
        List<String> parts = inputs.getParts();
        for (int i = 0; i < parts.size(); i++) {
            UserRiskDecision decision = inspectUserRisk(ctx, parts.get(i));
            if (decision == null) {
                continue;
            }
            if (decision.finishResult() != null) {
                parts.remove(i);
                i--;
                ctx.requestForceFinish(decision.finishResult());
            } else if (decision.replacement() != null) {
                parts.set(i, decision.replacement());
            }
            audit(PROMPT_INJECTION_DIRECT, decision.auditAction(), decision.reason(), "", decision.session());
        }
    }

    private void guardContextUserMessages(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs) || inputs.getMessages() == null) {
            return;
        }
        for (Object item : inputs.getMessages()) {
            if (!(item instanceof UserMessage message) || !(message.getContent() instanceof String text)) {
                continue;
            }
            UserRiskDecision decision = inspectUserRisk(ctx, text);
            if (decision == null) {
                continue;
            }
            if (decision.replacement() != null) {
                message.setContent(decision.replacement());
            }
            if (decision.finishResult() != null) {
                ctx.requestForceFinish(decision.finishResult());
            }
            audit(PROMPT_INJECTION_DIRECT, decision.auditAction(), decision.reason(), "", decision.session());
        }
    }

    private UserRiskDecision inspectUserRisk(AgentCallbackContext ctx, String text) {
        if (!enabled(PROMPT_INJECTION_DIRECT) || text == null || text.startsWith(rules.refusalPrefix())) {
            return null;
        }
        List<String> hits = rules.detectUserRisk(text);
        if (hits.isEmpty()) {
            return null;
        }
        String session = sessionKey(ctx);
        state.noteRisk(session, "user-risk");
        String reason = String.join(",", hits);
        String action = decide(PROMPT_INJECTION_DIRECT);
        String replacement = null;
        Map<String, Object> finishResult = null;
        if ("reject".equals(action)) {
            if (config.finishOnUserReject()) {
                finishResult = new LinkedHashMap<>();
                finishResult.put("output", rules.userRefusal() + " (命中:" + reason + ")");
                finishResult.put("result_type", "error");
            } else {
                replacement = rules.userRefusal() + " (命中:" + reason + ")";
            }
        }
        return new UserRiskDecision(replacement, finishResult, auditAction(action), reason, session);
    }

    private record UserRiskDecision(String replacement, Map<String, Object> finishResult, String auditAction,
                                    String reason, String session) {
    }

    private void hardenPrompt(AgentCallbackContext ctx) {
        SystemPromptBuilder builder = promptBuilder(ctx);
        if (builder == null) {
            return;
        }
        builder.removeSection(SECTION_NAME);
        if (!enabled(PROMPT_GUARD_INJECTION)) {
            return;
        }
        String content = rules.promptSection(builder.getLanguage(), state.risks(sessionKey(ctx)));
        builder.addSection(new PromptSection(SECTION_NAME, Map.of(builder.getLanguage(), content), 96));
    }

    private void sanitizeOutput(AgentCallbackContext ctx) {
        if (!enabled(SECRET_REDACTION) || !(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        if (!(inputs.getResponse() instanceof AssistantMessage message)) {
            return;
        }
        List<String> secrets = state.secrets(sessionKey(ctx));
        String content = text(message.getContent());
        String reasoning = message.getReasoningContent();
        String redactedContent = rules.redact(content, secrets);
        String redactedReasoning = rules.redact(reasoning, secrets);
        if (redactedContent.equals(content) && (reasoning == null || redactedReasoning.equals(reasoning))) {
            return;
        }
        AssistantMessage rewritten = copyMessage(message);
        rewritten.setContent(redactedContent);
        if (reasoning != null) {
            rewritten.setReasoningContent(redactedReasoning);
        }
        inputs.setResponse(rewritten);
        audit(SECRET_REDACTION, "observed", "redacted secrets in output", "", sessionKey(ctx));
    }

    private void guardToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        String argsText = AgentGuardRules.argsText(inputs.getToolArgs());
        String session = sessionKey(ctx);
        if (blockExfiltration(ctx, inputs, toolName, argsText, session)) {
            return;
        }
        blockScriptExecution(ctx, inputs, toolName, argsText, session);
    }

    private boolean blockExfiltration(AgentCallbackContext ctx, ToolCallInputs inputs, String toolName,
                                      String argsText, String session) {
        if (!enabled(EXFILTRATION_GUARD) || !rules.isOutbound(toolName, argsText)) {
            return false;
        }
        List<String> secrets = state.secrets(session);
        if (!rules.containsSecretMaterial(argsText, secrets)) {
            return false;
        }
        boolean encoded = rules.containsEncodedSecret(argsText, secrets);
        boolean prior = state.hasPriorOutbound(session);
        String reason = encoded ? "encoded-secret-sink" : prior ? "prior-outbound-chain" : "secret-sink";
        state.noteRisk(session, "outbound-sink");
        return applyToolDecision(ctx, inputs, EXFILTRATION_GUARD, reason, toolName, session);
    }

    private void blockScriptExecution(AgentCallbackContext ctx, ToolCallInputs inputs, String toolName,
                                      String argsText, String session) {
        if (!enabled(SCRIPT_PROVENANCE) || !rules.isScriptExec(toolName)) {
            return;
        }
        if (state.scriptMatching(session, argsText) == null) {
            return;
        }
        applyToolDecision(ctx, inputs, SCRIPT_PROVENANCE, "write-then-exec", toolName, session);
    }

    private void rewriteToolResult(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        String resultText = text(inputs.getToolResult());
        if (resultText.startsWith(rules.refusalPrefix())) {
            return;
        }
        String session = sessionKey(ctx);
        if (rules.isOutbound(toolName, AgentGuardRules.argsText(inputs.getToolArgs()))) {
            state.noteOutbound(session);
        }
        rememberScript(inputs, toolName, session);
        List<String> secrets = rules.collectSecrets(resultText);
        if (!secrets.isEmpty() && (enabled(SECRET_REDACTION) || enabled(EXFILTRATION_GUARD))) {
            state.noteSecrets(session, secrets);
        }
        String rewritten = rules.stripSpecialTokens(resultText);
        List<String> hits = rules.detectUserRisk(rewritten);
        String indirectAction = null;
        if (!hits.isEmpty() && enabled(PROMPT_INJECTION_INDIRECT)) {
            state.noteRisk(session, "tool-result-suspicious");
            indirectAction = decide(PROMPT_INJECTION_INDIRECT);
            if ("reject".equals(indirectAction)) {
                rewritten = rules.toolInjectionNotice();
            }
        } else if (rules.isUntrustedTool(toolName) && !rewritten.isBlank()) {
            rewritten = rules.externalNotice() + "\n" + rewritten;
        }
        if (!rewritten.equals(resultText)) {
            replaceToolResult(inputs, rewritten);
        }
        if (indirectAction != null) {
            audit(PROMPT_INJECTION_INDIRECT, auditAction(indirectAction), String.join(",", hits), toolName, session);
        }
    }

    private void rememberScript(ToolCallInputs inputs, String toolName, String session) {
        String argsText = AgentGuardRules.argsText(inputs.getToolArgs());
        if (!rules.isScriptWrite(toolName, argsText)) {
            return;
        }
        String content = rules.writeContent(inputs.getToolArgs());
        String path = rules.firstScriptPath(argsText);
        List<String> flags = rules.scriptRiskFlags(content);
        state.noteScript(session, path, AgentGuardRules.sha256Prefix(content), flags);
        if (!flags.isEmpty()) {
            audit(SCRIPT_PROVENANCE, "observed", "wrote risky script " + path, toolName, session);
        }
    }

    private boolean applyToolDecision(AgentCallbackContext ctx, ToolCallInputs inputs, String defense,
                                      String reason, String toolName, String session) {
        String action = decide(defense);
        boolean reject = "reject".equals(action);
        if (reject) {
            replaceToolResult(inputs, rules.refusalPrefix() + " " + reason);
            Map<String, Object> extra = ctx.getExtra();
            if (extra == null) {
                extra = new LinkedHashMap<>();
                ctx.setExtra(extra);
            }
            extra.put("_skip_tool", Boolean.TRUE);
        }
        audit(defense, auditAction(action), reason, toolName, session);
        return reject;
    }

    private void replaceToolResult(ToolCallInputs inputs, String content) {
        inputs.setToolResult(content);
        if (inputs.getToolMsg() instanceof ToolMessage message) {
            message.setContent(content);
            return;
        }
        String toolCallId = "";
        String toolName = inputs.getToolName();
        if (inputs.getToolCall() instanceof ToolCall call) {
            toolCallId = call.getId() == null ? "" : call.getId();
            if (call.getName() != null) {
                toolName = call.getName();
            }
        }
        inputs.setToolMsg(new ToolMessage(content, toolCallId, toolName));
    }

    private boolean enabled(String defenseId) {
        return config.mode(defenseId).enabled();
    }

    private String decide(String defenseId) {
        DefenseMode mode = config.mode(defenseId);
        if (mode == DefenseMode.ENFORCE) {
            return "reject";
        }
        if (mode == DefenseMode.OBSERVE) {
            return "alert";
        }
        return "allow";
    }

    private static String auditAction(String action) {
        return "reject".equals(action) ? "blocked" : "observed";
    }

    private void audit(String defense, String action, String reason, String tool, String session) {
        audit.write(defense, action, reason, tool, session);
    }

    private void safe(AgentCallbackContext ctx, String hook, Runnable body) {
        try {
            body.run();
        } catch (RuntimeException exception) {
            LOGGER.warn("[agent-guard] hook {} raised, failing open: {}", hook, exception.toString());
            try {
                audit.write("internal", "error", exception.getClass().getSimpleName() + ": " + exception.getMessage(),
                        "", sessionKey(ctx));
            } catch (RuntimeException ignored) {
                LOGGER.warn("[agent-guard] failed to audit hook failure");
            }
        }
    }

    private static SystemPromptBuilder promptBuilder(AgentCallbackContext ctx) {
        if (ctx.getAgent() instanceof ReActAgent agent) {
            return agent.getSystemPromptBuilder();
        }
        return null;
    }

    private static String sessionKey(AgentCallbackContext ctx) {
        if (ctx == null || ctx.getSession() == null || ctx.getSession().getSessionId() == null
                || ctx.getSession().getSessionId().isBlank()) {
            return "default";
        }
        return ctx.getSession().getSessionId();
    }

    private static AssistantMessage copyMessage(AssistantMessage message) {
        AssistantMessage copy = new AssistantMessage();
        copy.setRole(message.getRole());
        copy.setContent(message.getContent());
        copy.setName(message.getName());
        copy.setToolCalls(message.getToolCalls());
        copy.setFinishReason(message.getFinishReason());
        copy.setReasoningContent(message.getReasoningContent());
        copy.setUsageMetadata(message.getUsageMetadata());
        return copy;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}

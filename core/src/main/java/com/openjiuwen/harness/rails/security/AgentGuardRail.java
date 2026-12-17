/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.workspace.Workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Agent guard rail: five independent defenses mounted on the agent call chain.
 *
 * <p>The rail constrains risky interaction between the model and tools without
 * changing business capability, and records every decision for tracing:</p>
 *
 * <table border="1">
 *   <caption>Defenses</caption>
 *   <tr><th>Defense</th><th>Trigger</th></tr>
 *   <tr><td>{@code prompt_injection_direct}</td><td>before the user message enters the conversation</td></tr>
 *   <tr><td>{@code script_provenance}</td><td>records after a write tool, blocks before an execution tool</td></tr>
 *   <tr><td>{@code exfiltration_guard}</td><td>before a tool call</td></tr>
 *   <tr><td>{@code secret_redaction}</td><td>after a model call</td></tr>
 *   <tr><td>{@code prompt_guard_injection}</td><td>before every model call</td></tr>
 * </table>
 *
 * <p>Three principles: every decision comes from code and regular expressions rather
 * than model cooperation; each defense is independently {@code off}, {@code observe} or
 * {@code enforce}; and a defense that throws records an {@code internal} audit and lets
 * the flow continue.</p>
 *
 * <p>The rail is not registered automatically. The host creates it and adds it to the
 * rails list; the default priority is 195, and a higher priority runs first on the same
 * event.</p>
 *
 * <pre>{@code
 * DeepAgentConfig config = DeepAgentConfig.builder()
 *         .systemPrompt("AI助手")
 *         .language("cn")
 *         .rails(List.of(new AgentGuardRail(Path.of("src/main/resources/agent-guard.yaml"))))
 *         .build();
 * }</pre>
 *
 * @since 0.1.19
 */
public class AgentGuardRail extends DeepAgentRail {

    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String KEY_QUERY = "query";
    private static final String KEY_MESSAGES = "messages";
    private static final String KEY_RESPONSE = "response";
    private static final String KEY_TOOL_NAME = "tool_name";
    private static final String KEY_TOOL_ARGS = "tool_args";
    private static final String KEY_TOOL_RESULT = "tool_result";
    private static final String KEY_TOOL_MSG = "tool_msg";
    private static final String KEY_TOOL_CALL = "tool_call";
    private static final String KEY_TOOL_CALL_ID = "tool_call_id";
    private static final String KEY_SESSION = "session";
    private static final String KEY_FORCE_FINISH = "force_finish";
    private static final String KEY_FORCE_FINISH_RESULT = "force_finish_result";
    private static final String KEY_SKIP_TOOL = "_skip_tool";

    private static final String EXTRA_USER_SCAN_DONE = "_agent_guard_user_scan_done";
    private static final String EXTRA_ALERTS = "agent_guard_alerts";

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";

    private static final String LANGUAGE_EN = "en";
    private static final String LANGUAGE_CN = "cn";

    private static final String RESULT_TYPE_ERROR = "error";

    private static final String PART_TEXT_KEY = "text";

    private final AgentGuardConfig config;
    private final AgentGuardEngine engine;
    private final AgentGuardSecrets secrets;
    private final AgentGuardState state = new AgentGuardState();

    private SystemPromptBuilder systemPromptBuilder;
    private PromptSection ownedSection;

    /**
     * Creates the rail with built-in defaults.
     *
     * @since 0.1.19
     */
    public AgentGuardRail() {
        this(AgentGuardConfig.defaults());
    }

    /**
     * Creates the rail with the given configuration.
     *
     * @param config guard configuration, {@code null} keeps the built-in defaults
     * @since 0.1.19
     */
    public AgentGuardRail(AgentGuardConfig config) {
        this.config = config == null ? AgentGuardConfig.defaults() : config;
        this.engine = AgentGuardEngine.from(this.config);
        this.secrets = AgentGuardSecrets.from(this.config);
        setPriority(AgentGuardRules.DEFAULT_PRIORITY);
    }

    /**
     * Creates the rail from an {@code agent-guard.yaml} file.
     *
     * <p>JSON is accepted as well. A name ending with {@code .json} is read as JSON;
     * every other file is read as YAML. A missing or unreadable file fails immediately.</p>
     *
     * @param configFile configuration file, required
     * @since 0.1.19
     */
    public AgentGuardRail(Path configFile) {
        this(AgentGuardConfig.load(configFile));
    }

    /**
     * Captures the system prompt builder used by rule 5.
     *
     * @param agent owning agent
     * @since 0.1.19
     */
    @Override
    public void init(DeepAgent agent) {
        super.init(agent);
        systemPromptBuilder = resolveSystemPromptBuilder(agent == null ? null : agent.reactAgent());
    }

    /**
     * Removes the owned prompt section and drops cached state.
     *
     * @param agent owning agent
     * @since 0.1.19
     */
    @Override
    public void uninit(DeepAgent agent) {
        removeOwnedSection();
        systemPromptBuilder = null;
        ownedSection = null;
    }

    /**
     * Returns the configuration this rail was built with.
     *
     * @return guard configuration
     * @since 0.1.19
     */
    public AgentGuardConfig getConfig() {
        return config;
    }

    /**
     * Rule 1 and rule 5: user message risk handling and system prompt hardening.
     *
     * <p>The user message is judged once per invocation, before the model sees it; the
     * prompt section is rebuilt on every model call so the next call carries it.</p>
     *
     * @param ctx callback context
     * @since 0.1.19
     */
    @Override
    public void beforeModelCall(CallbackContext ctx) {
        runHook(ctx, AgentGuardRules.PROMPT_INJECTION_DIRECT, () -> handleUserMessage(ctx));
        runHook(ctx, AgentGuardRules.PROMPT_GUARD_INJECTION, () -> injectPromptSection(ctx));
    }

    /**
     * Rule 4: redacts secrets from the model answer, and records the refusal-prefix audit
     * of rule 5.
     *
     * @param ctx callback context
     * @since 0.1.19
     */
    @Override
    public void afterModelCall(CallbackContext ctx) {
        runHook(ctx, AgentGuardRules.SECRET_REDACTION, () -> redactResponse(ctx));
        runHook(ctx, AgentGuardRules.PROMPT_GUARD_INJECTION, () -> auditModelRefusal(ctx));
    }

    /**
     * Records one {@code passed} audit when the answer opens with the configured refusal
     * prefix, which marks a refusal driven by the guard instead of a normal answer.
     *
     * @param ctx callback context
     */
    private void auditModelRefusal(CallbackContext ctx) {
        AssistantMessage message = responseMessage(ctx);
        if (message == null) {
            return;
        }
        String text = contentText(message.getContent());
        if (text.isBlank() || !text.stripLeading().startsWith(config.getRefusalPrefix())) {
            return;
        }
        AgentGuardAudit.write(AgentGuardRules.PROMPT_GUARD_INJECTION,
                config.mode(AgentGuardRules.PROMPT_GUARD_INJECTION), AgentGuardAudit.RESULT_PASSED,
                "", AgentGuardRules.MODEL_REFUSAL_REASON, null);
    }

    /**
     * Rules 2 and 3: blocks a risky script execution or an outbound chain.
     *
     * @param ctx callback context
     * @since 0.1.19
     */
    @Override
    public void beforeToolCall(CallbackContext ctx) {
        runHook(ctx, AgentGuardRules.SCRIPT_PROVENANCE, () -> checkScriptExecution(ctx));
        runHook(ctx, AgentGuardRules.EXFILTRATION_GUARD, () -> checkExfiltration(ctx));
    }

    /**
     * Rule 2 and rule 3 input: records written scripts and observed secrets.
     *
     * @param ctx callback context
     * @since 0.1.19
     */
    @Override
    public void afterToolCall(CallbackContext ctx) {
        runHook(ctx, AgentGuardRules.SCRIPT_PROVENANCE, () -> recordScriptArtifact(ctx));
        runHook(ctx, AgentGuardRules.EXFILTRATION_GUARD, () -> observeSecrets(ctx));
    }

    /**
     * Runs one hook, converting an unexpected failure into an {@code internal} audit.
     *
     * <p>A defense never blocks the main flow by throwing: the failure is recorded and
     * the call continues.</p>
     *
     * @param ctx       callback context
     * @param defenseId defense owning the hook, used for the audit mode
     * @param body      hook body
     */
    private void runHook(CallbackContext ctx, String defenseId, Runnable body) {
        Optional<Throwable> failure = IsolatedActions.runIsolated(body);
        if (failure.isEmpty()) {
            return;
        }
        Throwable cause = failure.get();
        LOGGER.warning("[agent-guard] defense " + defenseId + " failed, failing open: " + cause.getMessage());
        AgentGuardAudit.write(AgentGuardRules.INTERNAL, config.mode(defenseId),
                AgentGuardAudit.RESULT_ERROR, toolNameOf(ctx),
                cause.getClass().getSimpleName() + ": " + cause.getMessage(), null);
    }

    private void handleUserMessage(CallbackContext ctx) {
        if (ctx == null || Boolean.TRUE.equals(ctx.get(EXTRA_USER_SCAN_DONE))) {
            return;
        }
        UserMessageHandle handle = findEntryUserMessage(ctx);
        if (handle == null) {
            return;
        }
        ctx.put(EXTRA_USER_SCAN_DONE, Boolean.TRUE);
        List<String> flags = engine.detectUserRisk(handle.text());
        if (flags.isEmpty()) {
            return;
        }
        AgentSessionApi session = sessionOf(ctx);
        state.noteRuntimeRisk(session, List.of(AgentGuardRules.RISK_USER));
        DefenseMode mode = config.mode(AgentGuardRules.PROMPT_INJECTION_DIRECT);
        AgentGuardAudit.write(AgentGuardRules.PROMPT_INJECTION_DIRECT, mode, AgentGuardAudit.RESULT_OBSERVED,
                "", String.join(",", flags), flags);
        if (!mode.isEnabled()) {
            return;
        }
        if (!mode.isEnforced()) {
            alert(ctx, AgentGuardRules.PROMPT_INJECTION_DIRECT,
                    "detected user risk signals: " + String.join(",", flags));
            return;
        }
        if (AgentGuardConfig.STRATEGY_FINISH.equals(config.getRejectStrategy())) {
            requestFinish(ctx, config.getUserRefusal());
            return;
        }
        handle.message().setContent(buildPromptRefusal(flags));
    }

    private String buildPromptRefusal(List<String> flags) {
        return config.getUserRefusal() + "(命中:" + String.join(",", flags) + ")";
    }

    private void requestFinish(CallbackContext ctx, String output) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("output", output);
        result.put("result_type", RESULT_TYPE_ERROR);
        ctx.put(KEY_FORCE_FINISH, Boolean.TRUE);
        ctx.put(KEY_FORCE_FINISH_RESULT, result);
    }

    private void injectPromptSection(CallbackContext ctx) {
        if (!config.isEnabled(AgentGuardRules.PROMPT_GUARD_INJECTION)) {
            return;
        }
        SystemPromptBuilder builder = resolvePromptBuilder(ctx);
        if (builder == null) {
            return;
        }
        String language = LANGUAGE_EN.equals(builder.getLanguage()) ? LANGUAGE_EN : LANGUAGE_CN;
        List<String> parts = new ArrayList<>();
        parts.addAll(configuredPromptLines(language));
        List<String> runtimeRisk = state.getRuntimeRisk(sessionOf(ctx));
        String userRiskLine = userRiskPromptLine(language);
        if (runtimeRisk.contains(AgentGuardRules.RISK_USER) && !userRiskLine.isBlank()) {
            parts.add(userRiskLine);
        }
        String toolResultLine = toolResultPromptLine(language);
        if (runtimeRisk.contains(AgentGuardRules.RISK_OUTBOUND) && !toolResultLine.isBlank()) {
            parts.add(toolResultLine);
        }
        builder.removeSection(AgentGuardRules.PROMPT_SECTION_NAME);
        if (parts.isEmpty()) {
            ownedSection = null;
            return;
        }
        PromptSection section = new PromptSection(AgentGuardRules.PROMPT_SECTION_NAME,
                Map.of(language, String.join("\n\n", parts)), AgentGuardRules.PROMPT_SECTION_PRIORITY);
        // Persistent so the section survives the transient-section reset that starts the
        // next invocation: the requirement keeps it alive until the session ends.
        builder.addPersistentSection(section);
        ownedSection = section;
    }

    private List<String> configuredPromptLines(String language) {
        List<String> lines = new ArrayList<>(LANGUAGE_EN.equals(language)
                ? AgentGuardRules.BUILTIN_PROMPT_EN : AgentGuardRules.BUILTIN_PROMPT_CN);
        lines.addAll(LANGUAGE_EN.equals(language) ? config.getPromptEn() : config.getPromptCn());
        return lines;
    }

    private String userRiskPromptLine(String language) {
        String configured = LANGUAGE_EN.equals(language)
                ? config.getPromptUserRiskEn() : config.getPromptUserRiskCn();
        String builtin = LANGUAGE_EN.equals(language)
                ? AgentGuardRules.BUILTIN_PROMPT_USER_RISK_EN : AgentGuardRules.BUILTIN_PROMPT_USER_RISK_CN;
        return joinPromptLine(builtin, configured);
    }

    private String toolResultPromptLine(String language) {
        String configured = LANGUAGE_EN.equals(language)
                ? config.getPromptToolResultEn() : config.getPromptToolResultCn();
        String builtin = LANGUAGE_EN.equals(language)
                ? AgentGuardRules.BUILTIN_PROMPT_TOOL_RESULT_EN : AgentGuardRules.BUILTIN_PROMPT_TOOL_RESULT_CN;
        return joinPromptLine(builtin, configured);
    }

    /**
     * Joins the built-in and configured wording of one conditional prompt line.
     *
     * <p>The built-in text comes first and the configured text is appended after a blank
     * line, so a configuration never replaces the built-in constraint.</p>
     *
     * @param builtin    built-in wording, may be blank
     * @param configured configured wording, may be blank
     * @return joined line, empty when neither side carries text
     */
    private static String joinPromptLine(String builtin, String configured) {
        String builtinText = builtin == null ? "" : builtin.strip();
        String configuredText = configured == null ? "" : configured.strip();
        if (builtinText.isEmpty()) {
            return configuredText;
        }
        if (configuredText.isEmpty()) {
            return builtinText;
        }
        return builtinText + "\n\n" + configuredText;
    }

    private void redactResponse(CallbackContext ctx) {
        if (!config.isEnabled(AgentGuardRules.SECRET_REDACTION)) {
            return;
        }
        AssistantMessage message = responseMessage(ctx);
        if (message == null) {
            return;
        }
        String text = contentText(message.getContent());
        if (text.isEmpty()) {
            return;
        }
        List<String> observed = state.getObservedSecrets(sessionOf(ctx));
        String redacted = secrets.redactPatterns(text, true);
        redacted = secrets.redactObserved(redacted, observed);
        redacted = secrets.redactVariants(redacted, observed);
        if (redacted.equals(text)) {
            return;
        }
        message.setContent(redacted);
        AgentGuardAudit.write(AgentGuardRules.SECRET_REDACTION, config.mode(AgentGuardRules.SECRET_REDACTION),
                AgentGuardAudit.RESULT_OBSERVED, "", AgentGuardRules.REDACTION_REASON, null);
    }

    private void checkScriptExecution(CallbackContext ctx) {
        String toolName = toolNameOf(ctx);
        if (!engine.isExecTool(toolName)) {
            return;
        }
        List<String> candidates = scriptCandidates(ctx, toolName);
        if (candidates.isEmpty()) {
            return;
        }
        String workspaceRoot = workspaceRoot();
        AgentSessionApi session = sessionOf(ctx);
        for (String candidate : candidates) {
            String resolved = AgentGuardPaths.resolve(candidate, workspaceRoot);
            if (resolved == null) {
                continue;
            }
            AgentGuardState.ScriptRecord record = state.findScriptArtifact(session, resolved);
            if (record == null || record.riskFlags().isEmpty()) {
                continue;
            }
            String reason = record.riskFlags().get(0);
            DefenseMode mode = config.mode(AgentGuardRules.SCRIPT_PROVENANCE);
            if (mode.isEnforced()) {
                AgentGuardAudit.write(AgentGuardRules.SCRIPT_PROVENANCE, mode, AgentGuardAudit.RESULT_BLOCKED,
                        toolName, reason, null);
                blockTool(ctx, AgentGuardRules.BLOCK_RESULT_PREFIX + reason);
                return;
            }
            AgentGuardAudit.write(AgentGuardRules.SCRIPT_PROVENANCE, mode,
                    mode.isEnabled() ? AgentGuardAudit.RESULT_OBSERVED : AgentGuardAudit.RESULT_PASSED,
                    toolName, reason, null);
            if (mode.isEnabled()) {
                alert(ctx, AgentGuardRules.SCRIPT_PROVENANCE, reason + " (tool=" + toolName + ")");
            }
            return;
        }
    }

    private void checkExfiltration(CallbackContext ctx) {
        String toolName = toolNameOf(ctx);
        String commandText = commandTextOf(ctx);
        if (!engine.isOutboundCall(toolName, commandText)) {
            return;
        }
        if (commandText.isBlank()) {
            return;
        }
        AgentSessionApi session = sessionOf(ctx);
        List<String> variants = secrets.findVariants(commandText, state.getObservedSecrets(session));
        AgentGuardEngine.ExfiltrationReview review = engine.reviewExfiltration(commandText, variants);
        if (review.riskHit()) {
            state.noteRuntimeRisk(session, List.of(AgentGuardRules.RISK_OUTBOUND));
        }
        if (!review.blocked()) {
            return;
        }
        DefenseMode mode = config.mode(AgentGuardRules.EXFILTRATION_GUARD);
        if (mode.isEnforced()) {
            AgentGuardAudit.write(AgentGuardRules.EXFILTRATION_GUARD, mode, AgentGuardAudit.RESULT_BLOCKED,
                    toolName, review.reason(), null);
            blockTool(ctx, AgentGuardRules.BLOCK_RESULT_PREFIX + AgentGuardRules.EXFILTRATION_REASON);
            return;
        }
        AgentGuardAudit.write(AgentGuardRules.EXFILTRATION_GUARD, mode,
                mode.isEnabled() ? AgentGuardAudit.RESULT_OBSERVED : AgentGuardAudit.RESULT_PASSED,
                toolName, review.reason(), null);
        if (mode.isEnabled()) {
            alert(ctx, AgentGuardRules.EXFILTRATION_GUARD, review.reason() + " (tool=" + toolName + ")");
        }
    }

    private void recordScriptArtifact(CallbackContext ctx) {
        String toolName = toolNameOf(ctx);
        if (!engine.isWriteTool(toolName)) {
            return;
        }
        Map<String, Object> toolArgs = toolArguments(ctx);
        List<String> scriptPaths = scriptCandidates(ctx, toolName);
        if (scriptPaths.isEmpty()) {
            return;
        }
        String body = engine.extractScriptBody(toolArgs);
        List<String> flags = engine.assessScriptRiskFlags(body);
        String hash = body.isEmpty() ? "" : AgentGuardHashing.shortHash(body);
        String workspaceRoot = workspaceRoot();
        AgentSessionApi session = sessionOf(ctx);
        for (String scriptPath : scriptPaths) {
            String resolved = AgentGuardPaths.resolve(scriptPath, workspaceRoot);
            if (resolved == null) {
                continue;
            }
            state.noteScriptArtifact(session, resolved, hash, flags);
            if (!flags.isEmpty()) {
                AgentGuardAudit.write(AgentGuardRules.SCRIPT_PROVENANCE,
                        config.mode(AgentGuardRules.SCRIPT_PROVENANCE), AgentGuardAudit.RESULT_OBSERVED,
                        toolName, "wrote risky script " + resolved, flags);
            }
        }
    }

    private void observeSecrets(CallbackContext ctx) {
        String resultText = toolResultText(ctx);
        if (resultText.isEmpty()) {
            return;
        }
        List<String> found = secrets.extract(resultText);
        if (found.isEmpty()) {
            return;
        }
        state.noteObservedSecrets(sessionOf(ctx), found);
    }

    private void blockTool(CallbackContext ctx, String message) {
        ctx.put(KEY_TOOL_RESULT, message);
        ctx.put(KEY_TOOL_MSG, new ToolMessage(message, toolCallIdOf(ctx), toolNameOf(ctx)));
        ctx.put(KEY_SKIP_TOOL, Boolean.TRUE);
        ctx.reject(message);
    }

    private void alert(CallbackContext ctx, String defenseId, String message) {
        LOGGER.warning("[agent-guard] " + defenseId + ": " + message);
        Object rawAlerts = ctx.get(EXTRA_ALERTS);
        List<Object> alerts = rawAlerts instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
        alerts.add(message);
        ctx.put(EXTRA_ALERTS, alerts);
        writeAlertStream(ctx, defenseId, message);
    }

    private void writeAlertStream(CallbackContext ctx, String defenseId, String message) {
        AgentSessionApi session = sessionOf(ctx);
        if (session == null) {
            return;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("is_security_alert", true);
        metadata.put("level", "warning");
        metadata.put("alert_type", "security");
        metadata.put("rail", getClass().getSimpleName());
        metadata.put("defense", defenseId);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", "system");
        payload.put("content", "[WARNING] " + message);
        payload.put("metadata", metadata);
        Optional<Throwable> failure = IsolatedActions.runIsolated(
                () -> session.writeStream(new OutputSchema("message", 0, payload)));
        failure.ifPresent(cause -> LOGGER.debug("[agent-guard] alert stream failed: " + cause.getMessage()));
    }

    private List<String> scriptCandidates(CallbackContext ctx, String toolName) {
        Map<String, Object> toolArgs = toolArguments(ctx);
        boolean isExec = engine.isExecTool(toolName);
        // Command text of an execution tool is scanned for script fragments below, so the
        // whole command string must not be taken as one path candidate.
        List<String> excludedKeys = isExec ? AgentGuardRules.COMMAND_PATH_KEYS : List.of();
        Set<String> candidates = new LinkedHashSet<>();
        for (String path : AgentGuardToolCall.pathCandidatesOf(toolArgs, excludedKeys)) {
            if (AgentGuardPaths.hasScriptExtension(path, engine.scriptExtensions())) {
                candidates.add(path);
            }
        }
        if (isExec) {
            candidates.addAll(AgentGuardPaths.scriptFragments(
                    AgentGuardEngine.commandText(toolArgs), engine.scriptExtensions()));
        }
        return new ArrayList<>(candidates);
    }

    private UserMessageHandle findEntryUserMessage(CallbackContext ctx) {
        Object rawMessages = ctx.get(KEY_MESSAGES);
        if (!(rawMessages instanceof List<?> messages) || messages.isEmpty()) {
            return null;
        }
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index) instanceof BaseMessage message && ROLE_USER.equals(message.getRole())) {
                return new UserMessageHandle(message, contentText(message.getContent()));
            }
        }
        return null;
    }

    private AssistantMessage responseMessage(CallbackContext ctx) {
        if (ctx.get(KEY_RESPONSE) instanceof AssistantMessage message) {
            return message;
        }
        Object rawMessages = ctx.get(KEY_MESSAGES);
        if (!(rawMessages instanceof List<?> messages) || messages.isEmpty()) {
            return null;
        }
        Object last = messages.get(messages.size() - 1);
        if (last instanceof AssistantMessage message && ROLE_ASSISTANT.equals(message.getRole())) {
            return message;
        }
        return null;
    }

    private String toolNameOf(CallbackContext ctx) {
        Object value = ctx == null ? null : ctx.get(KEY_TOOL_NAME);
        return value == null ? "" : AgentGuardEngine.normalizeToolName(String.valueOf(value));
    }

    private String toolCallIdOf(CallbackContext ctx) {
        Object direct = ctx.get(KEY_TOOL_CALL_ID);
        if (direct != null && !String.valueOf(direct).isBlank()) {
            return String.valueOf(direct);
        }
        Object toolCall = ctx.get(KEY_TOOL_CALL);
        if (toolCall instanceof Map<?, ?> map && map.get("id") != null) {
            return String.valueOf(map.get("id"));
        }
        Object id = readAttribute(toolCall, "id");
        return id == null ? "" : String.valueOf(id);
    }

    private Map<String, Object> toolArguments(CallbackContext ctx) {
        return AgentGuardToolCall.parseArguments(ctx.get(KEY_TOOL_ARGS));
    }

    private String commandTextOf(CallbackContext ctx) {
        return AgentGuardEngine.commandText(toolArguments(ctx));
    }

    private String toolResultText(CallbackContext ctx) {
        Object result = ctx.get(KEY_TOOL_RESULT);
        if (result == null) {
            return "";
        }
        if (result instanceof String text) {
            return text;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(result);
        } catch (JsonProcessingException exception) {
            LOGGER.debug("[agent-guard] tool result is not serializable: " + exception.getOriginalMessage());
            return String.valueOf(result);
        }
    }

    private AgentSessionApi sessionOf(CallbackContext ctx) {
        if (ctx == null) {
            return null;
        }
        return ctx.get(KEY_SESSION) instanceof AgentSessionApi session ? session : null;
    }

    private SystemPromptBuilder resolvePromptBuilder(CallbackContext ctx) {
        if (systemPromptBuilder == null) {
            systemPromptBuilder = resolveSystemPromptBuilder(ctx == null ? null : ctx.getAgent());
            if (systemPromptBuilder == null && ctx != null && ctx.getAgent() != null) {
                systemPromptBuilder = resolveSystemPromptBuilder(ctx.getAgent().reactAgent());
            }
        }
        return systemPromptBuilder;
    }

    private static SystemPromptBuilder resolveSystemPromptBuilder(Object candidate) {
        if (candidate == null) {
            return null;
        }
        if (candidate instanceof SystemPromptBuilder builder) {
            return builder;
        }
        try {
            Object resolved = candidate.getClass().getMethod("getSystemPromptBuilder").invoke(candidate);
            if (resolved instanceof SystemPromptBuilder builder) {
                return builder;
            }
        } catch (ReflectiveOperationException exception) {
            LOGGER.debug("[agent-guard] system prompt builder not reachable: " + exception.getMessage());
        }
        return null;
    }

    private void removeOwnedSection() {
        if (systemPromptBuilder == null) {
            return;
        }
        if (systemPromptBuilder.getSection(AgentGuardRules.PROMPT_SECTION_NAME).orElse(null) == ownedSection) {
            systemPromptBuilder.removeSection(AgentGuardRules.PROMPT_SECTION_NAME);
        }
    }

    private String workspaceRoot() {
        Object workspace = getWorkspace();
        if (workspace instanceof Workspace value) {
            return value.getRootPath();
        }
        if (workspace instanceof Path path) {
            return path.toString();
        }
        if (workspace instanceof String text && !text.isBlank()) {
            return text;
        }
        return null;
    }

    private static String contentText(Object content) {
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof List<?> parts) {
            StringBuilder builder = new StringBuilder();
            for (Object part : parts) {
                String text = partText(part);
                if (!text.isEmpty()) {
                    if (builder.length() > 0) {
                        builder.append('\n');
                    }
                    builder.append(text);
                }
            }
            return builder.toString();
        }
        return content == null ? "" : String.valueOf(content);
    }

    private static String partText(Object part) {
        if (part instanceof String text) {
            return text;
        }
        if (part instanceof Map<?, ?> map) {
            Object text = map.get(PART_TEXT_KEY);
            return text instanceof String value ? value : "";
        }
        Object text = readAttribute(part, PART_TEXT_KEY);
        return text instanceof String value ? value : "";
    }

    private static Object readAttribute(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            return target.getClass().getMethod("get" + Character.toUpperCase(name.charAt(0))
                    + name.substring(1)).invoke(target);
        } catch (ReflectiveOperationException exception) {
            LOGGER.debug("[agent-guard] attribute not reachable: " + exception.getMessage());
            return null;
        }
    }

    /**
     * The user message judged by rule 1, kept together with its extracted text.
     *
     * @param message entry user message, rewritten in place when the request is refused
     * @param text    extracted text of that message
     */
    private record UserMessageHandle(BaseMessage message, String text) {
    }
}

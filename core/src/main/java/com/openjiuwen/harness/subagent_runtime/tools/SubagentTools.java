/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.prompts.tools.ToolMetadataRegistry;
import com.openjiuwen.harness.subagent_runtime.SubagentErrors;
import com.openjiuwen.harness.subagent_runtime.SubagentRuntimeConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Assembles the six runtime subagent tools and holds the argument-validation helpers they share.
 *
 * <p>Mirrors Python's {@code openjiuwen/harness/tools/subagent/subagent_tools.py}. Argument errors
 * are reported with {@code DEEPAGENT_SUBAGENT_RUNTIME_ERROR} because Java has no
 * {@code TOOL_SESSION_TOOL_INVOKED} code; the message text matches the Python reason strings so
 * both implementations reject the same call with the same wording.</p>
 *
 * @since 0.1.19
 */
public final class SubagentTools {

    /** Default section language used when a caller passes {@code null} or a blank value. */
    public static final String DEFAULT_LANGUAGE = "cn";

    public static final String TOOL_SPAWN = "subagent_spawn";
    public static final String TOOL_WAIT = "subagent_wait";
    public static final String TOOL_LIST = "subagent_list";
    public static final String TOOL_SEND_INPUT = "subagent_send_input";
    public static final String TOOL_CLOSE = "subagent_close";
    public static final String TOOL_RESUME = "subagent_resume";

    /** Placeholder key filled into the spawn description with the available agent list. */
    public static final String AVAILABLE_AGENTS_PLACEHOLDER = "available_agents";

    /** Required spawn arguments, in the order the rejection message lists them. */
    static final List<String> SPAWN_REQUIRED_FIELDS =
            List.of("subagent_type", "task_description", "display_name", "role");

    /**
     * Call timeout declared by the wait card.
     *
     * <p>Python computes this per call as {@code clamp(timeout_ms) / 1000 + 10}, reaching 3610s for
     * the 3600s ceiling; a static Java card can only declare the ceiling. The ability manager clamps
     * it to its own 3600s hard limit, which is why the default 2400s wait path is unaffected.</p>
     */
    public static final double WAIT_CALL_TIMEOUT_SECONDS =
            SubagentRuntimeConfig.WAIT_TIMEOUT_MS_MAX / 1000.0D + 10.0D;

    private SubagentTools() {
    }

    /**
     * Builds the six runtime subagent tools.
     *
     * <p>Returns the tools in a fixed order: spawn, wait, list, send_input, close, resume. The list
     * tool is bound to the whole set so its {@code available_types} snapshot reflects the allowlists
     * of the spawn tool of this same set.</p>
     *
     * @param parentAgent parent DeepAgent owning the subagent registry
     * @param language section language, {@code cn} when {@code null} or blank
     * @param availableAgents text filled into the spawn description placeholder, may be {@code null}
     * @param agentId optional agent id used to build unique tool card ids, may be {@code null}
     * @param allowedSubagentTypes dispatch allowlist of the spawn tool, {@code null} means no limit
     * @return the six tools in declaration order
     */
    public static List<Tool> buildSubagentTools(DeepAgent parentAgent, String language, String availableAgents,
            String agentId, Collection<String> allowedSubagentTypes) {
        String resolvedLanguage = resolveLanguage(language);
        Map<String, String> formatArgs = new LinkedHashMap<>();
        formatArgs.put(AVAILABLE_AGENTS_PLACEHOLDER, availableAgents == null ? "" : availableAgents);

        ToolCard spawnCard = ToolMetadataRegistry.buildToolCard(
                TOOL_SPAWN, TOOL_SPAWN, resolvedLanguage, formatArgs, agentId);
        ToolCard waitCard = withCallTimeout(ToolMetadataRegistry.buildToolCard(
                TOOL_WAIT, TOOL_WAIT, resolvedLanguage, null, agentId), WAIT_CALL_TIMEOUT_SECONDS);
        ToolCard listCard = ToolMetadataRegistry.buildToolCard(
                TOOL_LIST, TOOL_LIST, resolvedLanguage, null, agentId);
        ToolCard sendInputCard = ToolMetadataRegistry.buildToolCard(
                TOOL_SEND_INPUT, TOOL_SEND_INPUT, resolvedLanguage, null, agentId);
        ToolCard closeCard = ToolMetadataRegistry.buildToolCard(
                TOOL_CLOSE, TOOL_CLOSE, resolvedLanguage, null, agentId);
        ToolCard resumeCard = ToolMetadataRegistry.buildToolCard(
                TOOL_RESUME, TOOL_RESUME, resolvedLanguage, null, agentId);

        SubagentListTool listTool = new SubagentListTool(listCard, parentAgent, resolvedLanguage);
        List<Tool> tools = new ArrayList<>(6);
        tools.add(new SubagentSpawnTool(spawnCard, parentAgent, resolvedLanguage, allowedSubagentTypes));
        tools.add(new SubagentWaitTool(waitCard, parentAgent, resolvedLanguage));
        tools.add(listTool);
        tools.add(new SubagentSendInputTool(sendInputCard, parentAgent, resolvedLanguage));
        tools.add(new SubagentCloseTool(closeCard, parentAgent, resolvedLanguage));
        tools.add(new SubagentResumeTool(resumeCard, parentAgent, resolvedLanguage));
        listTool.bindDispatchTools(tools);
        return tools;
    }

    /**
     * Builds the six runtime subagent tools with the default language and no allowlist.
     *
     * @param parentAgent parent DeepAgent owning the subagent registry
     * @param language section language, {@code cn} when {@code null} or blank
     * @return the six tools in declaration order
     */
    public static List<Tool> buildSubagentTools(DeepAgent parentAgent, String language) {
        return buildSubagentTools(parentAgent, language, "", null, null);
    }

    /**
     * Declares the call timeout of a card so the ability manager honors the wait window.
     *
     * @param card card to annotate
     * @param timeoutSeconds declared timeout in seconds
     * @return the same card, annotated
     */
    static ToolCard withCallTimeout(ToolCard card, double timeoutSeconds) {
        Map<String, Object> properties = card.getProperties() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(card.getProperties());
        Object existing = properties.get("resilience");
        Map<String, Object> resilience = new LinkedHashMap<>();
        if (existing instanceof Map<?, ?> existingMap) {
            existingMap.forEach((key, value) -> resilience.put(String.valueOf(key), value));
        }
        resilience.putIfAbsent("timeout_s", timeoutSeconds);
        properties.put("resilience", resilience);
        card.setProperties(properties);
        return card;
    }

    // ---------------------------------------------------------------- argument helpers

    /**
     * Resolves the tool language, defaulting to Chinese.
     *
     * @param language requested language, may be {@code null} or blank
     * @return non-blank language
     */
    static String resolveLanguage(String language) {
        return language == null || language.isBlank() ? DEFAULT_LANGUAGE : language;
    }

    /**
     * Builds the error raised when a tool argument fails validation.
     *
     * @param reason rejection reason rendered into the message template
     * @return error with {@code DEEPAGENT_SUBAGENT_RUNTIME_ERROR}
     */
    static BaseError invalidArgument(String reason) {
        return SubagentErrors.runtimeError(reason);
    }

    /**
     * Reads the parent session the tools write their status updates to.
     *
     * @param kwargs invocation kwargs
     * @return parent session
     * @throws BaseError when kwargs carry no session
     */
    static AgentSessionApi requireSession(Map<String, Object> kwargs) {
        Object session = kwargs == null ? null : kwargs.get("session");
        if (session instanceof AgentSessionApi api) {
            return api;
        }
        throw invalidArgument("subagent tools require a valid session in kwargs");
    }

    /**
     * Normalizes the wait arguments; models often pass {@code subagent_id} instead of
     * {@code subagent_ids}.
     *
     * @param payload tool inputs, may be {@code null}
     * @return stripped non-empty ids in declaration order, empty when none were given
     */
    static List<String> parseSubagentIds(Map<String, Object> payload) {
        Map<String, Object> safePayload = payload == null ? Map.of() : payload;
        Object raw = safePayload.get("subagent_ids");
        if (raw == null) {
            raw = safePayload.get("subagent_id");
        }
        List<Object> candidates = new ArrayList<>();
        if (raw instanceof String text) {
            candidates.add(text);
        } else if (raw instanceof Collection<?> collection) {
            candidates.addAll(collection);
        }
        List<String> ids = new ArrayList<>();
        for (Object candidate : candidates) {
            if (candidate instanceof String text && !text.isBlank()) {
                ids.add(text.strip());
            }
        }
        return ids;
    }

    /**
     * Reads the wait timeout, rejecting non-integral values the way Python does.
     *
     * @param payload tool inputs, may be {@code null}
     * @return requested timeout in milliseconds, or the default when the key is absent
     * @throws BaseError when the value is present but not an integer
     */
    static long parseTimeoutMs(Map<String, Object> payload) {
        Map<String, Object> safePayload = payload == null ? Map.of() : payload;
        if (!safePayload.containsKey("timeout_ms")) {
            return SubagentRuntimeConfig.WAIT_TIMEOUT_MS_DEFAULT;
        }
        Object raw = safePayload.get("timeout_ms");
        if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
            return ((Number) raw).longValue();
        }
        throw invalidArgument("'timeout_ms' must be an integer");
    }

    /**
     * Reports whether a value counts as "missing" for required-field validation.
     *
     * <p>Mirrors Python truthiness: {@code null}, an empty string, zero, {@code false} and empty
     * collections all fail a required check.</p>
     *
     * @param value value read from the inputs
     * @return {@code true} when the value counts as missing
     */
    static boolean isMissing(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String text) {
            return text.isEmpty();
        }
        if (value instanceof Boolean bool) {
            return !bool;
        }
        if (value instanceof Number number) {
            return number.doubleValue() == 0.0D;
        }
        if (value instanceof Collection<?> collection) {
            return collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        return false;
    }
}

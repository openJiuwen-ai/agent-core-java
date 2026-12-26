/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionSchema;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Extracts skill load and completion events from tool calls, for the authorization gate and for host state rails.
 *
 * <p>The skill tool reads only {@code SKILL.md} files, including nested {@code sub/SKILL.md}. A call that succeeds
 * is therefore taken to have returned a skill body. Success is read from the tool output first; when no output is
 * available, the tool message is checked for the known failure prefixes, and anything else counts as a failure
 * (fail closed).</p>
 *
 * <p>Mirrors {@code skill_lifecycle_events.py} in {@code openjiuwen/harness/rails/skills}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillLifecycleEvents {
    /**
     * File that holds the body of a skill.
     */
    public static final String ROOT_SKILL_FILE = "SKILL.md";

    /**
     * Name of the tool that loads a skill body.
     */
    public static final String SKILL_TOOL_NAME = "skill_tool";

    /**
     * Name of the tool that ends the active skill and releases its temporary permissions.
     */
    public static final String SKILL_COMPLETE_TOOL_NAME = "skill_complete";

    /**
     * Key in the callback {@code extra} map that marks a call as handled by the authorization gate.
     */
    public static final String SKILL_AUTHORIZATION_GATE_HANDLED_KEY = "_skill_authorization_gate_handled";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<Map<String, Object>>() { };
    private static final List<String> SKILL_TOOL_ERROR_PREFIXES = List.of("Skill not found",
            "Invalid relative_file_path", "skill_tool only supports", "Document not found");

    private SkillLifecycleEvents() {
    }

    /**
     * Normalizes the file a skill tool call asked for; an empty value means {@code SKILL.md}, as it does for the
     * tool.
     *
     * @param relativeFilePath value of the {@code relative_file_path} argument
     * @return the normalized path
     */
    public static String normalizeRelativeFilePath(Object relativeFilePath) {
        String raw = relativeFilePath == null ? "" : String.valueOf(relativeFilePath).strip();
        if (raw.isEmpty()) {
            return ROOT_SKILL_FILE;
        }
        String path = raw.replace('\\', '/');
        if (path.startsWith("./")) {
            path = path.substring(2);
        }
        String prefix;
        String base;
        int split = path.lastIndexOf('/');
        if (split >= 0) {
            prefix = path.substring(0, split);
            base = path.substring(split + 1);
        } else {
            prefix = "";
            base = path;
        }
        if (!base.contains(".") && "skill".equals(base.toLowerCase(Locale.ROOT))) {
            return prefix.isEmpty() ? ROOT_SKILL_FILE : prefix + "/" + ROOT_SKILL_FILE;
        }
        return raw;
    }

    /**
     * Reads the arguments of a tool call.
     *
     * @param toolCall call whose arguments are read
     * @return the arguments, or an empty map when they are missing or not a JSON object
     */
    public static Map<String, Object> parseToolCallArguments(Object toolCall) {
        Object arguments = toolCall instanceof ToolCall call ? call.getArguments() : null;
        if (arguments instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, value) -> result.put(String.valueOf(key), value));
            return result;
        }
        if (arguments instanceof String json) {
            try {
                Map<String, Object> parsed = MAPPER.readValue(json, OBJECT);
                return parsed == null ? new LinkedHashMap<>() : parsed;
            } catch (IOException ignored) {
                return new LinkedHashMap<>();
            }
        }
        return new LinkedHashMap<>();
    }

    /**
     * Builds the event of one skill tool call.
     *
     * @param toolName name of the tool
     * @param toolCall the call
     * @param toolMsg message the tool produced, or {@code null}
     * @param toolResult output of the tool, or {@code null}
     * @return the event, or an empty optional when the tool is not a skill tool
     */
    public static Optional<SkillLifecycleEvent> buildSkillLifecycleEvent(String toolName, Object toolCall,
            Object toolMsg, Object toolResult) {
        String name = toolName == null ? "" : toolName.strip();
        if (!SKILL_TOOL_NAME.equals(name) && !SKILL_COMPLETE_TOOL_NAME.equals(name)) {
            return Optional.empty();
        }
        Map<String, Object> arguments = parseToolCallArguments(toolCall);
        Object relativePath = toolMsg instanceof Map<?, ?> metadata ? metadata.get("relative_file_path") : null;
        if (relativePath == null) {
            relativePath = arguments.get("relative_file_path");
        }
        boolean isSkillBody = SKILL_TOOL_NAME.equals(name) && toolCallSucceeded(toolMsg, toolResult);
        String callId = toolCall instanceof ToolCall call && call.getId() != null ? call.getId() : "";
        return Optional.of(new SkillLifecycleEvent(name, skillName(arguments, toolMsg),
                normalizeRelativeFilePath(relativePath), isSkillBody, callId));
    }

    /**
     * Extracts the skill event of an {@code after_tool_call} callback.
     *
     * @param context callback context
     * @return the event, or an empty optional when the call is not a skill tool call
     */
    public static Optional<SkillLifecycleEvent> extractSkillLifecycleEvent(AgentCallbackContext context) {
        if (context == null || !(context.getInputs() instanceof ToolCallInputs inputs)) {
            return Optional.empty();
        }
        return buildSkillLifecycleEvent(inputs.getToolName(), inputs.getToolCall(), inputs.getToolMsg(),
                inputs.getToolResult());
    }

    /**
     * Returns whether the event is the successful load of a root {@code SKILL.md}.
     *
     * @param event lifecycle event
     * @return whether the event is the successful load of a root {@code SKILL.md}
     */
    public static boolean isRootSkillLoad(SkillLifecycleEvent event) {
        return event != null && SKILL_TOOL_NAME.equals(event.toolName())
                && ROOT_SKILL_FILE.equals(event.relativeFilePath()) && event.isSkillBody();
    }

    /**
     * Returns whether the event is a {@code skill_complete} call.
     *
     * @param event lifecycle event
     * @return whether the event is a {@code skill_complete} call
     */
    public static boolean isSkillComplete(SkillLifecycleEvent event) {
        return event != null && SKILL_COMPLETE_TOOL_NAME.equals(event.toolName());
    }

    /**
     * Returns whether the call asks for the root {@code SKILL.md} of a skill.
     *
     * @param toolName name of the tool
     * @param toolArgs arguments of the tool call
     * @return whether the call asks for the root {@code SKILL.md} of a skill
     */
    public static boolean isRootSkillLoadCall(String toolName, Map<String, Object> toolArgs) {
        if (toolName == null || !SKILL_TOOL_NAME.equals(toolName.strip())) {
            return false;
        }
        Object relative = toolArgs == null ? null : toolArgs.get("relative_file_path");
        return ROOT_SKILL_FILE.equals(normalizeRelativeFilePath(relative));
    }

    /**
     * Returns whether the call is a {@code skill_complete} call.
     *
     * @param toolName name of the tool
     * @return whether the call is a {@code skill_complete} call
     */
    public static boolean isSkillCompleteCall(String toolName) {
        return toolName != null && SKILL_COMPLETE_TOOL_NAME.equals(toolName.strip());
    }

    /**
     * Tells whether a call belongs to the authorization gate: with the feature switched on, the gate alone handles
     * a root {@code SKILL.md} load and a {@code skill_complete} call.
     *
     * @param toolName name of the tool
     * @param toolArgs arguments of the call
     * @param permissionsConfig the {@code permissions} section of the effective config
     * @return whether the gate handles the call
     */
    public static boolean isSkillAuthorizationGateCall(String toolName, Map<String, Object> toolArgs,
            Object permissionsConfig) {
        if (!SkillPermissionSchema.isSkillAuthorizationEnabled(permissionsConfig)) {
            return false;
        }
        return isRootSkillLoadCall(toolName, toolArgs) || isSkillCompleteCall(toolName);
    }

    private static boolean toolCallSucceeded(Object toolMsg, Object toolResult) {
        if (toolResult instanceof ToolOutput output) {
            return output.isSuccess();
        }
        if (toolResult instanceof Map<?, ?> map && map.get("success") instanceof Boolean isSuccess) {
            return isSuccess;
        }
        String content = toolMsg instanceof ToolMessage message ? message.getContentAsString() : null;
        if (content == null) {
            return false;
        }
        String stripped = content.strip();
        return SKILL_TOOL_ERROR_PREFIXES.stream().noneMatch(stripped::startsWith);
    }

    private static String skillName(Map<String, Object> arguments, Object toolMsg) {
        Object name = arguments.get("skill_name");
        return name == null ? "" : String.valueOf(name).strip();
    }

    /**
     * One skill tool call, normalized.
     *
     * @param toolName name of the tool that was called
     * @param skillName name of the skill the call names
     * @param relativeFilePath file of the skill the call asked for
     * @param isSkillBody whether the call returned a skill body
     * @param toolCallId id of the tool call
     */
    public record SkillLifecycleEvent(String toolName, String skillName, String relativeFilePath,
            boolean isSkillBody, String toolCallId) {
    }
}

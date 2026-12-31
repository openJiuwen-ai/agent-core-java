/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.SubagentTypeResolver;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Spawns a persistent subagent and enqueues its first turn without blocking.
 *
 * <p>Mirrors Python's {@code SubagentSpawnTool} in
 * {@code openjiuwen/harness/tools/subagent/subagent_tools.py}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentSpawnTool extends AbstractHarnessTool implements SubagentDispatchTool {

    /** Subagent type that needs per-spawn browser capabilities. */
    private static final String BROWSER_AGENT_TYPE = "browser_agent";

    private final DeepAgent parentAgent;
    private final String language;
    private Set<String> allowedSubagentTypes;

    /**
     * Creates a spawn tool.
     *
     * @param card tool card carrying the description and schema from the metadata registry
     * @param parentAgent parent DeepAgent owning the subagent registry
     * @param language language used for metadata lookup
     * @param allowedSubagentTypes dispatch allowlist, {@code null} meaning no limit
     */
    public SubagentSpawnTool(ToolCard card, DeepAgent parentAgent, String language,
            Collection<String> allowedSubagentTypes) {
        super(card);
        this.parentAgent = parentAgent;
        this.language = SubagentTools.resolveLanguage(language);
        setAllowedSubagentTypes(allowedSubagentTypes);
    }

    /**
     * Returns the dispatch allowlist.
     *
     * @return allowlist, or {@code null} when every configured type may be dispatched
     */
    @Override
    public Collection<String> allowedSubagentTypes() {
        return allowedSubagentTypes;
    }

    /**
     * Restricts which configured subagents may be dispatched through this tool.
     *
     * <p>Blank names are dropped; a {@code null} collection means "no limit".</p>
     *
     * @param allowedSubagentTypes new allowlist, may be {@code null}
     */
    public void setAllowedSubagentTypes(Collection<String> allowedSubagentTypes) {
        if (allowedSubagentTypes == null) {
            this.allowedSubagentTypes = null;
            return;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String name : allowedSubagentTypes) {
            if (name != null && !name.strip().isEmpty()) {
                names.add(name.strip());
            }
        }
        this.allowedSubagentTypes = names;
    }

    /**
     * Returns the language this tool renders its payloads in.
     *
     * @return language key
     */
    public String language() {
        return language;
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        Map<String, Object> payload = inputs == null ? Map.of() : inputs;
        validateSpawnPayload(payload);

        String requestedType = stringValue(payload.get("subagent_type"));
        String taskDescription = stringValue(payload.get("task_description"));
        String displayName = stringValue(payload.get("display_name"));
        String role = stringValue(payload.get("role"));

        String normalizedType = SubagentTypeResolver.resolveSubagentTypeName(
                parentAgent, payload.get("subagent_type"), allowedSubagentTypes);
        if (allowedSubagentTypes != null && !allowedSubagentTypes.contains(normalizedType)) {
            throw SubagentTools.invalidArgument("Subagent type '" + normalizedType
                    + "' is not available through " + SubagentTools.TOOL_SPAWN);
        }

        AgentSessionApi session = SubagentTools.requireSession(kwargs);
        SubagentControl control = SubagentControlRegistry.getControl(parentAgent, session);
        // Python validates the browser capabilities before it triggers the spawn event, so an
        // invalid capability list never reaches the control.
        validateBrowserCapabilities(payload, normalizedType);

        SpawnResult result = control.spawn(normalizedType, taskDescription, null, displayName, role);
        control.emitStatusUpdate(result.subagentId(), session);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("subagent_id", result.subagentId());
        data.put("sub_session_id", result.subagentId());
        data.put("task_id", result.taskId());
        data.put("status", wireStatus(result.status()));
        return ToolOutput.success(data);
    }

    private static void validateSpawnPayload(Map<String, Object> payload) {
        List<String> missing = new ArrayList<>();
        for (String field : SubagentTools.SPAWN_REQUIRED_FIELDS) {
            if (SubagentTools.isMissing(payload.get(field))) {
                missing.add(field);
            }
        }
        if (!missing.isEmpty()) {
            throw SubagentTools.invalidArgument(
                    "'subagent_type', 'task_description', 'display_name', and 'role' are required");
        }
    }

    /**
     * Validates the browser capability list; only {@code browser_agent} accepts one.
     *
     * @param payload tool inputs
     * @param subagentType resolved subagent type
     */
    private static void validateBrowserCapabilities(Map<String, Object> payload, String subagentType) {
        if (!BROWSER_AGENT_TYPE.equals(subagentType)) {
            return;
        }
        Object raw = payload.get("browser_capabilities");
        if (raw == null) {
            return;
        }
        boolean valid = raw instanceof Collection<?> collection
                && collection.stream().allMatch(item -> item instanceof String);
        if (!valid) {
            throw SubagentTools.invalidArgument("'browser_capabilities' must be a list of strings");
        }
    }

    private static String wireStatus(SubagentStatus status) {
        SubagentStatusKind kind = status == null ? null : status.kind();
        return kind == null ? SubagentStatusKind.NOT_FOUND.wireName() : kind.wireName();
    }
}

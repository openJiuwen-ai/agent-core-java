/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.SubagentTypeResolver;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Lists dispatchable subagent types separately from session instances and capacity.
 *
 * <p>Mirrors Python's {@code SubagentListTool} in
 * {@code openjiuwen/harness/tools/subagent/subagent_tools.py}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentListTool extends AbstractHarnessTool {

    /** Route key of the persistent spawn tool in the {@code available_types} view. */
    public static final String ROUTE_SPAWN = SubagentTools.TOOL_SPAWN;

    /** Route key of the synchronous one-shot tool in the {@code available_types} view. */
    public static final String ROUTE_TASK_TOOL = "task_tool";

    private static final List<String> ROUTES = List.of(ROUTE_SPAWN, ROUTE_TASK_TOOL);

    private final DeepAgent parentAgent;
    private final String language;
    private Map<String, Tool> dispatchTools = Map.of();

    /**
     * Creates a list tool.
     *
     * @param card tool card carrying the description and schema from the metadata registry
     * @param parentAgent parent DeepAgent owning the subagent runtime
     * @param language language used for metadata lookup and rendering
     */
    public SubagentListTool(ToolCard card, DeepAgent parentAgent, String language) {
        super(card);
        this.parentAgent = parentAgent;
        this.language = SubagentTools.resolveLanguage(language);
    }

    /**
     * Returns the language this tool renders its payloads in.
     *
     * @return language key
     */
    public String language() {
        return language;
    }

    /**
     * Keeps the dispatch tools this listing reports on, so allowlist changes stay visible.
     *
     * <p>Only tools named {@code subagent_spawn} or {@code task_tool} are kept: the listing groups
     * the dispatchable types by those two routes. A bound tool that does not implement
     * {@link SubagentDispatchTool} exposes no allowlist, which means "every configured type".</p>
     *
     * @param tools tools of one tool set, may be {@code null}
     */
    public void bindDispatchTools(Collection<? extends Tool> tools) {
        Map<String, Tool> bound = new LinkedHashMap<>();
        if (tools != null) {
            for (Tool tool : tools) {
                if (tool == null || tool.getCard() == null) {
                    continue;
                }
                String name = tool.getCard().getName();
                if (ROUTE_SPAWN.equals(name) || ROUTE_TASK_TOOL.equals(name)) {
                    bound.put(name, tool);
                }
            }
        }
        this.dispatchTools = bound;
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        AgentSessionApi session = SubagentTools.requireSession(kwargs);
        SubagentControl control = SubagentControlRegistry.getControl(parentAgent, session);

        Map<String, Object> data = new LinkedHashMap<>(control.describeList());
        data.put("available_types", availableTypes());
        return ToolOutput.success(data);
    }

    /**
     * Builds the dispatchable-type snapshot grouped by route.
     *
     * <p>Both routes are always present in the payload; a route without a bound dispatch tool lists
     * nothing, and a bound tool without an allowlist lists every configured type.</p>
     *
     * @return map with one sorted name list per route
     */
    Map<String, List<String>> availableTypes() {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (String route : ROUTES) {
            result.put(route, new ArrayList<>());
        }
        for (Map.Entry<String, Tool> entry : dispatchTools.entrySet()) {
            Collection<String> allowed = entry.getValue() instanceof SubagentDispatchTool dispatchTool
                    ? dispatchTool.allowedSubagentTypes() : null;
            if (allowed == null) {
                allowed = configuredSubagentNames();
            }
            result.put(entry.getKey(), new ArrayList<>(new TreeSet<>(allowed)));
        }
        return result;
    }

    private Collection<String> configuredSubagentNames() {
        if (parentAgent == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (SubagentTypeResolver.Candidate candidate : SubagentTypeResolver.candidatesOf(parentAgent)) {
            String name = candidate.registeredName();
            if (name != null && !name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Renders the same dispatch snapshot as the structured result, mirroring Python's
     * {@code render_for_llm}.
     *
     * @param output a successful output produced by this tool
     * @return rendered text, empty when the output carries no data
     */
    @SuppressWarnings("unchecked")
    public String renderForLlm(ToolOutput output) {
        if (output == null || !(output.getData() instanceof Map<?, ?> rawData)) {
            return "";
        }
        Map<String, Object> data = (Map<String, Object>) rawData;
        StringBuilder builder = new StringBuilder();

        Object availableTypes = data.get("available_types");
        if (availableTypes instanceof Map<?, ?> routesRaw) {
            Map<String, Object> routes = (Map<String, Object>) routesRaw;
            int count = 0;
            for (Object names : routes.values()) {
                count += names instanceof Collection<?> collection ? collection.size() : 0;
            }
            boolean chinese = "cn".equals(language);
            builder.append(chinese ? "当前可派发的子代理类型（共 " + count + " 个）"
                    : "Available subagent types (" + count + ")").append(" [available_types]");
            for (Map.Entry<String, Object> entry : routes.entrySet()) {
                String names = entry.getValue() instanceof Collection<?> collection
                        ? String.join(", ", collection.stream().map(String::valueOf).toList())
                        : "";
                builder.append("\n- ").append(entry.getKey()).append(": ")
                        .append(names.isEmpty() ? "[]" : names);
            }
            builder.append("\n\n");
        }

        Map<String, Object> capacity = data.get("capacity") instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        builder.append("Capacity: ").append(capacity.get("used")).append("/")
                .append(capacity.get("max")).append(" subagents in use.");
        builder.append("\n\n").append(renderRows("Live subagents", data.get("live_subagents")));
        builder.append("\n\n").append(renderRows("Closed subagents (resumable)", data.get("closed_subagents")));
        return builder.toString();
    }

    private static String renderRows(String title, Object rowsRaw) {
        List<?> rows = rowsRaw instanceof Collection<?> collection ? new ArrayList<>(collection) : List.of();
        if (rows.isEmpty()) {
            return title + ": none";
        }
        StringBuilder builder = new StringBuilder(title).append(":");
        for (Object row : rows) {
            builder.append("\n- ").append(renderRow(row));
        }
        return builder.toString();
    }

    private static String renderRow(Object row) {
        if (!(row instanceof Map<?, ?> map)) {
            return String.valueOf(row);
        }
        StringBuilder builder = new StringBuilder();
        for (String key : ROW_KEYS) {
            if (builder.length() > 0) {
                builder.append(" | ");
            }
            Object value = map.get(key);
            builder.append(key).append(": ").append(value == null ? "" : value);
        }
        return builder.toString();
    }

    /** Row fields rendered into the list text, in the order the Python renderer uses. */
    private static final List<String> ROW_KEYS = List.of(
            "subagent_id",
            "display_name",
            "subagent_type",
            "role",
            "status",
            "turn_outcome",
            "closed_reason",
            "error",
            "task_description"
    );
}

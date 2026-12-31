/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Blocks until subagents reach a final status and returns their aggregated results.
 *
 * <p>Mirrors Python's {@code SubagentWaitTool} in
 * {@code openjiuwen/harness/tools/subagent/subagent_tools.py}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentWaitTool extends AbstractHarnessTool {

    private final DeepAgent parentAgent;
    private final String language;

    /**
     * Creates a wait tool.
     *
     * @param card tool card carrying the description and schema from the metadata registry
     * @param parentAgent parent DeepAgent owning the subagent runtime
     * @param language language used for metadata lookup
     */
    public SubagentWaitTool(ToolCard card, DeepAgent parentAgent, String language) {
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

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        AgentSessionApi session = SubagentTools.requireSession(kwargs);
        SubagentControl control = SubagentControlRegistry.getControl(parentAgent, session);

        List<String> subagentIds = SubagentTools.parseSubagentIds(inputs);
        if (subagentIds.isEmpty()) {
            throw SubagentTools.invalidArgument("'subagent_ids' must be a non-empty list");
        }
        long timeoutMs = SubagentTools.parseTimeoutMs(inputs);

        WaitResult result = control.waitFor(subagentIds, timeoutMs);
        for (String subagentId : subagentIds) {
            control.emitStatusUpdate(subagentId, session);
        }

        Map<String, String> statuses = new LinkedHashMap<>();
        for (Map.Entry<String, SubagentStatus> entry : result.statuses().entrySet()) {
            SubagentStatus status = entry.getValue();
            statuses.put(entry.getKey(),
                    status == null || status.kind() == null ? "" : status.kind().wireName());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("statuses", statuses);
        data.put("results", new LinkedHashMap<>(result.results()));
        data.put("output_files", new LinkedHashMap<>(result.outputFiles()));
        data.put("timed_out", result.timedOut());
        return ToolOutput.success(data);
    }

    /**
     * Renders each waited subagent as its own section, mirroring Python's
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
        Map<String, Object> statuses = data.get("statuses") instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        Map<String, Object> results = data.get("results") instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        Map<String, Object> outputFiles = data.get("output_files") instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();

        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, Object> entry : statuses.entrySet()) {
            if (builder.length() > 0) {
                builder.append("\n\n");
            }
            String subagentId = entry.getKey();
            builder.append("subagent_id: ").append(subagentId)
                    .append(" | status: ").append(entry.getValue())
                    .append(" | output_file: ").append(outputFiles.get(subagentId))
                    .append("\nresult:\n");
            Object result = results.get(subagentId);
            builder.append(result == null || String.valueOf(result).isEmpty() ? "(no result)" : result);
        }
        if (Boolean.TRUE.equals(data.get("timed_out"))) {
            if (builder.length() > 0) {
                builder.append("\n\n");
            }
            builder.append("Timed out before every subagent reached a final status.");
        }
        return builder.toString();
    }
}

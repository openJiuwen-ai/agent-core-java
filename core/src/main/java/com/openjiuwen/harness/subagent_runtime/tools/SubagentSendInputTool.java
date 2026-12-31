/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.events.SubagentStatusEvents;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sends follow-up input to an existing subagent instance.
 *
 * <p>Mirrors Python's {@code SubagentSendInputTool} in
 * {@code openjiuwen/harness/tools/subagent/subagent_tools.py}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentSendInputTool extends AbstractHarnessTool {

    private final DeepAgent parentAgent;
    private final String language;

    /**
     * Creates a send-input tool.
     *
     * @param card tool card carrying the description and schema from the metadata registry
     * @param parentAgent parent DeepAgent owning the subagent runtime
     * @param language language used for metadata lookup
     */
    public SubagentSendInputTool(ToolCard card, DeepAgent parentAgent, String language) {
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
        Map<String, Object> payload = inputs == null ? Map.of() : inputs;
        AgentSessionApi session = SubagentTools.requireSession(kwargs);
        SubagentControl control = SubagentControlRegistry.getControl(parentAgent, session);

        Object rawSubagentId = payload.get("subagent_id");
        if (!(rawSubagentId instanceof String subagentId) || subagentId.isEmpty()) {
            throw SubagentTools.invalidArgument("'subagent_id' is required");
        }
        Object rawQuery = payload.get("query");
        if (!(rawQuery instanceof String query) || query.isBlank()) {
            throw SubagentTools.invalidArgument("'query' is required");
        }
        Object rawInterrupt = payload.get("interrupt");
        boolean interrupt = false;
        if (rawInterrupt != null) {
            if (!(rawInterrupt instanceof Boolean bool)) {
                throw SubagentTools.invalidArgument("'interrupt' must be a boolean");
            }
            interrupt = bool;
        }

        String taskId = control.sendInput(subagentId, query, interrupt);
        control.emitStatusUpdate(subagentId, session);
        Map<String, Object> view = SubagentStatusEvents.mapStatusToView(control.getStatus(subagentId));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("subagent_id", subagentId);
        data.put("task_id", taskId);
        data.put("status", view.get("status"));
        return ToolOutput.success(data);
    }
}

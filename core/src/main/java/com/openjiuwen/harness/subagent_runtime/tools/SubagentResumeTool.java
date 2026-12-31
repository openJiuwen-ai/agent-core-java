/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.prompts.tools.SubagentToolsPromptToolProviders;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.events.SubagentStatusEvents;
import com.openjiuwen.harness.subagent_runtime.model.ResumeResult;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Restores a closed or evicted subagent from the checkpointer without enqueueing work.
 *
 * <p>Mirrors Python's {@code SubagentResumeTool} in
 * {@code openjiuwen/harness/tools/subagent/subagent_tools.py}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentResumeTool extends AbstractHarnessTool {

    private static final String VIEW_STATUS_IDLE = "idle";

    private final DeepAgent parentAgent;
    private final String language;

    /**
     * Creates a resume tool.
     *
     * @param card tool card carrying the description and schema from the metadata registry
     * @param parentAgent parent DeepAgent owning the subagent runtime
     * @param language language used for metadata lookup and idle guidance
     */
    public SubagentResumeTool(ToolCard card, DeepAgent parentAgent, String language) {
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

        ResumeResult result = control.resume(subagentId);
        control.emitStatusUpdate(subagentId, session);

        Map<String, Object> view = SubagentStatusEvents.mapStatusToView(result.status());
        Object status = view.get("status");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("subagent_id", subagentId);
        data.put("status", status);
        data.put("turn_outcome", view.get("turn_outcome"));
        data.put("restored", result.restored());
        if (result.message() != null && !result.message().isEmpty()) {
            data.put("message", result.message());
        }
        if (VIEW_STATUS_IDLE.equals(status)) {
            // The restored instance stays idle; spell out that the previous turn outcome is not the
            // effect of this call so the model does not treat the resumption as a new task.
            String guidance = SubagentToolsPromptToolProviders.getSubagentResumeIdleMessage(language);
            String existing = result.message();
            data.put("message", existing == null || existing.isEmpty()
                    ? guidance : existing + "\n" + guidance);
        }
        return ToolOutput.success(data);
    }
}

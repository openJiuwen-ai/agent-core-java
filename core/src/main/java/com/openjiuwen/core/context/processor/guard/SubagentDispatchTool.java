/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;

/**
 * Capability interface for tools that dispatch work to a sub-agent (FEAT-070).
 *
 * <p>A generic dispatch tool (e.g. the deep-agent task tool) is shared by all
 * sub-agents, so its own card cannot carry a per-sub-agent trust declaration.
 * The guard pipeline probes the resolved tool instance with this interface to
 * learn which sub-agent the call actually dispatched to, then reads that
 * sub-agent's {@code AgentCard.trusted}. Parameter-format knowledge stays
 * inside the implementing tool; the framework never imports it.</p>
 *
 * <p>Deliberately independent from the {@code Tool} base class: guarding is
 * an inquiry protocol of the protection domain, not a concern of the tool
 * execution hierarchy. Probing uses {@code instanceof}, the standard Java
 * capability-interface pattern.</p>
 *
 * @since 2026-12-04
 */
public interface SubagentDispatchTool {
    /**
     * Resolves the sub-agent name actually dispatched by this call.
     *
     * @param toolCall the originating tool call carrying id, name, and arguments
     * @return sub-agent name, or {@code null} when the call cannot be resolved
     *         (the guard then falls back to the tool's own card declaration)
     */
    String resolveSubagentName(ToolCall toolCall);
}

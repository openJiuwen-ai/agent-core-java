/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.util.List;

/**
 * Builds the master and worker agents.
 *
 * <p>Hosts override this port to reuse their own rails, prompts and tool sets.
 * The default implementation builds harness agents from configuration.</p>
 *
 * @since 0.1.17
 */
public interface AgentFactoryPort {

    /**
     * Build the long-lived master agent.
     *
     * @param agentId stable agent id
     * @return a master agent without execution tools
     */
    DeepAgent createMasterAgent(String agentId);

    /**
     * List the read-only tools the Master may run itself.
     *
     * <p>The service wraps every returned tool in its execution guard before
     * registering it, and refuses to start when a tool name is not on the guard's
     * whitelist. The default returns no tools, which leaves the Master a pure
     * controller for hosts that do not opt in.</p>
     *
     * @return tools the Master may execute, possibly empty
     */
    default List<Tool> createMasterExecutionTools() {
        return List.of();
    }

    /**
     * Build the master agent knowing which execution tools will be registered on it.
     *
     * <p>The list lets a host keep its system prompt consistent with the tool set,
     * for example by describing only the tools that really exist. The default
     * ignores the list and delegates to {@link #createMasterAgent(String)}.</p>
     *
     * @param agentId stable agent id
     * @param executionTools tools the service registers after this call
     * @return a master agent without the execution tools registered
     */
    default DeepAgent createMasterAgent(String agentId, List<Tool> executionTools) {
        return createMasterAgent(agentId);
    }

    /**
     * Build one worker agent.
     *
     * @param spec worker description
     * @return a worker agent with the tools allowed for that worker
     */
    DeepAgent createWorkerAgent(WorkerSpec spec);
}

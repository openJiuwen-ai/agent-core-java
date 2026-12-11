/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.superagent.api.spi.AgentFactoryPort;
import com.openjiuwen.harness.workspace.Workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the two tiers of the demo as {@link DeepAgent}s.
 *
 * <p>The runtime owns the control flow and registers the tools that make the tiers what they
 * are: the Master's control tools and the Worker's command tools. The factory only decides
 * which agent each tier runs on, which model it uses and which extra tools a Worker gets.</p>
 */
final class SuperAgentFactoryPort implements AgentFactoryPort {

    private static final String LANGUAGE = "cn";
    private static final int MASTER_MAX_ITERATIONS = 12;
    private static final int WORKER_MAX_ITERATIONS = 24;

    /** How one tier gets its model: a real model configuration or a scripted model object. */
    @FunctionalInterface
    interface ModelSetup {
        /**
         * Add the model to an agent configuration under construction.
         *
         * @param builder the configuration builder
         */
        void applyTo(DeepAgentConfig.DeepAgentConfigBuilder builder);
    }

    private final ModelSetup masterModel;
    private final ModelSetup workerModel;
    private final Path masterWorkspace;

    /**
     * Create the factory.
     *
     * @param masterModel model of the Master
     * @param workerModel model of every Worker
     * @param masterWorkspace workspace the Master agent is bound to
     */
    SuperAgentFactoryPort(ModelSetup masterModel, ModelSetup workerModel, Path masterWorkspace) {
        this.masterModel = masterModel;
        this.workerModel = workerModel;
        this.masterWorkspace = masterWorkspace;
    }

    /**
     * A setup that builds a real model from the demo configuration.
     *
     * @param modelParameters model parameters such as the model name and temperature
     * @param backend backend settings such as the provider, endpoint and API key
     * @return a setup applying both maps
     */
    static ModelSetup realModel(Map<String, Object> modelParameters, Map<String, Object> backend) {
        return builder -> builder.model(new LinkedHashMap<>(modelParameters))
                .backend(new LinkedHashMap<>(backend));
    }

    /** Build the Master without execution tools. */
    @Override
    public DeepAgent createMasterAgent(String agentId) {
        return createMasterAgent(agentId, List.of());
    }

    /**
     * Build the Master. It stays a pure controller; the only execution capability it
     * can get is the demo's whitelisted {@code read_file} tool, which the service wraps
     * in the execution guard (sensitive-path check and DLP redaction) before registering.
     */
    @Override
    public DeepAgent createMasterAgent(String agentId, List<Tool> executionTools) {
        DeepAgent agent = build(agentId, "Super Agent Master of the demo",
                DemoPrompts.master(!executionTools.isEmpty()), masterWorkspace, masterModel,
                MASTER_MAX_ITERATIONS);
        for (String toolName : new ArrayList<>(agent.getTools().keySet())) {
            agent.unregisterTool(toolName);
        }
        return agent;
    }

    /**
     * The read-only tool the Master may run itself inside a user turn. The service
     * refuses to start when a name is not on the guard's whitelist; {@code read_file}
     * is on it.
     */
    @Override
    public List<Tool> createMasterExecutionTools() {
        return List.of(DemoMasterTools.readFile(masterWorkspace, "master-" + System.nanoTime()));
    }

    /**
     * Build one Worker on the workspace the Master chose for it, plus the demo's own tool.
     */
    @Override
    public DeepAgent createWorkerAgent(WorkerSpec spec) {
        DeepAgent agent = build(spec.workerId(), spec.title(), DemoPrompts.WORKER, spec.workspace(),
                workerModel, WORKER_MAX_ITERATIONS);
        agent.registerHarnessTool(WorkspaceTools.listWorkspaceFiles(spec.workspace(),
                spec.workerId() + "-" + System.nanoTime()));
        return agent;
    }

    private static DeepAgent build(String agentId, String description, String systemPrompt, Path workspace,
            ModelSetup modelSetup, int maxIterations) {
        DeepAgentConfig.DeepAgentConfigBuilder builder = DeepAgentConfig.builder()
                .systemPrompt(systemPrompt)
                .maxIterations(maxIterations)
                .language(LANGUAGE)
                .workspacePath(workspace.toString())
                .tools(new ArrayList<>())
                .mcps(new ArrayList<>())
                .subagents(new ArrayList<>())
                .enableSkillDiscovery(false)
                // The task loop is what drives the rounds of a turn, so it stays on; planning
                // and subagents are not needed because the runtime drives the tiers itself.
                .enableTaskLoop(true)
                .enableTaskPlanning(false)
                .addGeneralPurposeAgent(false)
                .restrictToWorkDir(true);
        modelSetup.applyTo(builder);
        AgentCard card = AgentCard.builder().id(agentId).name(agentId).description(description).build();
        Workspace agentWorkspace = Workspace.builder().rootPath(workspace.toString()).language(LANGUAGE).build();
        return HarnessFactory.createDeepAgent(card, builder.build(), agentWorkspace);
    }
}

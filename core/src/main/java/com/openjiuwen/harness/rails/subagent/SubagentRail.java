/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.subagent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.prompts.sections.SessionToolsSection;
import com.openjiuwen.harness.prompts.sections.SubagentToolsSection;
import com.openjiuwen.harness.prompts.sections.TaskToolSection;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.schema.DeepAgentConfig;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.tools.SubagentTools;
import com.openjiuwen.harness.tools.subagent.SessionTools;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rail that registers task or session delegation metadata for subagents.
 *
 * <p>Mirrors Python's {@code SubagentRail} in
 * {@code openjiuwen/harness/rails/subagent/subagent_rail.py}.</p>
 */
public class SubagentRail extends DeepAgentRail {

    private static final Map<String, String> KNOWN_AGENT_TOOLS = Map.of(
            "explore_agent", "bash, glob, grep, list_files, read_file",
            "plan_agent", "bash, glob, grep, list_files, read_file"
    );

    private final boolean enableAsyncSubagent;
    private final boolean enableSubagentRuntime;
    private final Set<String> registeredToolNames = new LinkedHashSet<>();
    private List<Tool> registeredTools = new ArrayList<>();
    private SessionTools.SessionToolkit toolkit;
    private String availableAgentsDescription = "";
    private String language = "cn";

    public SubagentRail() {
        this(false);
    }

    public SubagentRail(boolean enableAsyncSubagent) {
        this(enableAsyncSubagent, false);
    }

    /**
     * Creates a rail in the explicitly selected delegation mode.
     *
     * <p>Runtime mode wins over async mode when both flags are set, mirroring Python's
     * {@code _runtime_mode} precedence.</p>
     *
     * @param enableAsyncSubagent whether the deprecated async session tools are used
     * @param enableSubagentRuntime whether the runtime {@code subagent_*} tools are used
     * @since 0.1.19
     */
    public SubagentRail(boolean enableAsyncSubagent, boolean enableSubagentRuntime) {
        setPriority(95);
        this.enableAsyncSubagent = enableAsyncSubagent;
        this.enableSubagentRuntime = enableSubagentRuntime;
    }

    @Override
    public void init(DeepAgent agent) {
        super.init(agent);
        if (agent == null || agent.deepConfig() == null || agent.getSubagents().isEmpty()) {
            return;
        }
        language = agent.deepConfig().getLanguage();
        availableAgentsDescription = buildAvailableAgentsDescription(new ArrayList<>(agent.getSubagents().values()));
        registeredToolNames.clear();
        if (enableSubagentRuntime) {
            toolkit = null;
            registeredTools = registerRuntimeTools(agent);
            return;
        }
        if (enableAsyncSubagent) {
            toolkit = new EmptySessionToolkit();
            // DeepAgent.setSessionToolkit only accepts harness.tools.SessionToolkit.
            agent.setSessionToolkit(new com.openjiuwen.harness.tools.SessionToolkit());
            registeredToolNames.add("sessions_list");
            registeredToolNames.add("sessions_spawn");
            registeredToolNames.add("sessions_cancel");
        } else {
            toolkit = null;
            registeredToolNames.add("task_tool");
        }
    }

    /**
     * Builds and registers the six runtime subagent tools on the agent.
     *
     * @param agent agent owning the subagent registry
     * @return the registered tools, in declaration order
     */
    private List<Tool> registerRuntimeTools(DeepAgent agent) {
        String agentId = agent.getCard() == null ? null : agent.getCard().getId();
        List<Tool> toolList = SubagentTools.buildSubagentTools(agent, language,
                availableAgentsDescription, agentId, null);
        for (Tool tool : toolList) {
            agent.registerTool(tool);
            if (tool.getCard() != null && tool.getCard().getName() != null) {
                registeredToolNames.add(tool.getCard().getName());
            }
        }
        return new ArrayList<>(toolList);
    }

    @Override
    public void uninit(DeepAgent agent) {
        registeredToolNames.clear();
        availableAgentsDescription = "";
        if (agent != null && enableAsyncSubagent) {
            agent.setSessionToolkit(null);
        }
        toolkit = null;
        if (enableSubagentRuntime) {
            for (Tool tool : registeredTools) {
                if (agent != null && tool.getCard() != null) {
                    agent.unregisterTool(tool.getCard().getName());
                }
            }
            registeredTools = new ArrayList<>();
            SubagentControlRegistry.releaseAll(agent, "rail_uninit");
        }
    }

    @Override
    public void beforeModelCall(CallbackContext ctx) {
        if (registeredToolNames.isEmpty()) {
            return;
        }
        String resolvedLanguage = String.valueOf(ctx.getValues().getOrDefault("language", language));
        if (enableSubagentRuntime) {
            ctx.put("subagent_tools_section", SubagentToolsSection.buildSubagentToolsSection(resolvedLanguage));
        } else if (enableAsyncSubagent) {
            ctx.put("session_tools_section", SessionToolsSection.buildSessionToolsSection(resolvedLanguage));
        } else {
            ctx.put("task_tool_section", TaskToolSection.buildTaskSection(resolvedLanguage));
        }
        ctx.put("available_agents", availableAgentsDescription);
        ctx.put("subagent_tool_names", new ArrayList<>(registeredToolNames));
    }

    public boolean isEnableAsyncSubagent() {
        return enableAsyncSubagent;
    }

    /**
     * Reports whether the runtime delegation mode is active.
     *
     * @return {@code true} when the six {@code subagent_*} tools are registered
     * @since 0.1.19
     */
    public boolean isEnableSubagentRuntime() {
        return enableSubagentRuntime;
    }

    public Set<String> getRegisteredToolNames() {
        return new LinkedHashSet<>(registeredToolNames);
    }

    public String getAvailableAgentsDescription() {
        return availableAgentsDescription;
    }

    public String buildAvailableAgentsDescription(List<?> subagents) {
        if (subagents == null || subagents.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (Object spec : subagents) {
            String name = extractAgentName(spec);
            String description = extractAgentDescription(spec);
            String tools = extractAgentTools(spec, name);
            lines.add("- " + name + ": " + description + " (Tools: " + tools + ")");
        }
        return String.join("\n", lines);
    }

    private String extractAgentName(Object spec) {
        if (spec instanceof com.openjiuwen.harness.subagents.SubAgentConfig subAgentSpec) {
            if (subAgentSpec.getAgentCard() != null && subAgentSpec.getAgentCard().getName() != null) {
                return subAgentSpec.getAgentCard().getName();
            }
            return "general-purpose";
        }
        if (spec instanceof DeepAgentConfig.SubAgentConfig subAgentSpec) {
            if (subAgentSpec.getAgentCard() != null && subAgentSpec.getAgentCard().getName() != null) {
                return subAgentSpec.getAgentCard().getName();
            }
            return "general-purpose";
        }
        if (spec instanceof DeepAgent agent && agent.getCard() != null && agent.getCard().getName() != null) {
            return agent.getCard().getName();
        }
        if (spec == null) {
            return "general-purpose";
        }
        return "general-purpose";
    }

    private String extractAgentDescription(Object spec) {
        if (spec instanceof com.openjiuwen.harness.subagents.SubAgentConfig subAgentSpec) {
            if (subAgentSpec.getAgentCard() != null && subAgentSpec.getAgentCard().getDescription() != null) {
                return subAgentSpec.getAgentCard().getDescription();
            }
            return "DeepAgent instance";
        }
        if (spec instanceof DeepAgentConfig.SubAgentConfig subAgentSpec) {
            if (subAgentSpec.getAgentCard() != null && subAgentSpec.getAgentCard().getDescription() != null) {
                return subAgentSpec.getAgentCard().getDescription();
            }
            return "DeepAgent instance";
        }
        if (spec instanceof DeepAgent agent && agent.getCard() != null && agent.getCard().getDescription() != null) {
            return agent.getCard().getDescription();
        }
        if (spec == null) {
            return "DeepAgent instance";
        }
        return "DeepAgent instance";
    }

    private String extractAgentTools(Object spec, String agentName) {
        List<?> configuredTools = null;
        if (spec instanceof com.openjiuwen.harness.subagents.SubAgentConfig subAgentSpec) {
            configuredTools = subAgentSpec.getTools();
        } else if (spec instanceof DeepAgentConfig.SubAgentConfig subAgentSpec) {
            configuredTools = subAgentSpec.getTools();
        }
        if (configuredTools != null && !configuredTools.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Object tool : configuredTools) {
                if (tool instanceof Tool toolInstance && toolInstance.getCard() != null
                        && toolInstance.getCard().getName() != null) {
                    names.add(toolInstance.getCard().getName());
                }
            }
            if (!names.isEmpty()) {
                return String.join(", ", names);
            }
        }
        if (spec instanceof DeepAgent agent && !agent.getTools().isEmpty()) {
            return String.join(", ", agent.getTools().keySet());
        }
        return KNOWN_AGENT_TOOLS.getOrDefault(agentName, "All tools");
    }

    private static final class EmptySessionToolkit implements SessionTools.SessionToolkit {
        @Override
        public List<SessionTools.SessionTaskRow> listTasks(Map<String, Object> kwargs) {
            return List.of();
        }

        @Override
        public Map<String, Object> cancelTask(String taskId, Map<String, Object> kwargs) {
            return Map.of("task_id", taskId == null ? "" : taskId, "status", "cancelled");
        }

        @Override
        public Map<String, Object> spawnTask(
                String title,
                String prompt,
                Map<String, Object> options,
                Map<String, Object> kwargs
        ) {
            return Map.of(
                    "title", title == null ? "" : title,
                    "prompt", prompt == null ? "" : prompt,
                    "status", "pending"
            );
        }
    }
}

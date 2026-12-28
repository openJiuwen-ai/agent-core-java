/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.rails;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.DeepAgentConfig;
import com.openjiuwen.harness.tools.FilesystemTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mirrors Python's {@code tests/unit_tests/harness/test_filesystem_rail.py}.
 */
class SysOperationRailPythonParityTest {

    @TempDir
    private Path workspace;

    @Test
    void sysOperationRailRegistersBaseTools() {
        withRail("test_sys_operation_rail_base_tools", new SysOperationRail(), true, agent -> {
            Set<String> toolNames = toolNames(agent.getAbilityManager());

            assertThat(toolNames).contains("read_file", "write_file", "edit_file", "glob", "list_files", "grep", "bash");
            if (isWindows()) {
                assertThat(toolNames).contains("powershell");
            } else {
                assertThat(toolNames).doesNotContain("powershell");
            }
            assertThat(toolNames)
                    .doesNotContain("code", "audio_transcription", "audio_question_answering", "audio_metadata",
                            "image_ocr", "visual_question_answering");
        });
    }

    @Test
    void sysOperationRailReadOnly() {
        withRail("test_sys_operation_rail_read_only", new SysOperationRail(false, true), true, agent -> {
            Set<String> toolNames = toolNames(agent.getAbilityManager());

            assertThat(toolNames).contains("read_file", "glob", "list_files", "grep", "bash");
            assertThat(toolNames).doesNotContain("write_file", "edit_file", "code");
        });
    }

    @Test
    void sysOperationRailWithCodeTool() {
        withRail("test_sys_operation_rail_with_code_tool", new SysOperationRail(true, false), true, agent ->
                assertThat(toolNames(agent.getAbilityManager())).contains("code"));
    }

    @Test
    void sysOperationRailAppliesReadImageMultimodalConfig() {
        SysOperationRail rail = new SysOperationRail();
        withRail("test_sys_operation_rail_read_image_multimodal_config", rail, false, agent -> {
            Tool readTool = rail.getTools().stream()
                    .filter(FilesystemTools.ReadFileTool.class::isInstance)
                    .findFirst()
                    .orElseThrow();

            assertThat(((FilesystemTools.ReadFileTool) readTool).isEnableImageMultimodal()).isFalse();
        });
    }

    @Test
    void sysOperationRailIsolatesToolInstancesOfAgentsSharingCardId() {
        Runner.start().toCompletableFuture().join();
        String cardId = "test_sys_operation_rail_shared_card";
        SysOperationCard card = new SysOperationCard(cardId, OperationMode.LOCAL, new LocalWorkConfig());
        Runner.resourceMgr().addSysOperation(card);
        SysOperation sysOperation = Runner.resourceMgr().getSysOperation(card.getId());
        SysOperationRail firstRail = new SysOperationRail();
        SysOperationRail secondRail = new SysOperationRail();
        firstRail.setSysOperation(sysOperation);
        secondRail.setSysOperation(sysOperation);
        DeepAgent first = configuredAgent("harness-deep-agent", true);
        DeepAgent second = configuredAgent("harness-deep-agent", true);

        try {
            firstRail.init(first);
            secondRail.init(second);
            Set<String> firstIds = toolIds(firstRail);
            Set<String> secondIds = toolIds(secondRail);
            assertThat(firstIds).isNotEmpty().doesNotContainAnyElementsOf(secondIds);
            for (String id : secondIds) {
                assertThat(Runner.resourceMgr().getTool(id)).as("second agent tool %s", id).isNotNull();
            }

            firstRail.uninit(first);

            for (String id : secondIds) {
                assertThat(Runner.resourceMgr().getTool(id)).as("surviving tool %s", id).isNotNull();
            }
            for (String id : firstIds) {
                assertThat(Runner.resourceMgr().getTool(id)).as("removed tool %s", id).isNull();
            }
        } finally {
            firstRail.uninit(first);
            secondRail.uninit(second);
            Runner.resourceMgr().removeSysOperation(cardId);
            Runner.stop().toCompletableFuture().join();
        }
    }

    private DeepAgent configuredAgent(String cardId, boolean enableReadImageMultimodal) {
        DeepAgent agent = new DeepAgent(new AgentCard(cardId, cardId, "test agent"));
        DeepAgentConfig config = new DeepAgentConfig();
        config.setLanguage("en");
        config.setWorkspace(workspace.toString());
        config.setEnableReadImageMultimodal(enableReadImageMultimodal);
        agent.configure(config);
        return agent;
    }

    private static Set<String> toolIds(SysOperationRail rail) {
        return rail.getTools().stream()
                .map(tool -> tool.getCard().getId())
                .collect(Collectors.toSet());
    }

    private void withRail(String cardId, SysOperationRail rail, boolean enableReadImageMultimodal, RailAssertion assertion) {
        Runner.start().toCompletableFuture().join();
        SysOperationCard card = new SysOperationCard(cardId, OperationMode.LOCAL, new LocalWorkConfig());
        Runner.resourceMgr().addSysOperation(card);
        SysOperation sysOperation = Runner.resourceMgr().getSysOperation(card.getId());
        rail.setSysOperation(sysOperation);
        DeepAgent agent = new DeepAgent(new AgentCard(cardId + "_agent", cardId + "_agent", "test agent"));
        DeepAgentConfig config = new DeepAgentConfig();
        config.setLanguage("en");
        config.setWorkspace(workspace.toString());
        config.setEnableReadImageMultimodal(enableReadImageMultimodal);
        agent.configure(config);

        try {
            rail.init(agent);
            assertion.verify(agent);
        } finally {
            rail.uninit(agent);
            Runner.resourceMgr().removeSysOperation(card.getId());
            Runner.stop().toCompletableFuture().join();
        }
    }

    private static Set<String> toolNames(AbilityManager abilityManager) {
        return abilityManager.getTools().values().stream()
                .map(card -> card.getName())
                .collect(Collectors.toSet());
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    @FunctionalInterface
    private interface RailAssertion {
        void verify(DeepAgent agent);
    }
}

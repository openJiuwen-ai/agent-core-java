/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.deepagents;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.harness_config.HarnessConfig;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Verifies that DeepAgent factory configuration remains compatible with existing YAML and Java entry points.
 */
class DeepAgentsFactoryCompatibilityTest {
    @TempDir
    Path tempDir;

    @Test
    void factoryShouldCreateDefaultAgent() {
        DeepAgentsFactory factory = new DeepAgentsFactory();
        DeepAgent agent = factory.createDeepAgent();

        assertThat(agent.getCard().getName()).isEqualTo("deep_agent");
    }

    @Test
    void factoryShouldAcceptDeepAgentConfig() {
        DeepAgentsFactory factory = new DeepAgentsFactory();
        DeepAgent agent =
            factory.createDeepAgent(DeepAgentConfig.builder().systemPrompt("Hi").workspacePath("./x").build());

        assertThat(agent.getConfig().getSystemPrompt()).isEqualTo("Hi");
    }

    @Test
    void factoryShouldReadStreamIdleTimeoutFromYaml() throws Exception {
        Path configPath = tempDir.resolve("stream-idle.yaml");
        Files.writeString(configPath, """
                schema_version: harness_config.v0.1
                model:
                  model: test-model
                backend:
                  client_provider: openai
                  api_key: test-key
                  api_base: http://127.0.0.1:1/v1
                  timeout: 120
                  stream_idle_seconds: 300
                """);

        DeepAgent agent = new DeepAgentsFactory().createDeepAgent(configPath);

        assertThat(agent.getAgent().getConfig()).isInstanceOf(ReActAgentConfig.class);
        Object runtime = agent.getAgent().getConfig();
        if (runtime instanceof ReActAgentConfig runtimeConfig) {
            assertThat(runtimeConfig.getModelClientConfig().getStreamIdleSeconds()).isEqualTo(300.0D);
        }
    }

    @Test
    void factoryShouldAcceptHarnessConfigPathAndModel() throws Exception {
        Path configPath = tempDir.resolve("factory.yaml");
        Files.writeString(configPath, """
                schema_version: harness_config.v0.1
                name: Factory Agent
                prompts:
                  sections:
                    - name: identity
                      content: factory prompt
                """);

        DeepAgentsFactory factory = new DeepAgentsFactory();
        DeepAgent fromPath = factory.createDeepAgent(configPath);
        DeepAgent fromString = factory.createDeepAgent(configPath.toString());
        DeepAgent fromModel = factory.createDeepAgent(HarnessConfig.builder().name("Model Factory Agent")
                .prompts(HarnessConfig.PromptsSchema.builder().sections(List
                        .of(HarnessConfig.SectionSchema.builder().name("identity").content("inline prompt").build()))
                        .build())
                .build());

        assertThat(fromPath.getCard().getName()).isEqualTo("Factory Agent");
        assertThat(fromString.getConfig().getSystemPrompt()).isEqualTo("factory prompt");
        assertThat(fromModel.getCard().getName()).isEqualTo("Model Factory Agent");
    }
}

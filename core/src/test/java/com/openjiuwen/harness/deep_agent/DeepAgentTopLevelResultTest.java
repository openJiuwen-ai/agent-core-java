/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.deep_agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The outer task loop must not append the whole result package when the inner round already
 * forwarded its answer; failure, error, interrupt and cancellation shapes still go out.
 *
 * @since 0.1.19
 */
class DeepAgentTopLevelResultTest {

    private static final String INTERACTION_TYPE = "__interaction__";

    @TempDir
    private Path tempDir;

    private DeepAgent agent;

    @AfterEach
    void shutdownAgent() {
        if (agent != null) {
            agent.shutdown();
        }
    }

    @Test
    void stream_innerAnswerForwarded_doesNotAppendTopLevelResultPackage() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema("controller_output", 0, Map.of("output", "chunk-0")),
                answerFrame()));
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream();

        assertThat(innerForwardedAnswerCount(chunks)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isZero();
    }

    @Test
    void stream_innerWithoutAnswer_keepsTopLevelResultPackage() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema("controller_output", 0, Map.of("output", "chunk-0"))));
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream();

        assertThat(innerForwardedAnswerCount(chunks)).isZero();
        assertThat(topLevelPackageCount(chunks)).isEqualTo(1);
    }

    @Test
    void stream_innerAnswerWithFailure_keepsTopLevelResultPackage() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                answerFrame(),
                new OutputSchema("controller_output", 1, Map.of(
                        "output", "model retries exhausted",
                        "result_type", "error",
                        "failure", Map.of("code", "MODEL_ERROR")))));
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream();

        assertThat(innerForwardedAnswerCount(chunks)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isEqualTo(1);
    }

    @Test
    void stream_innerInteraction_doesNotDuplicateInterrupt() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema(INTERACTION_TYPE, 0, Map.of("question", "confirm?"))));
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream();

        assertThat(frameCount(chunks, INTERACTION_TYPE)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isZero();
    }

    private static OutputSchema answerFrame() {
        return new OutputSchema("answer", 0, Map.of(
                "output", Map.of("output", "final", "result_type", "answer"),
                "result_type", "answer"));
    }

    private List<Object> runStream() {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("query", "hello");
        request.put("conversation_id", "top-level-result-" + UUID.randomUUID());
        List<Object> chunks = new ArrayList<>();
        agent.stream(request, null, List.of(StreamMode.OUTPUT)).forEachRemaining(chunks::add);
        return chunks;
    }

    private DeepAgent newTaskLoopAgent(ReActAgent inner) {
        DeepAgent configured = new DeepAgent(card(), DeepAgentConfig.builder()
                .enableTaskLoop(true)
                .maxIterations(1)
                .completionTimeout(5.0)
                .workspacePath(tempDir.toString())
                .build(), null);
        configured.setReactAgent(inner, true);
        return configured;
    }

    private static AgentCard card() {
        String id = "top-level-result-" + UUID.randomUUID().toString().replace("-", "");
        return AgentCard.builder().id(id).name(id).description("top level result package").build();
    }

    private static int frameCount(List<Object> chunks, String type) {
        int count = 0;
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema && type.equals(schema.getType())) {
                count++;
            }
        }
        return count;
    }

    private static int innerForwardedAnswerCount(List<Object> chunks) {
        int count = 0;
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema && "answer".equals(schema.getType())
                    && !isTopLevelPackage(schema)) {
                count++;
            }
        }
        return count;
    }

    private static int topLevelPackageCount(List<Object> chunks) {
        int count = 0;
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema && isTopLevelPackage(schema)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isTopLevelPackage(OutputSchema schema) {
        return schema.getPayload() instanceof Map<?, ?> payload
                && payload.get("output") instanceof Map<?, ?> output
                && "deep_agent_result".equals(output.get("type"));
    }

    private static final class ScriptedStreamAgent extends ReActAgent {
        private final List<OutputSchema> chunks;

        private ScriptedStreamAgent(AgentCard agentCard, List<OutputSchema> chunks) {
            super(agentCard);
            this.chunks = chunks;
        }

        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return new ArrayList<Object>(chunks).iterator();
        }

        @Override
        public Object invoke(Object inputs, AgentSessionApi session) {
            return Map.of("output", "final", "result_type", "answer");
        }
    }
}

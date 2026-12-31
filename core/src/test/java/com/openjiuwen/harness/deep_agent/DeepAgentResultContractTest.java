/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.deep_agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.InteractiveInput;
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
 * Result package contract: a package leaving core carries the caller-facing fields and the failure,
 * error, interrupt and cancellation judgements, never the round execution trajectory. The round
 * result inside core keeps the trajectory for the task loop executor and the rails.
 *
 * @since 0.1.19
 */
class DeepAgentResultContractTest {

    private static final List<String> TRAJECTORY_KEYS = List.of("messages", "tool_calls", "stream_chunks",
            "streamChunks", "chunks", "inner_stream");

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
    void stream_packageWithoutForwardedAnswer_carriesNoTrajectory() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema("controller_output", 0, Map.of("output", "chunk-0")),
                new OutputSchema("controller_output", 1, Map.of(
                        "output", "final",
                        "result_type", "answer",
                        "messages", List.of(Map.of("role", "user", "content", "hi")),
                        "tool_calls", List.of(Map.of("id", "call-1"))))));
        agent = newTaskLoopAgent(inner);

        Map<String, Object> result = packageOf(runStream(Map.of("query", "hello")));

        assertNoTrajectory(result);
        assertThat(result).containsEntry("output", "final").containsEntry("result_type", "answer");
    }

    @Test
    void stream_packageOnFailure_keepsJudgementsAndDropsTrajectory() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                answerFrame(),
                new OutputSchema("controller_output", 1, Map.of(
                        "output", "model retries exhausted",
                        "result_type", "error",
                        "failure", Map.of("code", "MODEL_ERROR"),
                        "messages", List.of(Map.of("role", "user", "content", "hi")),
                        "tool_calls", List.of(Map.of("id", "call-1"))))));
        agent = newTaskLoopAgent(inner);

        Map<String, Object> result = packageOf(runStream(Map.of("query", "hello")));

        assertNoTrajectory(result);
        assertThat(result).containsEntry("result_type", "error").containsKey("failure");
        assertThat(roundOf(result)).containsEntry("result_type", "error").containsKey("failure");
    }

    @Test
    void resume_package_carriesNoTrajectory() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema("controller_output", 0, Map.of(
                        "output", "resumed",
                        "result_type", "answer",
                        "messages", List.of(Map.of("role", "user", "content", "hi")),
                        "tool_calls", List.of(Map.of("id", "call-1"))))));
        agent = newTaskLoopAgent(inner);
        InteractiveInput resume = new InteractiveInput();
        resume.update("confirm", "continue");

        Map<String, Object> result = packageOf(runStream(Map.of("query", resume)));

        TRAJECTORY_KEYS.forEach(key -> assertThat(result).doesNotContainKey(key));
        assertThat(result).containsEntry("output", "resumed");
    }

    @Test
    void singleRoundInvoke_package_carriesNoTrajectory() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of());
        inner.invokeResult = Map.of(
                "output", "final",
                "result_type", "answer",
                "messages", List.of(Map.of("role", "user", "content", "hi")),
                "tool_calls", List.of(Map.of("id", "call-1")),
                "stream_chunks", List.of(Map.of("output", "chunk-0")));
        agent = new DeepAgent(card(), DeepAgentConfig.builder()
                .enableTaskLoop(false)
                .workspacePath(tempDir.toString())
                .build(), null);
        agent.setReactAgent(inner, true);

        Map<String, Object> result = agent.invoke(Map.of("query", "hello",
                "conversation_id", "contract-single-" + UUID.randomUUID()));

        assertThat(result).containsEntry("type", "deep_agent_result").containsEntry("output", "final");
        TRAJECTORY_KEYS.forEach(key -> assertThat(result).doesNotContainKey(key));
    }

    private static OutputSchema answerFrame() {
        return new OutputSchema("answer", 0, Map.of(
                "output", Map.of("output", "final", "result_type", "answer"),
                "result_type", "answer"));
    }

    private static void assertNoTrajectory(Map<String, Object> result) {
        Map<String, Object> round = roundOf(result);
        TRAJECTORY_KEYS.forEach(key -> assertThat(round).doesNotContainKey(key));
        assertThat(result.get("final_result")).isSameAs(round);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> roundOf(Map<String, Object> result) {
        Object rounds = result.get("rounds");
        assertThat(rounds).isInstanceOf(List.class);
        List<Object> list = (List<Object>) rounds;
        assertThat(list).hasSize(1);
        return (Map<String, Object>) list.get(0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> packageOf(List<Object> chunks) {
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema && schema.getPayload() instanceof Map<?, ?> payload
                    && payload.get("output") instanceof Map<?, ?> output
                    && "deep_agent_result".equals(output.get("type"))) {
                return (Map<String, Object>) output;
            }
        }
        throw new AssertionError("no answer frame carrying the deep agent result: " + chunks);
    }

    private List<Object> runStream(Map<String, Object> inputs) {
        Map<String, Object> request = new java.util.LinkedHashMap<>(inputs);
        request.put("conversation_id", "contract-" + UUID.randomUUID());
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
        String id = "result-contract-" + UUID.randomUUID().toString().replace("-", "");
        return AgentCard.builder().id(id).name(id).description("result package contract").build();
    }

    private static final class ScriptedStreamAgent extends ReActAgent {
        private final List<OutputSchema> chunks;

        private Map<String, Object> invokeResult = Map.of("output", "final", "result_type", "answer");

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
            return invokeResult;
        }
    }
}

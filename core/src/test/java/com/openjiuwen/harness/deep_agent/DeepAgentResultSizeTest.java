/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.deep_agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Result package size guard and inner stream collection opt-out.
 *
 * @since 0.1.19
 */
class DeepAgentResultSizeTest {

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
    void enforceResultSizeLimit_withinLimit_keepsTrajectory() {
        Map<String, Object> round = roundWithChunkTrajectory(3, 10);
        Map<String, Object> result = resultWith(round);

        DeepAgent.enforceResultSizeLimit(result);

        assertThat(round).containsKey("stream_chunks");
    }

    @Test
    void enforceResultSizeLimit_oversizedChunks_dropsChunkTrajectoryOnly() {
        Map<String, Object> round = roundWithChunkTrajectory(400, 300);
        round.put("failure", "none");
        round.put("state", List.of("state-1"));
        round.put("interrupt_ids", List.of("interrupt-1"));
        round.put("usage", Map.of("total_tokens", 12));
        Map<String, Object> result = resultWith(round);

        DeepAgent.enforceResultSizeLimit(result);

        assertThat(round).doesNotContainKeys("stream_chunks", "streamChunks", "chunks", "inner_stream");
        assertThat(round).containsEntry("output", "answer").containsEntry("result_type", "answer")
                .containsEntry("failure", "none").containsEntry("state", List.of("state-1"))
                .containsEntry("interrupt_ids", List.of("interrupt-1"))
                .containsEntry("usage", Map.of("total_tokens", 12));
        assertThat(result).containsEntry("output", "answer");
    }

    @Test
    void enforceResultSizeLimit_oversizedMessages_truncatesMessageTrajectory() {
        Map<String, Object> round = new LinkedHashMap<>();
        round.put("output", "answer");
        round.put("result_type", "answer");
        List<Object> messages = new ArrayList<>();
        for (int index = 0; index < 50; index++) {
            messages.add("message-" + index + "-" + "x".repeat(5000));
        }
        round.put("messages", messages);
        round.put("tool_calls", new ArrayList<>(messages));
        Map<String, Object> result = resultWith(round);

        DeepAgent.enforceResultSizeLimit(result);

        List<?> keptMessages = listOf(round, "messages");
        assertThat(keptMessages).hasSize(5);
        assertThat(listOf(round, "tool_calls")).hasSize(5);
        assertThat(String.valueOf(keptMessages.get(0))).startsWith("message-45-");
        assertThat(round).containsEntry("output", "answer");
    }

    private static List<?> listOf(Map<String, Object> round, String key) {
        Object value = round.get(key);
        if (value instanceof List<?> list) {
            return list;
        }
        throw new AssertionError("expected a list for " + key + " but was: " + value);
    }

    @Test
    void stream_explicitCollectInnerStreamFalse_keepsCallerValue() {
        RecordingAgent inner = new RecordingAgent();
        agent = newTaskLoopAgent(inner);
        List<Object> chunks = new ArrayList<>();

        agent.stream(Map.of("query", "hello", "conversation_id", "size-guard-" + UUID.randomUUID(),
                        "_collect_inner_stream", false), null, List.of(StreamMode.OUTPUT))
                .forEachRemaining(chunks::add);

        assertThat(inner.invokeCount.get()).isEqualTo(1);
        assertThat(answerInputs(chunks)).containsEntry("_collect_inner_stream", false);
    }

    private DeepAgent newTaskLoopAgent(Object inner) {
        AgentCard card = AgentCard.builder()
                .id("size-guard-" + UUID.randomUUID().toString().replace("-", ""))
                .name("size-guard")
                .description("result size guard")
                .build();
        DeepAgent configured = new DeepAgent(card, DeepAgentConfig.builder()
                .enableTaskLoop(true)
                .maxIterations(1)
                .completionTimeout(5.0)
                .workspacePath(tempDir.toString())
                .build(), null);
        configured.setReactAgent(inner, true);
        return configured;
    }

    private static Map<String, Object> roundWithChunkTrajectory(int chunkCount, int chunkChars) {
        Map<String, Object> round = new LinkedHashMap<>();
        round.put("status", "completed");
        round.put("round", 1);
        round.put("output", "answer");
        round.put("result_type", "answer");
        List<Object> streamChunks = new ArrayList<>();
        for (int index = 0; index < chunkCount; index++) {
            streamChunks.add(Map.of("type", "controller_output", "data", "x".repeat(chunkChars)));
        }
        round.put("stream_chunks", streamChunks);
        return round;
    }

    private static Map<String, Object> resultWith(Map<String, Object> round) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "deep_agent_result");
        result.put("output", "answer");
        result.put("result_type", "answer");
        result.put("rounds", List.of(round));
        result.put("final_result", round);
        return result;
    }

    private static Map<String, Object> answerInputs(List<Object> chunks) {
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema && "answer".equals(schema.getType())
                    && schema.getPayload() instanceof Map<?, ?> payload
                    && payload.get("output") instanceof Map<?, ?> result
                    && result.get("inputs") instanceof Map<?, ?> inputs) {
                return castToInputs(inputs);
            }
        }
        throw new AssertionError("no answer frame carrying result inputs: " + chunks);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castToInputs(Map<?, ?> inputs) {
        return (Map<String, Object>) inputs;
    }

    private static final class RecordingAgent {
        private final AtomicInteger invokeCount = new AtomicInteger();

        /**
         * Records the invocation and answers with a fixed output.
         *
         * @param inputs invocation inputs
         * @param session session owning the call
         * @return completed answer
         */
        public CompletionStage<Map<String, Object>> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            invokeCount.incrementAndGet();
            return CompletableFuture.completedFuture(Map.of("output", "echo", "result_type", "answer"));
        }
    }
}

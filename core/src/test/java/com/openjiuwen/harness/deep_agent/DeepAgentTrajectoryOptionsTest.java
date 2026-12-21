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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Inner trajectory saving and the optional slim result package are independent of how the inner
 * round executes: the round keeps streaming and keeps forwarding its events in every case.
 *
 * @since 0.1.19
 */
class DeepAgentTrajectoryOptionsTest {

    private static final int CHUNK_COUNT = 20;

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
    void stream_default_streamsForwardsAndSavesTrajectory() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), CHUNK_COUNT);
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream(Map.of("query", "hello"));

        assertThat(inner.streamCalls.get()).isEqualTo(1);
        assertThat(inner.invokeCalls.get()).isZero();
        assertThat(forwardedChunkCount(chunks)).isEqualTo(CHUNK_COUNT);
        Map<String, Object> round = firstRound(chunks);
        assertThat(round).containsKey("stream_chunks");
        assertThat((List<?>) round.get("stream_chunks")).hasSize(CHUNK_COUNT);
        assertThat(round).containsEntry("output", "final");
    }

    @Test
    void stream_trajectorySavingDisabled_stillStreamsAndForwardsWithoutSaving() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), CHUNK_COUNT);
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream(Map.of("query", "hello", "_collect_inner_trajectory", false));

        assertThat(inner.streamCalls.get()).isEqualTo(1);
        assertThat(inner.invokeCalls.get()).isZero();
        assertThat(forwardedChunkCount(chunks)).isEqualTo(CHUNK_COUNT);
        Map<String, Object> round = firstRound(chunks);
        assertThat(round).doesNotContainKeys("stream_chunks", "streamChunks", "chunks", "inner_stream");
        assertThat(round).containsEntry("output", "final").containsEntry("result_type", "answer");
    }

    @Test
    void stream_explicitCollectInnerStreamFalse_keepsInnerStreaming() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), CHUNK_COUNT);
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream(Map.of("query", "hello", "_collect_inner_stream", false));

        assertThat(inner.streamCalls.get()).isEqualTo(1);
        assertThat(inner.invokeCalls.get()).isZero();
        assertThat(forwardedChunkCount(chunks)).isEqualTo(CHUNK_COUNT);
    }

    @Test
    void stream_slimResult_dropsRedundantCopiesAndKeepsCallerFacingFields() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), CHUNK_COUNT);
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream(Map.of("query", "hello", "_slim_result", true));

        Map<String, Object> result = deepAgentResult(chunks);
        assertThat(result).containsKeys("inputs", "rounds", "output", "result_type");
        assertThat(result).doesNotContainKeys("input", "final_result", "stream_chunks");
        Map<String, Object> round = firstRound(chunks);
        assertThat(round).doesNotContainKeys("stream_chunks", "streamChunks", "chunks", "inner_stream");
        assertThat(round).containsEntry("output", "final").containsEntry("result_type", "answer");
        assertThat(forwardedChunkCount(chunks)).isEqualTo(CHUNK_COUNT);
    }

    @Test
    void stream_default_keepsRedundantCopiesForParity() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), CHUNK_COUNT);
        agent = newTaskLoopAgent(inner);

        List<Object> chunks = runStream(Map.of("query", "hello"));

        Map<String, Object> result = deepAgentResult(chunks);
        assertThat(result).containsKeys("input", "inputs", "final_result", "rounds");
    }

    private List<Object> runStream(Map<String, Object> inputs) {
        Map<String, Object> request = new java.util.LinkedHashMap<>(inputs);
        request.put("conversation_id", "trajectory-options-" + UUID.randomUUID());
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
        String id = "trajectory-options-" + UUID.randomUUID().toString().replace("-", "");
        return AgentCard.builder()
                .id(id)
                .name(id)
                .description("inner trajectory options")
                .build();
    }

    private static int forwardedChunkCount(List<Object> chunks) {
        int count = 0;
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema
                    && schema.getPayload() instanceof Map<?, ?> payload
                    && payload.get("output") instanceof String output
                    && output.startsWith("chunk-")) {
                count++;
            }
        }
        return count;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepAgentResult(List<Object> chunks) {
        for (int index = chunks.size() - 1; index >= 0; index--) {
            Object chunk = chunks.get(index);
            if (chunk instanceof OutputSchema schema && "answer".equals(schema.getType())
                    && schema.getPayload() instanceof Map<?, ?> payload
                    && payload.get("output") instanceof Map<?, ?> output) {
                return (Map<String, Object>) output;
            }
        }
        throw new AssertionError("no answer frame carrying the deep agent result: " + chunks);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstRound(List<Object> chunks) {
        Object rounds = deepAgentResult(chunks).get("rounds");
        if (rounds instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> round) {
            return (Map<String, Object>) round;
        }
        throw new AssertionError("no round in the deep agent result: " + rounds);
    }

    private static final class ScriptedStreamAgent extends ReActAgent {
        private final AtomicInteger streamCalls = new AtomicInteger();

        private final AtomicInteger invokeCalls = new AtomicInteger();

        private final int chunkCount;

        private ScriptedStreamAgent(AgentCard agentCard, int chunkCount) {
            super(agentCard);
            this.chunkCount = chunkCount;
        }

        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            streamCalls.incrementAndGet();
            List<Object> chunks = new ArrayList<>();
            for (int index = 0; index < chunkCount; index++) {
                chunks.add(new OutputSchema("controller_output", index, Map.of("output", "chunk-" + index)));
            }
            chunks.add(new OutputSchema("answer", chunkCount, Map.of(
                    "output", Map.of("output", "final", "result_type", "answer"),
                    "result_type", "answer")));
            return chunks.iterator();
        }

        @Override
        public Object invoke(Object inputs, AgentSessionApi session) {
            invokeCalls.incrementAndGet();
            return Map.of("output", "final", "result_type", "answer");
        }
    }
}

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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The outer task loop must not append the whole result package when the last round already
 * forwarded its answer; failure, error, interrupt and cancellation shapes still go out, and a
 * concurrent request on the same session never changes what the running request emits.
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
        agent = newTaskLoopAgent(inner, 1);

        List<Object> chunks = runStream(Map.of("query", "hello"));

        assertThat(innerForwardedAnswerCount(chunks)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isZero();
    }

    @Test
    void stream_innerWithoutAnswer_keepsTopLevelResultPackage() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema("controller_output", 0, Map.of("output", "chunk-0"))));
        agent = newTaskLoopAgent(inner, 1);

        List<Object> chunks = runStream(Map.of("query", "hello"));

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
        agent = newTaskLoopAgent(inner, 1);

        List<Object> chunks = runStream(Map.of("query", "hello"));

        assertThat(innerForwardedAnswerCount(chunks)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isEqualTo(1);
    }

    @Test
    void stream_innerInteraction_doesNotDuplicateInterrupt() {
        ScriptedStreamAgent inner = new ScriptedStreamAgent(card(), List.of(
                new OutputSchema(INTERACTION_TYPE, 0, Map.of("question", "confirm?"))));
        agent = newTaskLoopAgent(inner, 1);

        List<Object> chunks = runStream(Map.of("query", "hello"));

        assertThat(frameCount(chunks, INTERACTION_TYPE)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isZero();
    }

    @Test
    void stream_lastRoundWithoutForwardedAnswer_keepsTopLevelResultPackage() {
        SequencedStreamAgent inner = new SequencedStreamAgent(card(), List.of(
                List.of(answerFrame()),
                List.of(new OutputSchema("llm_output", 0, "second round text"))));
        agent = newTaskLoopAgent(inner, 2);
        agent.isFollowUp("second round");

        List<Object> chunks = runStream(Map.of("query", "hello"));

        assertThat(innerForwardedAnswerCount(chunks)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).isEqualTo(1);
    }

    @Test
    @Timeout(60)
    void stream_concurrentRequestOnSameSession_doesNotChangeRunningRequest() throws Exception {
        LateBlockingAgent inner = new LateBlockingAgent(card());
        agent = newTaskLoopAgent(inner, 1);
        String sessionId = "top-level-result-concurrent-" + UUID.randomUUID();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", "hello");
        request.put("conversation_id", sessionId);

        Iterator<Object> first = agent.stream(request, null, List.of(StreamMode.OUTPUT));
        assertThat(inner.answerForwarded.await(20, TimeUnit.SECONDS)).isTrue();

        List<Object> rejected = new ArrayList<>();
        agent.stream(new LinkedHashMap<>(request), null, List.of(StreamMode.OUTPUT)).forEachRemaining(rejected::add);

        inner.release.countDown();
        List<Object> chunks = new ArrayList<>();
        first.forEachRemaining(chunks::add);

        assertThat(innerForwardedAnswerCount(chunks)).isEqualTo(1);
        assertThat(topLevelPackageCount(chunks)).as("chunks=%s", chunks).isZero();
    }

    private static OutputSchema answerFrame() {
        return new OutputSchema("answer", 0, Map.of(
                "output", Map.of("output", "final", "result_type", "answer"),
                "result_type", "answer"));
    }

    private List<Object> runStream(Map<String, Object> inputs) {
        Map<String, Object> request = new LinkedHashMap<>(inputs);
        request.put("conversation_id", "top-level-result-" + UUID.randomUUID());
        List<Object> chunks = new ArrayList<>();
        agent.stream(request, null, List.of(StreamMode.OUTPUT)).forEachRemaining(chunks::add);
        return chunks;
    }

    private DeepAgent newTaskLoopAgent(ReActAgent inner, int maxIterations) {
        DeepAgent configured = new DeepAgent(card(), DeepAgentConfig.builder()
                .enableTaskLoop(true)
                .maxIterations(maxIterations)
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

    private static final class SequencedStreamAgent extends ReActAgent {
        private final List<List<OutputSchema>> perCall;

        private final AtomicInteger calls = new AtomicInteger();

        private SequencedStreamAgent(AgentCard agentCard, List<List<OutputSchema>> perCall) {
            super(agentCard);
            this.perCall = perCall;
        }

        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            int index = Math.min(calls.getAndIncrement(), perCall.size() - 1);
            return new ArrayList<Object>(perCall.get(index)).iterator();
        }

        @Override
        public Object invoke(Object inputs, AgentSessionApi session) {
            return Map.of("output", "final", "result_type", "answer");
        }
    }

    // Forwards the answer frame of the first round and then keeps that round open until released,
    // so a second request on the same session arrives while the first one is still running.
    private static final class LateBlockingAgent extends ReActAgent {
        private final CountDownLatch answerForwarded = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final AtomicInteger calls = new AtomicInteger();

        private LateBlockingAgent(AgentCard agentCard) {
            super(agentCard);
        }

        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            if (calls.getAndIncrement() > 0) {
                return new ArrayList<Object>(List.of(answerFrame())).iterator();
            }
            return new Iterator<>() {
                private int index;

                @Override
                public boolean hasNext() {
                    if (index == 0) {
                        return true;
                    }
                    answerForwarded.countDown();
                    awaitRelease();
                    return false;
                }

                @Override
                public Object next() {
                    index++;
                    return answerFrame();
                }
            };
        }

        @Override
        public Object invoke(Object inputs, AgentSessionApi session) {
            return Map.of("output", "final", "result_type", "answer");
        }

        private void awaitRelease() {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

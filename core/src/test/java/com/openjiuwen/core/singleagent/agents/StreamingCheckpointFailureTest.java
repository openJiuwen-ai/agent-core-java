/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.agents;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.controller.schema.ControllerOutputChunk;
import com.openjiuwen.core.controller.schema.ControllerOutputPayload;
import com.openjiuwen.core.controller.schema.DataFrame;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.callback.AsyncCallbackFramework;
import com.openjiuwen.core.runner.callback.CallbackUtils;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamCheckpoint;
import com.openjiuwen.core.session.stream.StreamEmitter;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.StreamWriter;
import com.openjiuwen.core.session.stream.StreamWriterManager;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptHandler;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.deep_agent.DeepAgentSession;
import com.openjiuwen.harness.schema.DeepAgentConfig;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(15)
class StreamingCheckpointFailureTest {
    private static final List<StreamMode> OUTPUT = List.of(StreamMode.OUTPUT);
    private static final StatusCode SAVE_FAILED = StatusCode.CHECKPOINTER_POST_AGENT_EXECUTION_ERROR;

    private Checkpointer previousCheckpointer;

    private void installCheckpointer(Checkpointer store) {
        previousCheckpointer = CheckpointerFactory.getCheckpointer();
        CheckpointerFactory.setDefaultCheckpointer(store);
    }

    @AfterEach
    void restoreTestGlobals() {
        if (previousCheckpointer == null) {
            return;
        }
        try {
            CallbackUtils.resetFrameworkSupplier();
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(previousCheckpointer
                    == CheckpointerFactory.defaultInMemoryCheckpointer() ? null : previousCheckpointer);
        }
    }

    @Test
    void runnerKeepsProgressAndReportsReactsCheckpointFailureOnce() throws Exception {
        var rejected = new IllegalStateException("checkpoint refused");
        Checkpointer store = mock(Checkpointer.class);
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            saving.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            throw rejected;
        }).when(store).postAgentExecute(any(BaseSession.class));
        installCheckpointer(store);
        try {
            List<String> callbacks = recordCallbacks("checkpoint-react");
            ReActAgent agent = newReact("checkpoint-react");
            AgentSession session = new AgentSession("checkpoint-react", null, agent.getCard());
            Iterator<Object> stream = Runner.runAgentStreaming(agent, Map.of("query", "hello"), session, null, OUTPUT);
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            assertEquals("llm_output", ((OutputSchema) stream.next()).getType());
            assertNoTerminalResult(callbacks);
            release.countDown();
            assertSaveFailure(stream, rejected);
            assertNoTerminalResult(callbacks);
            verify(store, times(1)).postAgentExecute(any(BaseSession.class));
        } finally {
            release.countDown();
        }
    }

    private static List<String> recordCallbacks(String sessionId) {
        List<String> events = new CopyOnWriteArrayList<>();
        AsyncCallbackFramework framework = new AsyncCallbackFramework(false, false);
        CallbackUtils.setCallbackFramework(framework);
        framework.registerSync(sessionId + "write_stream", kwargs -> {
            if (kwargs.get("data") instanceof OutputSchema output) {
                events.add(eventName(output));
            }
            return null;
        }, 0, false, "test", Set.of(), List.of(), null, null, 0, 0.0, null, "");
        return events;
    }

    private static String eventName(OutputSchema output) {
        if (output instanceof ControllerOutputChunk chunk) {
            var payload = chunk.getControllerPayload();
            if ("processing".equals(payload.getType())) {
                for (DataFrame frame : payload.getData()) {
                    if (frame instanceof DataFrame.JsonDataFrame json && !json.data().containsKey("content")
                            && json.data().containsKey("result_type")) {
                        Object type = json.data().get("result_type");
                        return "".equals(type) ? "processing" : "processing." + type;
                    }
                }
            }
            return payload.getType();
        }
        return output.getType();
    }

    private static void assertNoTerminalResult(List<String> events) {
        assertTrue(java.util.Collections.disjoint(events, Set.of("answer", "processing.answer",
                "task_completion", "task_interaction", "all_tasks_processed", "interaction", "__interaction__",
                "external_tool_call_required", "processing.external_tool_call_required")), events::toString);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void resumedDeepAgentPreservesInnerOrOuterCheckpointFailure(int failedAttempt) {
        InteractiveInput query = new InteractiveInput();
        query.update("unused", "resume");
        assertDeepFailure(query, failedAttempt);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void taskLoopStopsAfterInnerOrOuterCheckpointFails(int failedAttempt) {
        assertDeepFailure("hello", failedAttempt);
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void outerCommitGatesForcedAnswerAndToolRequest(boolean interrupt, boolean reject) {
        Map<String, Object> result = interrupt
                ? ToolInterruptHandler.buildInterruptResult(List.of(new ToolInterruptHandler.PayloadEntry("ask", "name")))
                : Map.of("output", "forced");
        assertDeepStream("hello", reject ? 2 : 0, result);
    }

    private void assertDeepFailure(Object query, int failedAttempt) {
        assertDeepStream(query, failedAttempt, null);
    }

    private void assertDeepStream(Object query, int failedAttempt, Map<String, Object> forced) {
        var rejected = new IllegalStateException("checkpoint refused");
        Checkpointer store = mock(Checkpointer.class);
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(call -> {
            if (attempts.incrementAndGet() == failedAttempt) {
                throw rejected;
            }
            return null;
        }).when(store).postAgentExecute(any(BaseSession.class));
        installCheckpointer(store);
        AgentCard card = new AgentCard("checkpoint-deep", "checkpoint-deep", "checkpoint");
        DeepAgent deep = new DeepAgent(card);
        try {
            List<String> callbacks = recordCallbacks("checkpoint-deep");
            DeepAgentConfig config = new DeepAgentConfig();
            config.setEnableTaskLoop(true);
            deep.configure(config);
            ReActAgent react = newReact("checkpoint-deep-inner");
            deep.setReactAgent(react, true);
            if (forced != null) {
                react.registerRail(new AgentRail() {
                    @Override
                    public void beforeInvoke(AgentCallbackContext ctx) {
                        ctx.requestForceFinish(forced);
                    }
                });
            }
            Iterator<Object> stream = deep.stream(Map.of("query", query, "conversation_id", "checkpoint-deep"),
                    null, OUTPUT);
            if (failedAttempt == 0) {
                List<String> events = new ArrayList<>();
                stream.forEachRemaining(item -> events.add(eventName((OutputSchema) item)));
                assertEquals(forced.containsKey("interrupt_ids")
                        ? List.of("interaction", "processing", "task_interaction")
                        : List.of("answer", "processing", "task_completion", "all_tasks_processed", "answer"), events);
                assertEquals(events, callbacks);
            } else {
                List<String> events = assertSaveFailure(stream, rejected);
                assertNoTerminalResult(callbacks);
                if (forced != null) {
                    assertTrue(events.isEmpty(), events::toString);
                    assertTrue(callbacks.isEmpty(), callbacks::toString);
                }
            }
            verify(store, times(failedAttempt == 0 ? 2 : failedAttempt)).postAgentExecute(any(BaseSession.class));
        } finally {
            deep.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestsAndCallbacksWaitForCommit(boolean reject) {
        var session = new DeepAgentSession("checkpoint-request", null,
                new AgentCard("checkpoint-request", "checkpoint-request", "test"));
        session.preRun(Map.of());
        try {
            List<String> callbacks = recordCallbacks(session.getSessionId());
            StreamCheckpoint checkpoint = StreamCheckpoint.begin(session).orElseThrow();
            session.writeFinalResult(new OutputSchema("interaction", 0, Map.of()));
            session.writeFinalResult(new OutputSchema("__interaction__", 1, Map.of()));
            session.writeFinalResult(new OutputSchema("external_tool_call_required", 2, Map.of()));
            session.writeFinalResult(new ControllerOutputChunk(3, new ControllerOutputPayload("task_interaction",
                    List.of(new DataFrame.JsonDataFrame(Map.of("id", "request"))))));
            var request = Map.<String, Object>of("result_type", "external_tool_call_required");
            session.writeFinalResult(new ControllerOutputChunk(4, new ControllerOutputPayload("processing",
                    List.of(new DataFrame.JsonDataFrame(request)))));
            assertTrue(callbacks.isEmpty());
            var failure = new IllegalStateException("failed");
            if (reject) {
                StreamCheckpoint.recordFailure(session, StreamCheckpoint.saveFailure(failure));
            }
            checkpoint.finish(() -> { });
            session.writeFinalResult(new ControllerOutputChunk(5, ControllerOutputPayload.allTasksProcessed("late")));
            if (reject) {
                assertSaveFailure(session.streamIterator(), failure);
                assertTrue(callbacks.isEmpty());
            } else {
                List<String> events = new ArrayList<>();
                session.streamIterator().forEachRemaining(item -> events.add(eventName((OutputSchema) item)));
                assertEquals(List.of("interaction", "__interaction__", "external_tool_call_required",
                        "task_interaction", "processing.external_tool_call_required"), events);
                assertEquals(events, callbacks);
            }
        } finally {
            CallbackUtils.resetFrameworkSupplier();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void committedWriteUsesPublicOverride(boolean worker, boolean filter) {
        StreamEmitter emitter = new StreamEmitter();
        StreamWriterManager manager = new StreamWriterManager(emitter);
        var writer = new StreamWriter<OutputSchema>(emitter, OutputSchema.class, OutputSchema::fromMap) {
            @Override
            public void write(Object data) {
                OutputSchema frame = (OutputSchema) data;
                if (filter) {
                    return;
                }
                if (worker) {
                    CompletableFuture.runAsync(() -> super.write(frame)).join();
                } else {
                    super.write(new OutputSchema("answer", 0, "converted"));
                }
            }

            @Override
            protected void doWrite(OutputSchema frame) {
                super.doWrite(worker ? new OutputSchema("answer", 0, "converted-" + frame.getPayload()) : frame);
            }
        };
        manager.addWriter(StreamMode.OUTPUT, writer);
        AgentSession session = new AgentSession("writer-override", null, null, manager, true, null) {
            @Override
            public boolean isCheckpointEnabled() {
                return true;
            }

            @Override
            public void commit() {
                // No external store is needed for writer dispatch.
            }
        };
        StreamCheckpoint checkpoint = StreamCheckpoint.begin(session).orElseThrow();
        session.writeFinalResult(new OutputSchema("answer", 0, "result"));
        checkpoint.finish(() -> { });
        Iterator<Object> stream = session.streamIterator();
        if (!filter) {
            assertEquals(worker ? "converted-result" : "converted", ((OutputSchema) stream.next()).getPayload());
        }
        assertFalse(stream.hasNext());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deferredAnswerUsesConfiguredWriterOnlyAfterCommit(boolean reject) {
        StreamEmitter emitter = new StreamEmitter();
        StreamWriterManager manager = new StreamWriterManager(emitter);
        List<String> writes = new CopyOnWriteArrayList<>();
        manager.addWriter(StreamMode.OUTPUT, new StreamWriter<OutputSchema>(
                emitter, OutputSchema.class, OutputSchema::fromMap) {
            @Override
            protected void doWrite(OutputSchema frame) {
                writes.add(frame.getType());
                OutputSchema formatted = new OutputSchema(frame.getType(), frame.getIndex(),
                        "formatted-" + frame.getPayload());
                super.doWrite(formatted);
            }
        });
        AgentSession session = new AgentSession("writer-checkpoint", null, null, manager, true, null) {
            @Override
            public boolean isCheckpointEnabled() {
                return true;
            }

            @Override
            public void commit() {
                writes.add("commit");
                if (reject) {
                    throw new IllegalStateException("refused");
                }
            }
        };
        try {
            List<String> callbacks = recordCallbacks(session.getSessionId());
            StreamCheckpoint checkpoint = StreamCheckpoint.begin(session).orElseThrow();
            session.writeStream(new OutputSchema("llm_output", 0, "progress"));
            session.writeFinalResult(new OutputSchema("answer", 1, "result"));
            assertEquals(List.of("llm_output"), writes);
            checkpoint.finish(() -> { });
            Iterator<Object> stream = session.streamIterator();
            assertEquals("formatted-progress", ((OutputSchema) stream.next()).getPayload());
            if (reject) {
                assertEquals(SAVE_FAILED, assertThrows(BaseError.class, stream::hasNext).getStatus());
                assertEquals(List.of("llm_output", "commit"), writes);
                assertEquals(List.of("llm_output"), callbacks);
            } else {
                assertEquals("formatted-result", ((OutputSchema) stream.next()).getPayload());
                assertEquals(List.of("llm_output", "commit", "answer"), writes);
                assertEquals(List.of("llm_output", "answer"), callbacks);
            }
            assertFalse(stream.hasNext());
        } finally {
            CallbackUtils.resetFrameworkSupplier();
        }
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "false, true"})
    void taskLoopDeliversFirstRoundBeforeNextModelCallAndFinalResultAfterOuterSave(
            boolean reject, boolean hasPendingFollowUp) {
        String id = "checkpoint-rounds";
        Checkpointer store = mock(Checkpointer.class);
        installCheckpointer(store);
        List<String> callbacks = recordCallbacks(id);
        DeepAgent deep = new DeepAgent(new AgentCard(id, id, "checkpoint"));
        try {
            DeepAgentConfig config = new DeepAgentConfig();
            config.setEnableTaskLoop(true);
            config.setMaxIterations(2);
            deep.configure(config);
            AgentSession session = new AgentSession(id, null, deep.getCard());
            ReActAgent react = newReact("checkpoint-rounds-inner");
            AtomicInteger calls = new AtomicInteger();
            Model model = mock(Model.class);
            List<List<String>> snapshots = new CopyOnWriteArrayList<>();
            when(model.stream(anyList(), any(ModelInvokeOptions.class))).thenAnswer(invocation -> {
                snapshots.add(List.copyOf(callbacks));
                int round = calls.incrementAndGet();
                if (round == 1 || hasPendingFollowUp) {
                    deep.isFollowUp("follow-up", session);
                }
                return List.of(AssistantMessageChunk.builder().content("round" + round)
                        .finishReason("stop").build()).iterator();
            });
            react.setLlm(model);
            deep.setReactAgent(react, true);
            List<List<String>> saves = new CopyOnWriteArrayList<>();
            doAnswer(call -> {
                saves.add(List.copyOf(callbacks));
                if (reject && saves.size() == 3) {
                    throw new IllegalStateException("outer checkpoint refused");
                }
                return null;
            }).when(store).postAgentExecute(any(BaseSession.class));
            List<String> events = new ArrayList<>();
            Iterator<Object> stream = deep.stream(Map.of("query", "first", "conversation_id", id), session, OUTPUT);
            Runnable drain = () -> stream.forEachRemaining(item -> events.add(eventName((OutputSchema) item)));
            if (reject) {
                assertEquals(SAVE_FAILED, assertThrows(BaseError.class, drain::run).getStatus());
                assertFalse(stream.hasNext());
            } else {
                drain.run();
            }
            assertEquals(2, calls.get(), events::toString);
            assertEquals(3, saves.size());
            assertEquals(List.of("llm_output", "processing", "answer", "processing.answer", "task_completion"),
                    snapshots.get(1));
            assertEquals(1, java.util.Collections.frequency(saves.get(2), "answer"));
            assertFalse(saves.get(2).contains("all_tasks_processed"));
            List<String> expected = new ArrayList<>(List.of("llm_output", "processing", "answer",
                    "processing.answer", "task_completion", "llm_output", "processing"));
            if (!reject) {
                assertEquals(hasPendingFollowUp, deep.loadState(session).hasPendingFollowUps());
                expected.addAll(List.of("answer", "processing.answer", "task_completion"));
                if (!hasPendingFollowUp) {
                    expected.add("all_tasks_processed");
                }
            }
            assertEquals(expected, events);
            assertEquals(events, callbacks);
        } finally {
            deep.shutdown();
        }
    }

    private static ReActAgent newReact(String id) {
        ReActAgent agent = new ReActAgent(new AgentCard(id, id, "checkpoint"));
        agent.configure(ReActAgentConfig.builder().maxIterations(2).streamRetryDelayMs(0).build());
        Model model = mock(Model.class);
        when(model.stream(anyList(), any(ModelInvokeOptions.class))).thenReturn(List.of(
                AssistantMessageChunk.builder().content("final").finishReason("stop").build()).iterator());
        agent.setLlm(model);
        return agent;
    }

    private static List<String> assertSaveFailure(Iterator<Object> stream, Throwable rejected) {
        List<String> frames = new ArrayList<>();
        BaseError failure = assertThrows(BaseError.class, () -> stream.forEachRemaining(item -> {
            if (item instanceof OutputSchema schema) {
                frames.add(eventName(schema));
            }
        }));
        assertEquals(SAVE_FAILED, failure.getStatus());
        assertSame(rejected, failure.getCause());
        assertNoTerminalResult(frames);
        assertFalse(stream.hasNext());
        return frames;
    }
}

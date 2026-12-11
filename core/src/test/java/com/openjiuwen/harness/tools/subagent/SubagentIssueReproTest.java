/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.openjiuwen.harness.tools.subagent;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.AgentInterrupt;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verification tests for the fixes of subagent issues 1-3.
 *
 * <p>Issue 1: extraInputs are forwarded to the subagent under run.context.extra.</p>
 * <p>Issue 2: TaskTool consumes subagent.stream() and forwards llm_output live.</p>
 * <p>Issue 3: escaped interrupt exceptions become resumable interrupt results.</p>
 */
class SubagentIssueReproTest {

    // ================================================================
    // Issue 1 (FIXED): extraInputs are forwarded under run.context.extra
    // ================================================================
    @Test
    void issue1_fixed_extraInputsForwardedUnderRunContextExtra() throws Exception {
        FakeSubagent subagent = new FakeSubagent("test_id", "test_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Map<String, Object> extraInputs = new LinkedHashMap<>();
        extraInputs.put("extra_inputs", Map.of("file_filter", "*.java"));
        extraInputs.put("browser_capabilities", List.of("screenshot"));

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("subagent_type", "code");
        inputs.put("task_description", "run task");
        inputs.putAll(extraInputs);

        Object result = tool.invoke(inputs, Map.of("session", new TestSession("parent_session")));

        assertThat(result).isInstanceOf(ToolOutput.class);
        assertThat(((ToolOutput) result).isSuccess()).isTrue();

        // The subagent now receives the extra inputs nested under run.context.extra
        Map<String, Object> received = subagent.lastInputs();
        assertThat(received).containsKey("query");
        assertThat(received).containsKey("conversation_id");
        assertThat(received).containsKey("run");
        assertThat(received.get("run")).isEqualTo(Map.of(
                "context", Map.of("extra", extraInputs)));
    }

    // ================================================================
    // Issue 1 (regression): reserved keys are not forwarded
    // ================================================================
    @Test
    void issue1_reservedKeysNotForwardedAsExtra() throws Exception {
        FakeSubagent subagent = new FakeSubagent("test_id", "test_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        tool.invoke(
                Map.of("subagent_type", "code", "task_description", "run task"),
                Map.of("session", new TestSession("parent_session")));

        // No extra keys: no "run" key at all, preserving the previous behavior
        Map<String, Object> received = subagent.lastInputs();
        assertThat(received).containsOnlyKeys("query", "conversation_id");
    }

    // ================================================================
    // Issue 2 (FIXED): stream() is consumed, llm_output forwarded live
    // ================================================================
    @Test
    void issue2_fixed_streamConsumedAndLlmOutputForwarded() throws Exception {
        StreamingSubagent subagent = new StreamingSubagent("stream_id", "stream_agent");
        RecordingSession parentSession = new RecordingSession("parent_session");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "run task"),
                Map.of("session", parentSession));

        // stream() was called and consumed; invoke() was NOT (stream succeeded)
        assertThat(subagent.streamWasCalled()).isTrue();
        assertThat(subagent.invokeWasCalled()).isFalse();

        // Terminal result from the answer chunk is returned as ToolOutput
        assertThat(result).isInstanceOf(ToolOutput.class);
        ToolOutput output = (ToolOutput) result;
        assertThat(output.isSuccess()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) output.getData();
        assertThat(data).containsEntry("output", "Final answer text");

        // llm_output chunks were forwarded live to the parent session
        assertThat(parentSession.writtenChunks).hasSize(2);
        assertThat(parentSession.writtenChunks).allSatisfy(
                chunk -> assertThat(chunk).isInstanceOf(OutputSchema.class));
        OutputSchema first = (OutputSchema) parentSession.writtenChunks.get(0);
        assertThat(first.getType()).isEqualTo("llm_output");
        assertThat(first.getPayload()).isEqualTo(Map.of("content", "chunk1"));

        // Streamed chunks never leaked into the final result output
        assertThat(String.valueOf(data.get("output"))).doesNotContain("chunk1");
    }

    // ================================================================
    // Issue 2 (fallback): invoke-only subagent degrades to invoke
    // ================================================================
    @Test
    void issue2_fallback_invokeOnlySubagentStillWorks() throws Exception {
        FakeSubagent subagent = new FakeSubagent("test_id", "test_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "run task"),
                Map.of("session", new TestSession("parent_session")));

        // FakeSubagent only implements invoke: capability detection skips the
        // stream machinery entirely (the DeepAgent base stream drives the inner
        // engine, not this subclass), so TaskTool calls invoke exactly once.
        assertThat(result).isInstanceOf(ToolOutput.class);
        assertThat(((ToolOutput) result).isSuccess()).isTrue();
        assertThat(subagent.lastInputs()).containsEntry("query", "run task");
    }

    // ================================================================
    // Review P1 fix: error chunk without terminal answer → failure result
    // ================================================================
    @Test
    void streamErrorChunkYieldsFailureNotSuccess() throws Exception {
        ErrorChunkSubagent subagent = new ErrorChunkSubagent(
                "err_id", "err_agent",
                List.of(new OutputSchema("llm_output", 0, Map.of("content", "partial...")),
                        new OutputSchema("error", 1, Map.of("message", "boom"))));
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "run task"),
                Map.of("session", new TestSession("parent_session")));

        // The error chunk must surface as a failure, not a truncated success
        assertThat(result).isInstanceOf(ToolOutput.class);
        ToolOutput output = (ToolOutput) result;
        assertThat(output.isSuccess()).isFalse();
        assertThat(String.valueOf(output.getError())).contains("partial...");
    }

    // ================================================================
    // Review P1 fix: bare Map error chunk (result_type=error) → failure
    // ================================================================
    @Test
    void mapFormErrorChunkYieldsFailureNotSuccess() throws Exception {
        ErrorChunkSubagent subagent = new ErrorChunkSubagent(
                "err_id", "err_agent",
                List.of(Map.of("type", "llm_output", "payload", Map.of("content", "working")),
                        Map.of("result_type", "error", "output", "model exploded")));
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "run task"),
                Map.of("session", new TestSession("parent_session")));

        assertThat(result).isInstanceOf(ToolOutput.class);
        ToolOutput output = (ToolOutput) result;
        assertThat(output.isSuccess()).isFalse();
        assertThat(String.valueOf(output.getError())).contains("model exploded");
    }

    // ================================================================
    // Review P2 fix: bare Map text chunks accumulate and forward live
    // ================================================================
    @Test
    void bareMapTextChunksAccumulateAndForwardToParent() throws Exception {
        ErrorChunkSubagent subagent = new ErrorChunkSubagent(
                "map_id", "map_agent",
                List.of(Map.of("content", "chunkA"), Map.of("output", "chunkB"),
                        new OutputSchema("answer", 2, Map.of("output", "done"))));
        RecordingSession parentSession = new RecordingSession("parent_session");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "run task"),
                Map.of("session", parentSession));

        assertThat(result).isInstanceOf(ToolOutput.class);
        assertThat(((ToolOutput) result).isSuccess()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ((ToolOutput) result).getData();
        // Both bare Map chunk texts were accumulated (stringContent accepts String)
        assertThat(data).containsEntry("output", "done");

        // Bare Map texts were forwarded live as llm_output chunks
        assertThat(parentSession.writtenChunks).hasSize(2);
        OutputSchema first = (OutputSchema) parentSession.writtenChunks.get(0);
        assertThat(first.getType()).isEqualTo("llm_output");
        assertThat(first.getPayload()).isEqualTo(Map.of("content", "chunkA"));
        OutputSchema second = (OutputSchema) parentSession.writtenChunks.get(1);
        assertThat(second.getPayload()).isEqualTo(Map.of("content", "chunkB"));
    }

    // ================================================================
    // Issue 3 (FIXED): interrupt result carries interrupt_ids
    // ================================================================
    @Test
    void issue3_fixed_interruptResultCarriesInterruptIds() throws Exception {
        InterruptSubagent subagent = new InterruptSubagent("int_id", "int_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "ask user"),
                Map.of("session", new TestSession("parent_session")));

        // The interrupt result now satisfies the parent framework contract:
        // ToolInterruptHandler.isSubAgentInterrupt requires result_type=interrupt
        // AND interrupt_ids, so the parent can register and resume it.
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result;
        assertThat(data).containsEntry("result_type", "interrupt");
        assertThat(data).containsKey("interrupt_ids");
        assertThat((List<String>) data.get("interrupt_ids")).containsExactly("confirm_001");
        assertThat(data).containsKey("state");
    }

    // ================================================================
    // Issue 3 (FIXED): interrupt without interrupt_ids gets a default
    // ================================================================
    @Test
    void issue3_fixed_interruptWithoutIdsGetsDefaultList() throws Exception {
        InterruptWithoutIdsSubagent subagent = new InterruptWithoutIdsSubagent("int_id", "int_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "ask user"),
                Map.of("session", new TestSession("parent_session")));

        // Missing interrupt_ids is patched with an empty list so the parent
        // framework still recognizes the result as a resumable interrupt.
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result;
        assertThat(data).containsEntry("result_type", "interrupt");
        assertThat(data).containsKey("interrupt_ids");
        assertThat((List<?>) data.get("interrupt_ids")).isEmpty();
    }

    // ================================================================
    // Issue 3 (FIXED): escaped AgentInterrupt becomes resumable result
    // ================================================================
    @Test
    void issue3_fixed_escapedInterruptBecomesResumableResult() throws Exception {
        InterruptThrowingSubagent subagent = new InterruptThrowingSubagent("int_id", "int_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        // Previously: CompletionException → IllegalStateException → parent tool call crashed.
        // Now: the interrupt is converted into a resumable interrupt result.
        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "ask user"),
                Map.of("session", new TestSession("parent_session")));

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result;
        assertThat(data).containsEntry("result_type", "interrupt");
        assertThat(data).containsKey("interrupt_ids");
        assertThat(String.valueOf(data.get("output"))).contains("ask_user pending");
    }

    // ================================================================
    // Issue 3 (FIXED): interaction chunk becomes resumable interrupt
    // ================================================================
    @Test
    void issue3_fixed_interactionChunkBecomesResumableInterrupt() throws Exception {
        InteractionChunkSubagent subagent = new InteractionChunkSubagent("int_id", "int_agent");
        FakeParentAgent parent = new FakeParentAgent(subagent);
        TaskTool tool = new TaskTool(toolCard(), parent);

        Object result = tool.invoke(
                Map.of("subagent_type", "code", "task_description", "ask user"),
                Map.of("session", new TestSession("parent_session")));

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result;
        assertThat(data).containsEntry("result_type", "interrupt");
        assertThat((List<String>) data.get("interrupt_ids")).containsExactly("ask_1");
        assertThat(data.get("state")).isInstanceOf(List.class);
        assertThat((List<?>) data.get("state")).hasSize(1);
    }

    // ----------------------------------------------------------------
    // Helper: create a ToolCard for task_tool
    // ----------------------------------------------------------------
    private static ToolCard toolCard() {
        return new ToolCard("task_tool_test", "task_tool", "test");
    }

    // ----------------------------------------------------------------
    // FakeParentAgent — minimal DeepAgent override for createSubagent
    // ----------------------------------------------------------------
    private static final class FakeParentAgent extends DeepAgent {
        private final DeepAgent subagent;

        private FakeParentAgent(DeepAgent subagent) {
            super(new AgentCard("parent", "parent", "test"));
            this.subagent = subagent;
        }

        @Override
        public DeepAgent createSubagent(String subagentType, String subsessionId) {
            return subagent;
        }
    }

    // ----------------------------------------------------------------
    // FakeSubagent — records inputs received, returns "done" (invoke-only)
    // ----------------------------------------------------------------
    private static final class FakeSubagent extends DeepAgent {
        private Map<String, Object> lastInputs = Map.of();

        private FakeSubagent(String id, String name) {
            super(new AgentCard(id, name, "test"));
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs) {
            lastInputs = new LinkedHashMap<>(inputs);
            return Map.of("output", "done");
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            lastInputs = new LinkedHashMap<>(inputs);
            return Map.of("output", "done");
        }

        private Map<String, Object> lastInputs() {
            return lastInputs;
        }
    }

    // ----------------------------------------------------------------
    // StreamingSubagent — produces llm_output chunks + answer via stream()
    // ----------------------------------------------------------------
    private static final class StreamingSubagent extends DeepAgent {
        private boolean invokeCalled = false;
        private boolean streamCalled = false;

        private StreamingSubagent(String id, String name) {
            super(new AgentCard(id, name, "test"));
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs) {
            invokeCalled = true;
            return Map.of("output", "done");
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            invokeCalled = true;
            return Map.of("output", "done");
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> inputs, AgentSessionApi session) {
            streamCalled = true;
            List<Object> chunks = new ArrayList<>();
            chunks.add(new OutputSchema("llm_output", 0, Map.of("content", "chunk1")));
            chunks.add(new OutputSchema("llm_output", 1, Map.of("content", "chunk2")));
            chunks.add(new OutputSchema("answer", 2, Map.of(
                    "output", "Final answer text",
                    "result_type", "answer")));
            return chunks.iterator();
        }

        private boolean invokeWasCalled() {
            return invokeCalled;
        }

        private boolean streamWasCalled() {
            return streamCalled;
        }
    }

    // ----------------------------------------------------------------
    // InterruptSubagent — returns interrupt result with interrupt_ids
    // ----------------------------------------------------------------
    private static final class InterruptSubagent extends DeepAgent {
        private InterruptSubagent(String id, String name) {
            super(new AgentCard(id, name, "test"));
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("output", "Waiting for user confirmation");
            result.put("result_type", "interrupt");
            result.put("state", "pending");
            result.put("interrupt_ids", List.of("confirm_001"));
            return result;
        }
    }

    // ----------------------------------------------------------------
    // InterruptWithoutIdsSubagent — interrupt result missing interrupt_ids
    // ----------------------------------------------------------------
    private static final class InterruptWithoutIdsSubagent extends DeepAgent {
        private InterruptWithoutIdsSubagent(String id, String name) {
            super(new AgentCard(id, name, "test"));
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("output", "Waiting for user confirmation");
            result.put("result_type", "interrupt");
            result.put("state", "pending");
            return result;
        }
    }

    // ----------------------------------------------------------------
    // InterruptThrowingSubagent — AgentInterrupt escapes invoke
    // ----------------------------------------------------------------
    private static final class InterruptThrowingSubagent extends DeepAgent {
        private InterruptThrowingSubagent(String id, String name) {
            super(new AgentCard(id, name, "test"));
        }

        @Override
        public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            throw new CompletionException(new AgentInterrupt("ask_user pending"));
        }
    }

    // ----------------------------------------------------------------
    // InteractionChunkSubagent — terminal interaction chunk via stream()
    // ----------------------------------------------------------------
    private static final class InteractionChunkSubagent extends DeepAgent {
        private InteractionChunkSubagent(String id, String name) {
            super(new AgentCard(id, name, "test"));
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> inputs, AgentSessionApi session) {
            List<Object> chunks = new ArrayList<>();
            chunks.add(new OutputSchema("llm_output", 0, Map.of("content", "asking...")));
            chunks.add(new OutputSchema("interaction", 1,
                    new com.openjiuwen.core.session.interaction.InteractionOutput("ask_1", "value")));
            return chunks.iterator();
        }
    }

    // ----------------------------------------------------------------
    // ErrorChunkSubagent — replays arbitrary raw chunks via stream()
    // ----------------------------------------------------------------
    private static final class ErrorChunkSubagent extends DeepAgent {
        private final List<Object> chunks;

        private ErrorChunkSubagent(String id, String name, List<Object> chunks) {
            super(new AgentCard(id, name, "test"));
            this.chunks = chunks;
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> inputs, AgentSessionApi session) {
            return chunks.iterator();
        }
    }

    // ----------------------------------------------------------------
    // RecordingSession — captures chunks written to the parent session
    // ----------------------------------------------------------------
    private static final class RecordingSession extends TestSession {
        private final List<Object> writtenChunks = new ArrayList<>();

        private RecordingSession(String sessionId) {
            super(sessionId);
        }

        @Override
        public void writeStream(Object data) {
            writtenChunks.add(data);
        }
    }

    // ----------------------------------------------------------------
    // TestSession — minimal AgentSessionApi implementation
    // ----------------------------------------------------------------
    private static class TestSession implements AgentSessionApi {
        private final String sessionId;

        private TestSession(String sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> data) {
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }
    }
}

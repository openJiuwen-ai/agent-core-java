/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;
import com.openjiuwen.harness.subagent_runtime.project.ActivityProjector;
import com.openjiuwen.harness.subagent_runtime.project.TranscriptProjector;
import com.openjiuwen.harness.subagent_runtime.project.TurnOutputAggregator;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the chunk projection rules: activity milestones with their truncation, throttle and
 * queue-bound behaviour, and the full-fidelity transcript.
 */
class SubagentProjectorTest {

    private static final String SUBAGENT_ID = "sub1";
    private static final String PARENT_SESSION_ID = "parent1";
    private static final String TASK_ID = "task1";

    // ---------------------------------------------------------------- fixtures

    private static Map<String, Object> chunk(String type, Map<String, Object> payload) {
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("type", type);
        chunk.put("payload", payload);
        return chunk;
    }

    private static SubagentRuntimeConfig.Builder config() {
        return SubagentRuntimeConfig.builder()
                .activityTextMaxLen(2000)
                .activityThrottleMs(500L)
                .activityQueueSize(256);
    }

    private static ActivityProjector projector(SubagentRuntimeConfig config) {
        return new ActivityProjector(SUBAGENT_ID, config);
    }

    /**
     * Config with a throttle window far longer than any test runtime.
     *
     * <p>It does not suppress the very first reasoning chunk: the window is measured against the
     * initial zero timestamp, so the first chunk always passes the throttle check. Only later chunks
     * are held back, which is what the throttle tests exercise.</p>
     */
    private static SubagentRuntimeConfig burstConfig(int textMaxLen, int queueSize) {
        return config().activityTextMaxLen(textMaxLen).activityThrottleMs(600_000L)
                .activityQueueSize(queueSize).build();
    }

    // ---------------------------------------------------------------- activity: text bound

    @Test
    void theFirstReasoningChunkIsEmittedImmediately() {
        ActivityProjector projector = projector(burstConfig(2000, 256));

        SubagentActivity activity =
                single(projector.project(chunk("llm_reasoning", Map.of("content", "hello")), TASK_ID));

        assertEquals("thinking", activity.kind());
        assertEquals("hello", activity.summary());
        assertEquals(1, activity.seq());
        assertEquals(SUBAGENT_ID, activity.subagentId());
        assertEquals(TASK_ID, activity.taskId());
        assertEquals(1, activity.phaseId());
    }

    @Test
    void thinkingIsEmittedOnceTheBufferReachesTheTextBound() {
        ActivityProjector projector = projector(burstConfig(10, 256));
        assertEquals("a",
                single(projector.project(chunk("llm_reasoning", Map.of("content", "a")), TASK_ID)).summary());

        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", "1234567")), TASK_ID).isEmpty(),
                "a partial buffer inside the throttle window must not emit");
        SubagentActivity activity = single(
                projector.project(chunk("llm_reasoning", Map.of("content", "890")), TASK_ID));

        assertEquals("thinking", activity.kind());
        assertEquals("1234567890", activity.summary(), "a summary of exactly the bound is kept verbatim");
        assertEquals(2, activity.seq());
        assertEquals(1, activity.phaseId(), "the buffer refill stays in the same phase");
    }

    @Test
    void aSummaryLongerThanTheBoundIsTruncatedWithAnEllipsis() {
        ActivityProjector projector = projector(burstConfig(10, 256));

        SubagentActivity activity = single(
                projector.project(chunk("llm_reasoning", Map.of("content", "1234567890AB")), TASK_ID));

        assertEquals("1234567...", activity.summary(), "10 chars keep 7 chars plus an ellipsis");
    }

    @Test
    void aThreeCharBoundIsCutWithoutAnEllipsis() {
        ActivityProjector projector = projector(burstConfig(3, 256));

        SubagentActivity activity =
                single(projector.project(chunk("llm_reasoning", Map.of("content", "abcd")), TASK_ID));

        assertEquals("abc", activity.summary());
    }

    @Test
    void aFlushedThinkingTailCarriesTheBufferedText() {
        ActivityProjector projector = projector(burstConfig(100, 256));
        assertEquals("short",
                single(projector.project(chunk("llm_reasoning", Map.of("content", "short")), TASK_ID)).summary());
        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", " tail")), TASK_ID).isEmpty());

        List<SubagentActivity> flushed = projector.flushPending(TASK_ID);

        assertEquals(1, flushed.size());
        assertEquals("thinking", flushed.get(0).kind());
        assertEquals(" tail", flushed.get(0).summary(), "the tail keeps the exact buffered text");
        assertTrue(projector.flushPending(TASK_ID).isEmpty(), "the buffer is empty after one flush");
    }

    // ---------------------------------------------------------------- activity: throttle

    @Test
    void chunksInsideTheThrottleWindowStayBufferedAndAreMerged() {
        ActivityProjector projector = projector(burstConfig(2000, 256));
        assertEquals("a",
                single(projector.project(chunk("llm_reasoning", Map.of("content", "a")), TASK_ID)).summary());

        List<SubagentActivity> second =
                projector.project(chunk("llm_reasoning", Map.of("content", "b")), TASK_ID);
        List<SubagentActivity> third =
                projector.project(chunk("llm_reasoning", Map.of("content", "c")), TASK_ID);

        assertTrue(second.isEmpty(), "a chunk inside the throttle window is buffered, not emitted");
        assertTrue(third.isEmpty());
        List<SubagentActivity> flushed = projector.flushPending(TASK_ID);
        assertEquals(1, flushed.size());
        assertEquals("bc", single(flushed).summary(), "the buffered chunks merge into one thinking event");
    }

    @Test
    void aZeroThrottleWindowEmitsOnEveryReasoningChunk() {
        ActivityProjector projector = projector(config().activityThrottleMs(0L).build());

        List<SubagentActivity> first = projector.project(chunk("llm_reasoning", Map.of("content", "a")), TASK_ID);
        List<SubagentActivity> second = projector.project(chunk("llm_reasoning", Map.of("content", "b")), TASK_ID);

        assertEquals(1, first.size());
        assertEquals("a", first.get(0).summary());
        assertEquals(1, second.size());
        assertEquals("b", second.get(0).summary());
        assertEquals(1, first.get(0).phaseId(), "both chunks belong to the same phase");
        assertEquals(1, second.get(0).phaseId());
    }

    @Test
    void aSecondReasoningPhaseGetsTheNextPhaseId() {
        ActivityProjector projector = projector(burstConfig(2000, 256));
        assertEquals("first",
                single(projector.project(chunk("llm_reasoning", Map.of("content", "first")), TASK_ID)).summary());
        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", "more")), TASK_ID).isEmpty());

        List<SubagentActivity> boundary = projector.project(chunk("tool_call",
                Map.of("tool_name", "read_file", "arguments", "path=a")), TASK_ID);

        assertEquals(2, boundary.size(), "the thinking tail is flushed before the tool milestone");
        assertEquals("thinking", boundary.get(0).kind());
        assertEquals("more", boundary.get(0).summary());
        assertEquals(1, boundary.get(0).phaseId());
        assertEquals("tool_call", boundary.get(1).kind());

        projector.project(chunk("llm_reasoning", Map.of("content", "second")), TASK_ID);
        List<SubagentActivity> flushed = projector.flushPending(TASK_ID);

        assertEquals("second", single(flushed).summary());
        assertEquals(2, flushed.get(0).phaseId(), "reasoning after a boundary opens a new phase");
    }

    // ---------------------------------------------------------------- activity: boundaries

    @Test
    void aToolCallIsProjectedWithItsNameAndArguments() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities = projector.project(chunk("tool_call", Map.of(
                "tool_name", "read_file", "tool_call_id", "call-1", "arguments", "path=a.txt")), TASK_ID);

        assertEquals(1, activities.size());
        SubagentActivity activity = activities.get(0);
        assertEquals("tool_call", activity.kind());
        assertEquals("read_file(path=a.txt)", activity.summary());
        assertEquals("read_file", activity.toolName());
        assertEquals("call-1", activity.toolCallId());
        assertNull(activity.ok());
        assertTrue(activity.isPersistable());
    }

    @Test
    void aJsonArgumentStringIsExpandedLikeAMap() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities = projector.project(chunk("tool_call", Map.of(
                "tool_name", "read_file", "arguments", "{\"path\":\"a.txt\",\"limit\":5}")), TASK_ID);

        assertEquals(1, activities.size());
        assertEquals("read_file(path=a.txt, limit=5)", activities.get(0).summary());
    }

    @Test
    void aMapArgumentIsRenderedAsKeyValuePairs() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities = projector.project(chunk("tool_call",
                Map.of("tool_name", "read_file", "arguments", Map.of("path", "a.txt"))), TASK_ID);

        assertEquals(1, activities.size());
        assertEquals("read_file(path=a.txt)", activities.get(0).summary());
    }

    @Test
    void aToolCallWithoutArgumentsOnlyCarriesItsName() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities =
                projector.project(chunk("tool_call", Map.of("tool_name", "list_dir")), TASK_ID);

        assertEquals(1, activities.size());
        assertEquals("list_dir", activities.get(0).summary());
        assertEquals("list_dir", activities.get(0).toolName());
    }

    @Test
    void aToolCallWithoutAToolNameFallsBackToTheGenericName() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities = projector.project(chunk("tool_call", Map.of()), TASK_ID);

        assertEquals(1, activities.size());
        assertEquals("tool", activities.get(0).toolName());
        assertEquals("tool", activities.get(0).summary());
    }

    @Test
    void toolOutputIsTreatedAsAToolResultAlias() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities = projector.project(chunk("tool_output", Map.of(
                "tool_name", "read_file", "tool_call_id", "call-1", "status", "completed",
                "result", "file body")), TASK_ID);

        assertEquals(1, activities.size());
        SubagentActivity activity = activities.get(0);
        assertEquals("tool_result", activity.kind());
        assertEquals("file body", activity.summary());
        assertEquals(Boolean.TRUE, activity.ok());
        assertTrue(activity.isPersistable());
    }

    @Test
    void aLegacyToolResultChunkIsProjectedTheSameWay() {
        ActivityProjector projector = projector(config().build());

        List<SubagentActivity> activities = projector.project(chunk("tool_result", Map.of(
                "tool_name", "read_file", "status", "completed", "result", "file body")), TASK_ID);

        assertEquals(1, activities.size());
        assertEquals("tool_result", activities.get(0).kind());
        assertEquals("file body", activities.get(0).summary());
    }

    @Test
    void theSuccessFlagIsDerivedFromTheThreeSignalsInOrder() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity fromSuccess = single(projector.project(chunk("tool_output",
                Map.of("tool_name", "t", "success", true, "status", "error")), TASK_ID));
        SubagentActivity fromError = single(projector.project(chunk("tool_output",
                Map.of("tool_name", "t", "is_error", true)), TASK_ID));
        SubagentActivity fromFailedStatus = single(projector.project(chunk("tool_output",
                Map.of("tool_name", "t", "status", "failed")), TASK_ID));
        SubagentActivity fromUnknown = single(projector.project(chunk("tool_output",
                Map.of("tool_name", "t")), TASK_ID));

        assertEquals(Boolean.TRUE, fromSuccess.ok(), "an explicit success flag wins over status");
        assertEquals(Boolean.FALSE, fromError.ok(), "is_error is inverted");
        assertEquals(Boolean.FALSE, fromFailedStatus.ok(), "a failed status reads as not ok");
        assertNull(fromUnknown.ok(), "no signal leaves the flag unset");
    }

    @Test
    void aSummaryWinsOverTheRenderedResult() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity activity = single(projector.project(chunk("tool_output",
                Map.of("tool_name", "t", "summary", "the summary", "rendered_result", "the render")), TASK_ID));

        assertEquals("the summary", activity.summary());
    }

    @Test
    void aTodoWriteResultCarriesTheTodoSnapshot() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity activity = single(projector.project(chunk("tool_output", Map.of(
                "tool_name", "todo_write",
                "rendered_result", "{\"todos\":[{\"content\":\"write code\",\"status\":\"pending\"}]}")),
                TASK_ID));

        assertNotNull(activity.todoSnapshot());
        assertEquals(1, activity.todoSnapshot().size());
        assertEquals("write code", activity.todoSnapshot().get(0).get("content"));
        assertEquals("pending", activity.todoSnapshot().get(0).get("status"));
    }

    @Test
    void aNonJsonTodoWriteResultLeavesTheSnapshotUnset() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity activity = single(projector.project(chunk("tool_output",
                Map.of("tool_name", "todo_write", "rendered_result", "not json")), TASK_ID));

        assertNull(activity.todoSnapshot());
    }

    @Test
    void anErrorChunkIsProjectedWithItsMessage() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity activity = single(projector.project(
                chunk("error", Map.of("message", "tool blew up")), TASK_ID));

        assertEquals("error", activity.kind());
        assertEquals("tool blew up", activity.summary());
        assertTrue(activity.isPersistable());
    }

    @Test
    void anErrorChunkWithoutAnErrorTextUsesTheDefaultSummary() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity activity = single(projector.project(chunk("error", Map.of()), TASK_ID));

        assertEquals("subagent error", activity.summary());
    }

    @Test
    void anUnrelatedChunkProducesNoActivity() {
        ActivityProjector projector = projector(config().build());

        assertTrue(projector.project(chunk("llm_output", Map.of("content", "hello")), TASK_ID).isEmpty());
        assertTrue(projector.project(chunk("answer", Map.of("output", "done")), TASK_ID).isEmpty());
        assertTrue(projector.project(null, TASK_ID).isEmpty());
    }

    @Test
    void aBlankReasoningChunkIsIgnored() {
        ActivityProjector projector = projector(burstConfig(10, 256));

        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", "")), TASK_ID).isEmpty());
        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", 42)), TASK_ID).isEmpty());
    }

    // ---------------------------------------------------------------- activity: queue bound

    @Test
    void theActivityStreamIsTruncatedOnceTheTurnReachesTheQueueBound() {
        ActivityProjector projector = projector(burstConfig(2000, 2));

        assertTrue(projector.project(chunk("tool_call", Map.of("tool_name", "a")), TASK_ID).size() == 1);
        assertTrue(projector.project(chunk("tool_call", Map.of("tool_name", "b")), TASK_ID).size() == 1);

        List<SubagentActivity> truncated =
                projector.project(chunk("tool_call", Map.of("tool_name", "c")), TASK_ID);

        assertEquals(1, truncated.size(), "only the marker is emitted, the tool call is dropped");
        SubagentActivity marker = truncated.get(0);
        assertEquals("truncated", marker.kind());
        assertEquals("activity stream truncated for this turn", marker.summary());
        assertEquals(1, marker.dropped(), "one milestone was dropped to admit the marker");
    }

    @Test
    void theTruncatedMarkerIsEmittedOnlyOncePerTurn() {
        ActivityProjector projector = projector(burstConfig(2000, 1));

        projector.project(chunk("tool_call", Map.of("tool_name", "a")), TASK_ID);
        List<SubagentActivity> second = projector.project(chunk("tool_call", Map.of("tool_name", "b")), TASK_ID);
        List<SubagentActivity> third = projector.project(chunk("tool_call", Map.of("tool_name", "c")), TASK_ID);
        List<SubagentActivity> reasoning =
                projector.project(chunk("llm_reasoning", Map.of("content", "late")), TASK_ID);

        assertEquals("truncated", single(second).kind(), "the bound is reached on the second milestone");
        assertEquals("c", single(third).toolName(), "a marker is never repeated, later milestones pass through");
        assertTrue(reasoning.isEmpty(), "no thinking is projected after truncation");
    }

    @Test
    void aBoundaryFlushesTheThinkingTailBeforeItReportsTruncation() {
        ActivityProjector projector = projector(burstConfig(2000, 2));

        assertEquals("one",
                single(projector.project(chunk("llm_reasoning", Map.of("content", "one")), TASK_ID)).summary());
        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", " two")), TASK_ID).isEmpty());

        List<SubagentActivity> boundary =
                projector.project(chunk("tool_call", Map.of("tool_name", "a")), TASK_ID);

        assertEquals(2, boundary.size(), "the thinking tail is emitted before the truncation marker");
        assertEquals("thinking", boundary.get(0).kind());
        assertEquals(" two", boundary.get(0).summary());
        assertEquals("truncated", boundary.get(1).kind());
        assertEquals(1, boundary.get(1).dropped(),
                "the tail filled the bound, so this milestone is the first one over it");
        assertTrue(projector.flushPending(TASK_ID).isEmpty(), "nothing is left buffered after the flush");
        assertEquals(1, projector.phaseId(), "the truncated milestone belongs to the open phase");
    }

    @Test
    void thePhaseIdSurvivesATurnReset() {
        ActivityProjector projector = projector(burstConfig(2000, 256));

        SubagentActivity first =
                single(projector.project(chunk("llm_reasoning", Map.of("content", "first turn")), TASK_ID));
        SubagentActivity second =
                single(projector.project(chunk("llm_reasoning", Map.of("content", "second turn")), "task2"));

        assertEquals(1, first.phaseId());
        assertEquals(2, second.phaseId(), "a new turn opens the next phase id, ids stay unique");
        assertTrue(projector.flushPending("task2").isEmpty(), "nothing is left buffered");
    }

    @Test
    void aResetForTurnKeepsThePhaseCounterAndDropsTheBuffer() {
        ActivityProjector projector = projector(burstConfig(2000, 256));
        assertEquals("kept",
                single(projector.project(chunk("llm_reasoning", Map.of("content", "kept")), TASK_ID)).summary());
        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", "dropped")), TASK_ID).isEmpty());

        projector.resetForTurn("task2");

        assertEquals(1, projector.phaseId(), "the phase counter is not reset");
        assertTrue(projector.flushPending("task2").isEmpty(), "the buffered tail is discarded by the reset");
    }

    @Test
    void aNewTurnResetsTheQueueBoundAndTheTruncationFlag() {
        ActivityProjector projector = projector(burstConfig(2000, 1));

        projector.project(chunk("tool_call", Map.of("tool_name", "a")), TASK_ID);
        assertEquals("truncated",
                single(projector.project(chunk("tool_call", Map.of("tool_name", "b")), TASK_ID)).kind());

        List<SubagentActivity> nextTurn =
                projector.project(chunk("tool_call", Map.of("tool_name", "c")), "task2");

        assertEquals(1, nextTurn.size());
        assertEquals("tool_call", nextTurn.get(0).kind(), "a new turn starts with a fresh budget");
        assertEquals("task2", nextTurn.get(0).taskId());
    }

    @Test
    void theSequenceNumberKeepsCountingAcrossTurns() {
        ActivityProjector projector = projector(config().build());

        SubagentActivity first = single(projector.project(chunk("tool_call", Map.of("tool_name", "a")), TASK_ID));
        SubagentActivity second =
                single(projector.project(chunk("tool_call", Map.of("tool_name", "b")), "task2"));

        assertEquals(1, first.seq());
        assertEquals(2, second.seq());
    }

    // ---------------------------------------------------------------- transcript

    private static TranscriptProjector transcript() {
        return new TranscriptProjector(SUBAGENT_ID, PARENT_SESSION_ID);
    }

    private static <T> T single(List<T> items) {
        assertEquals(1, items.size(), "expected exactly one item, got " + items);
        return items.get(0);
    }

    @Test
    void beginTurnOpensWithTheUserQuery() {
        SubagentMessage message = transcript().beginTurn(TASK_ID, "summarise the repository");

        assertEquals("user", message.role());
        assertEquals("", message.eventType());
        assertEquals("summarise the repository", message.content());
        assertEquals(SUBAGENT_ID, message.subagentId());
        assertEquals(PARENT_SESSION_ID, message.parentSessionId());
        assertEquals(1, message.seq());
        assertNull(message.reasoningContent());
    }

    @Test
    void aToolCallCarriesTheReasoningOfItsPhase() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");

        assertTrue(projector.project(chunk("llm_reasoning", Map.of("content", "I should read it")), TASK_ID)
                .isEmpty(), "reasoning is accumulated, not projected");
        SubagentMessage message = projector.project(chunk("tool_call",
                Map.of("tool_name", "read_file", "tool_call_id", "call-1", "arguments", "path=a.txt")), TASK_ID)
                .orElseThrow();

        assertEquals("assistant", message.role());
        assertEquals("chat.tool_call", message.eventType());
        assertEquals("read_file(path=a.txt)", message.content());
        assertEquals("I should read it", message.reasoningContent());
        assertEquals("read_file", message.toolName());
        assertEquals("call-1", message.toolCallId());
        assertEquals(1, message.phaseId());
        assertNotNull(message.extra());
        assertTrue(message.extra().containsKey("tool_call"));
    }

    @Test
    void aToolResultFallsBackToTheSerializedToolInfo() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");

        SubagentMessage message = projector.project(chunk("tool_output",
                Map.of("tool_name", "read_file", "status", "completed")), TASK_ID).orElseThrow();

        assertEquals("chat.tool_result", message.eventType());
        assertEquals(Boolean.TRUE, message.success());
        assertTrue(message.content().contains("read_file"), "the serialized info is the last resort content");
        assertNotNull(message.extra());
        assertTrue(message.extra().containsKey("tool_result"));
    }

    @Test
    void aToolResultPrefersItsRenderedTextOverTheSerializedInfo() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");

        SubagentMessage message = projector.project(chunk("tool_output",
                Map.of("tool_name", "read_file", "rendered_result", "the file body")), TASK_ID).orElseThrow();

        assertEquals("the file body", message.content());
    }

    @Test
    void anErrorChunkBecomesAChatError() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");

        SubagentMessage message = projector.project(
                chunk("error", Map.of("message", "model failed")), TASK_ID).orElseThrow();

        assertEquals("chat.error", message.eventType());
        assertEquals("model failed", message.content());
    }

    @Test
    void anUnrelatedChunkProducesNoTranscriptMessage() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");

        assertTrue(projector.project(chunk("llm_output", Map.of("content", "text")), TASK_ID).isEmpty());
        assertTrue(projector.project(chunk("answer", Map.of("output", "done")), TASK_ID).isEmpty());
        assertTrue(projector.project(null, TASK_ID).isEmpty());
    }

    @Test
    void endTurnEmitsTheFinalAnswerWithTheRemainingReasoning() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");
        projector.project(chunk("llm_reasoning", Map.of("content", "almost done")), TASK_ID);
        TurnOutputAggregator aggregator = new TurnOutputAggregator();
        aggregator.consume(chunk("llm_output", Map.of("content", "the answer")));

        SubagentMessage message = projector.endTurn(TASK_ID, aggregator);

        assertEquals("assistant", message.role());
        assertEquals("chat.final", message.eventType());
        assertEquals("the answer", message.content());
        assertEquals("almost done", message.reasoningContent());
    }

    @Test
    void endTurnFallsBackToTheAggregatedReasoningWhenNoReasoningChunkArrived() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");
        TurnOutputAggregator aggregator = new TurnOutputAggregator();
        aggregator.consume(chunk("llm_reasoning", Map.of("content", "  from the aggregator  ")));
        aggregator.consume(chunk("answer", Map.of("result_type", "answer", "output", "the answer")));

        SubagentMessage message = projector.endTurn(TASK_ID, aggregator);

        assertEquals("chat.final", message.eventType());
        assertEquals("from the aggregator", message.reasoningContent(), "the fallback text is stripped");
    }

    @Test
    void endTurnEmitsAChatErrorWhenTheStreamDeclaredAnError() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");
        TurnOutputAggregator aggregator = new TurnOutputAggregator();
        aggregator.consume(chunk("answer", Map.of("result_type", "error", "output", "boom")));

        SubagentMessage message = projector.endTurn(TASK_ID, aggregator);

        assertEquals("chat.error", message.eventType());
        assertEquals("boom", message.content());
    }

    @Test
    void endTurnUsesTheDefaultErrorTextWhenAnErrorCarriesNoOutput() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");
        TurnOutputAggregator aggregator = new TurnOutputAggregator();
        aggregator.consume(chunk("answer", Map.of("result_type", "error")));

        SubagentMessage message = projector.endTurn(TASK_ID, aggregator);

        assertEquals("chat.error", message.eventType());
        assertEquals("subagent error", message.content());
    }

    @Test
    void anAnswerPayloadSetsTheFinalContent() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");
        TurnOutputAggregator aggregator = new TurnOutputAggregator();
        aggregator.consume(chunk("llm_output", Map.of("content", "partial ")));
        aggregator.consume(chunk("answer", Map.of("result_type", "answer", "output", "complete answer")));

        SubagentMessage message = projector.endTurn(TASK_ID, aggregator);

        assertEquals("complete answer", message.content(), "the answer payload overrides the llm_output parts");
    }

    @Test
    void theTranscriptSequenceKeepsCountingAcrossTurns() {
        TranscriptProjector projector = transcript();
        SubagentMessage first = projector.beginTurn(TASK_ID, "first");
        TurnOutputAggregator aggregator = new TurnOutputAggregator();
        aggregator.consume(chunk("answer", Map.of("result_type", "answer", "output", "one")));
        SubagentMessage second = projector.endTurn(TASK_ID, aggregator);

        SubagentMessage next = projector.beginTurn("task2", "second");

        assertEquals(1, first.seq());
        assertEquals(2, second.seq());
        assertEquals(3, next.seq(), "the sequence number keeps counting across turns");
        assertEquals(0, next.phaseId(), "a turn without reasoning stays on the initial phase id");
    }

    @Test
    void aToolBoundaryClosesTheReasoningPhase() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "look at a.txt");
        projector.project(chunk("llm_reasoning", Map.of("content", "phase one")), TASK_ID);
        SubagentMessage call = projector.project(chunk("tool_call", Map.of("tool_name", "read_file")), TASK_ID)
                .orElseThrow();
        projector.project(chunk("llm_reasoning", Map.of("content", "phase two")), TASK_ID);
        SubagentMessage result = projector.project(chunk("tool_output", Map.of("tool_name", "read_file")), TASK_ID)
                .orElseThrow();

        assertEquals("phase one", call.reasoningContent());
        assertEquals("phase two", result.reasoningContent(), "reasoning after a tool call belongs to a new phase");
        assertEquals(1, call.phaseId());
        assertEquals(2, result.phaseId());
        assertFalse(result.phaseId() == call.phaseId());
    }

    @Test
    void aTurnResetKeepsPhaseIdsUnique() {
        TranscriptProjector projector = transcript();
        projector.beginTurn(TASK_ID, "first");
        projector.project(chunk("llm_reasoning", Map.of("content", "one")), TASK_ID);
        projector.endTurn(TASK_ID, new TurnOutputAggregator());
        projector.beginTurn("task2", "second");
        projector.project(chunk("llm_reasoning", Map.of("content", "two")), "task2");

        assertEquals(2, projector.phaseId());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.events.ActivityEmitter;
import com.openjiuwen.harness.subagent_runtime.events.SubagentStatusEvents;
import com.openjiuwen.harness.subagent_runtime.events.TranscriptEmitter;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import com.openjiuwen.harness.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end flow of the subagent runtime: a non-blocking spawn, a projected turn with status,
 * activity and transcript events on the parent stream, the persisted bucket and a follow-up turn
 * that appends to the same transcript.
 */
class SubagentRuntimeIntegrationTest {

    private static final long AWAIT_MILLIS = 10_000L;
    private static final String PARENT_SESSION_ID = "parent_it";
    private static final String SUBAGENT_TYPE = "explore_agent";

    @TempDir
    Path workspaceDir;

    // ---------------------------------------------------------------- fixtures

    /** Parent session backed by a real state map and a recorded stream. */
    private static final class RecordingSession implements AgentSessionApi {
        private final String sessionId;
        private final Map<String, Object> state = new ConcurrentHashMap<>();
        private final List<OutputSchema> events = Collections.synchronizedList(new ArrayList<>());

        private RecordingSession(String sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> data) {
            if (data != null) {
                state.putAll(data);
            }
        }

        @Override
        public void writeStream(Object data) {
            if (data instanceof OutputSchema schema) {
                events.add(schema);
            }
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }

        private List<OutputSchema> events() {
            synchronized (events) {
                return new ArrayList<>(events);
            }
        }
    }

    /**
     * Subagent that emits the five-chunk turn body and, when the gate is closed, parks inside
     * {@code stream} so the non-blocking spawn can be observed deterministically.
     */
    private static DeepAgent streamingSubagent(CountDownLatch entered, CountDownLatch release,
            AtomicInteger turns) {
        DeepAgent subagent = mock(DeepAgent.class);
        when(subagent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class)))
                .thenAnswer(invocation -> {
                    turns.incrementAndGet();
                    entered.countDown();
                    if (!release.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException("gate was never released");
                    }
                    return chunks().iterator();
                });
        return subagent;
    }

    private static List<Object> chunks() {
        return List.of(
                chunk("llm_reasoning", Map.of("content", "think")),
                chunk("tool_call", Map.of("tool_name", "search", "tool_call_id", "call-1",
                        "arguments", Map.of("q", "hello"))),
                chunk("tool_output", Map.of("tool_name", "search", "tool_call_id", "call-1",
                        "status", "completed", "summary", "found 3 hits")),
                chunk("llm_output", Map.of("content", "answer")),
                chunk("answer", Map.of("result_type", "answer", "output", "done")));
    }

    private static Map<String, Object> chunk(String type, Map<String, Object> payload) {
        return Map.of("type", type, "payload", payload);
    }

    private DeepAgent parentAgent(DeepAgent subagent) {
        DeepAgent parent = mock(DeepAgent.class);
        when(parent.getWorkspace()).thenReturn(new Workspace(workspaceDir.toString(), "cn"));
        when(parent.createSubagent(any(String.class), any(String.class))).thenReturn(subagent);
        return parent;
    }

    // ---------------------------------------------------------------- event helpers

    private static List<String> eventTypes(List<OutputSchema> events) {
        List<String> types = new ArrayList<>(events.size());
        for (OutputSchema event : events) {
            types.add(event.getType());
        }
        return types;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadOf(OutputSchema event) {
        Map<String, Object> wrapper = (Map<String, Object>) event.getPayload();
        return (Map<String, Object>) wrapper.get(event.getType());
    }

    private static List<Map<String, Object>> payloadsOfType(List<OutputSchema> events, String type) {
        List<Map<String, Object>> payloads = new ArrayList<>();
        for (OutputSchema event : events) {
            if (type.equals(event.getType())) {
                payloads.add(payloadOf(event));
            }
        }
        return payloads;
    }

    private static List<Map<String, Object>> messagesWithRole(List<OutputSchema> events, String role) {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> message : payloadsOfType(events, TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE)) {
            if (role.equals(message.get("role"))) {
                messages.add(message);
            }
        }
        return messages;
    }

    private static Map<String, Object> bucketOf(RecordingSession session) {
        Object raw = session.getState(SubagentPersistence.SUBAGENTS_KEY);
        assertTrue(raw instanceof Map<?, ?>, "the parent state must hold the subagents bucket");
        @SuppressWarnings("unchecked")
        Map<String, Object> bucket = (Map<String, Object>) raw;
        return bucket;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sectionOf(Map<String, Object> bucket, String key) {
        Object section = bucket.get(key);
        assertTrue(section instanceof Map<?, ?>, "bucket section " + key + " must be a map");
        return (Map<String, Object>) section;
    }

    // ---------------------------------------------------------------- end to end

    @Test
    void spawnIsNonBlockingAndTheTurnProjectsIntoParentEventsAndBucket() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger turns = new AtomicInteger();
        RecordingSession session = new RecordingSession(PARENT_SESSION_ID);
        SubagentControl control = new SubagentControl(
                parentAgent(streamingSubagent(entered, release, turns)), PARENT_SESSION_ID,
                SubagentRuntimeConfig.defaults(), session);
        try {
            // 1. spawn returns before the turn finishes
            long startedNanos = System.nanoTime();
            SpawnResult spawn = control.spawn(SUBAGENT_TYPE, "look at the code", null, null, null);
            long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
            String subagentId = spawn.subagentId();

            assertNotNull(spawn);
            assertTrue(elapsedMillis < 1_000L, "spawn blocked for " + elapsedMillis + "ms");
            assertFalse(spawn.status().isFinal(), "spawn must not report a terminal status");
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the turn never started");

            // 2. waitFor collects the terminal status and the answer
            release.countDown();
            WaitResult waitResult = control.waitFor(List.of(subagentId), null);

            assertEquals(SubagentStatusKind.COMPLETED, waitResult.statuses().get(subagentId).kind());
            assertEquals("done", waitResult.results().get(subagentId));
            assertFalse(waitResult.timedOut());
            assertTrue(control.awaitQuiescent(AWAIT_MILLIS), "the control never became quiescent");
            assertTrue(control.awaitEventsIdle(AWAIT_MILLIS), "the dispatcher never drained");

            // 3. parent stream order: running status, activity, transcript, completed status
            List<OutputSchema> events = session.events();
            assertEquals(List.of(
                    SubagentStatusEvents.SUBAGENT_UPDATED_EVENT_TYPE,
                    TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE,
                    ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE,
                    ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE,
                    TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE,
                    ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE,
                    TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE,
                    TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE,
                    SubagentStatusEvents.SUBAGENT_UPDATED_EVENT_TYPE), eventTypes(events));

            List<Map<String, Object>> statuses =
                    payloadsOfType(events, SubagentStatusEvents.SUBAGENT_UPDATED_EVENT_TYPE);
            assertEquals("running", statuses.get(0).get("status"));
            assertEquals("idle", statuses.get(statuses.size() - 1).get("status"));
            assertEquals("completed", statuses.get(statuses.size() - 1).get("turn_outcome"));
            assertEquals(subagentId, statuses.get(0).get("subagent_id"));

            List<Map<String, Object>> activities =
                    payloadsOfType(events, ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE);
            assertEquals(List.of("thinking", "tool_call", "tool_result"),
                    activities.stream().map(activity -> activity.get("kind")).toList());
            assertEquals(subagentId, activities.get(0).get("subagent_id"));
            assertEquals("search", activities.get(1).get("tool_name"));
            assertEquals(Boolean.TRUE, activities.get(2).get("ok"));

            List<Map<String, Object>> messages =
                    payloadsOfType(events, TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE);
            assertEquals(List.of("", "chat.tool_call", "chat.tool_result", "chat.final"),
                    messages.stream().map(message -> message.get("event_type")).toList());
            assertEquals("user", messages.get(0).get("role"));
            assertEquals("look at the code", messages.get(0).get("content"));
            assertEquals("think", messages.get(1).get("reasoning_content"));
            assertEquals("done", messages.get(3).get("content"));
            assertEquals(PARENT_SESSION_ID, messages.get(0).get("parent_session_id"));

            // the thinking activity and the tool-call activity of one chunk precede its transcript
            assertTrue(indexOfKind(events, "thinking") < indexOfEventType(events,
                    TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE, "chat.tool_call"));
            assertTrue(indexOfKind(events, "tool_call") < indexOfEventType(events,
                    TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE, "chat.tool_call"));

            // 4. persisted bucket shape
            Map<String, Object> bucket = bucketOf(session);
            assertEquals(1, sectionOf(bucket, "records").size());
            assertEquals(1, sectionOf(bucket, "turns").size());
            assertTrue(((Number) bucket.get("revision")).intValue() >= 1, "revision must advance");
            @SuppressWarnings("unchecked")
            Map<String, Object> turnSection = sectionOf(bucket, "turns");
            List<?> turnRows = (List<?>) turnSection.get(subagentId);
            assertNotNull(turnRows, "the turn of this subagent must be persisted");
            assertEquals(1, turnRows.size());
            assertEquals("completed", ((Map<?, ?>) turnRows.get(0)).get("closed_reason"));
            assertEquals("done", ((Map<?, ?>) turnRows.get(0)).get("answer"));
            assertFalse(sectionOf(bucket, "activities").isEmpty(), "tool activities must be persisted");
        } finally {
            release.countDown();
            control.close();
        }
    }

    @Test
    void sendInputAppendsASecondTranscriptEntry() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        release.countDown();
        AtomicInteger turns = new AtomicInteger();
        RecordingSession session = new RecordingSession(PARENT_SESSION_ID);
        SubagentControl control = new SubagentControl(
                parentAgent(streamingSubagent(entered, release, turns)), PARENT_SESSION_ID,
                SubagentRuntimeConfig.defaults(), session);
        try {
            SpawnResult spawn = control.spawn(SUBAGENT_TYPE, "first question", null, null, null);
            String subagentId = spawn.subagentId();
            assertEquals(SubagentStatusKind.COMPLETED,
                    control.waitFor(List.of(subagentId), null).statuses().get(subagentId).kind());

            control.sendInput(subagentId, "second question", false);
            assertEquals(SubagentStatusKind.COMPLETED,
                    control.waitFor(List.of(subagentId), null).statuses().get(subagentId).kind());
            assertTrue(control.awaitQuiescent(AWAIT_MILLIS), "the control never became quiescent");
            assertTrue(control.awaitEventsIdle(AWAIT_MILLIS), "the dispatcher never drained");

            List<Map<String, Object>> userMessages = messagesWithRole(session.events(), "user");
            assertEquals(2, userMessages.size(), "a second turn must append, not overwrite");
            assertEquals(List.of("first question", "second question"),
                    userMessages.stream().map(message -> message.get("content")).toList());
            assertTrue(((Number) userMessages.get(0).get("seq")).intValue()
                    < ((Number) userMessages.get(1).get("seq")).intValue(), "sequence numbers must increase");
            assertEquals(2, turns.get(), "each input must start exactly one turn");

            @SuppressWarnings("unchecked")
            List<?> turnRows = (List<?>) sectionOf(bucketOf(session), "turns").get(subagentId);
            assertNotNull(turnRows);
            assertEquals(2, turnRows.size(), "both turns must be persisted");
        } finally {
            control.close();
        }
    }

    // ---------------------------------------------------------------- ordering helpers

    private static int indexOfEventType(List<OutputSchema> events, String type, String eventType) {
        for (int index = 0; index < events.size(); index++) {
            OutputSchema event = events.get(index);
            if (!type.equals(event.getType())) {
                continue;
            }
            if (eventType == null || eventType.equals(payloadOf(event).get("event_type"))) {
                return index;
            }
        }
        return -1;
    }

    private static int indexOfKind(List<OutputSchema> events, String kind) {
        for (int index = 0; index < events.size(); index++) {
            OutputSchema event = events.get(index);
            if (!ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE.equals(event.getType())) {
                continue;
            }
            if (kind.equals(payloadOf(event).get("kind"))) {
                return index;
            }
        }
        return -1;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.subagent_runtime.events.ActivityEmitter;
import com.openjiuwen.harness.subagent_runtime.events.SubagentEventDispatcher;
import com.openjiuwen.harness.subagent_runtime.events.SubagentStatusEvents;
import com.openjiuwen.harness.subagent_runtime.events.TranscriptEmitter;
import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Covers the single-writer parent-stream dispatcher: offer-order preservation, the bounded
 * activity channel, the write-failure circuit breaker and the idle anchor.
 */
class SubagentEventDispatcherTest {

    private static final long AWAIT_MILLIS = 10_000L;
    private static final String PARENT_SESSION_ID = "parent1";

    // ---------------------------------------------------------------- fixtures

    /**
     * Session that records every written event in arrival order.
     */
    private static AgentSessionApi recordingSession(List<OutputSchema> sink) {
        AgentSessionApi session = mock(AgentSessionApi.class);
        doAnswer(invocation -> {
            sink.add(invocation.getArgument(0));
            return null;
        }).when(session).writeStream(any());
        return session;
    }

    /**
     * Session whose {@code writeStream} always fails, counting the attempts.
     */
    private static AgentSessionApi failingSession(AtomicInteger attempts) {
        AgentSessionApi session = mock(AgentSessionApi.class);
        doAnswer(invocation -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("stream is gone");
        }).when(session).writeStream(any());
        return session;
    }

    private static SubagentActivity activity(int seq) {
        return SubagentActivity.builder()
                .subagentId("sub1")
                .taskId("task1")
                .seq(seq)
                .kind("tool_call")
                .summary("tool_" + seq)
                .atMs(1.0d)
                .build();
    }

    private static SubagentMessage message(int seq) {
        return SubagentMessage.builder()
                .subagentId("sub1")
                .parentSessionId(PARENT_SESSION_ID)
                .taskId("task1")
                .seq(seq)
                .role("assistant")
                .eventType("chat.final")
                .content("answer " + seq)
                .atMs(1.0d)
                .build();
    }

    private static Map<String, Object> status(String subagentId) {
        Map<String, Object> projection = new LinkedHashMap<>();
        projection.put("subagent_id", subagentId);
        projection.put("status", "running");
        return projection;
    }

    private static String eventTypeOf(OutputSchema event) {
        return event.getType();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadOf(OutputSchema event) {
        return (Map<String, Object>) event.getPayload();
    }

    // ---------------------------------------------------------------- ordering

    @Test
    void eventsReachTheSessionInOfferOrder() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 20; seq++) {
                dispatcher.offerStatus(status("sub1"));
                dispatcher.offerActivity(activity(seq));
                dispatcher.offerTranscript(message(seq));
            }

            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");
            assertEquals(60, written.size());
            for (int index = 0; index < 60; index += 3) {
                assertEquals(SubagentStatusEvents.SUBAGENT_UPDATED_EVENT_TYPE, eventTypeOf(written.get(index)),
                        "status " + index + " arrived out of order");
                assertEquals(ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE, eventTypeOf(written.get(index + 1)),
                        "activity " + index + " arrived out of order");
                assertEquals(TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE, eventTypeOf(written.get(index + 2)),
                        "transcript " + index + " arrived out of order");
            }
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void concurrentOffersNeverInterleaveOneWritersEvents() throws Exception {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 4096);
        int threads = 4;
        int eventsPerThread = 50;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        try {
            for (int thread = 0; thread < threads; thread++) {
                int threadIndex = thread;
                Thread producer = new Thread(() -> {
                    try {
                        start.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
                        for (int index = 0; index < eventsPerThread; index++) {
                            dispatcher.offerActivity(activity(threadIndex * 1000 + index));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
                producer.setDaemon(true);
                producer.start();
            }
            start.countDown();
            assertTrue(done.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "producers never finished");

            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");
            assertEquals(threads * eventsPerThread, written.size());
            for (int thread = 0; thread < threads; thread++) {
                List<Integer> sequences = new ArrayList<>();
                for (OutputSchema event : written) {
                    Map<String, Object> payload = payloadOf(event);
                    Map<String, Object> projection =
                            (Map<String, Object>) payload.get(ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE);
                    int seq = ((Number) projection.get("seq")).intValue();
                    if (seq / 1000 == thread) {
                        sequences.add(seq);
                    }
                }
                assertEquals(eventsPerThread, sequences.size());
                for (int index = 1; index < sequences.size(); index++) {
                    assertTrue(sequences.get(index) > sequences.get(index - 1),
                            "one producer's events arrived out of order");
                }
            }
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void eventsOfferedWithoutABoundSessionAreDiscarded() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> null, PARENT_SESSION_ID, 256);
        try {
            dispatcher.offerActivity(activity(1));
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "a discarded event must still count as done");
            assertTrue(written.isEmpty());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void theEventPayloadIsWrappedUnderItsEventType() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            dispatcher.offerStatus(status("sub1"));
            dispatcher.offerTranscript(message(1));
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS));

            assertEquals(2, written.size());
            assertTrue(payloadOf(written.get(0)).containsKey(SubagentStatusEvents.SUBAGENT_UPDATED_EVENT_TYPE));
            assertTrue(payloadOf(written.get(1)).containsKey(TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE));
            assertEquals(0, written.get(0).getIndex());
        } finally {
            dispatcher.close();
        }
    }

    // ---------------------------------------------------------------- bounded activity channel

    @Test
    void theOldestQueuedActivityIsDroppedWhenTheChannelIsFull() {
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = mock(AgentSessionApi.class);
        doAnswer(invocation -> {
            entered.countDown();
            try {
                gate.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            written.add(invocation.getArgument(0));
            return null;
        }).when(session).writeStream(any());
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 3);
        try {
            dispatcher.offerActivity(activity(1));
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the writer never started");
            for (int seq = 2; seq <= 6; seq++) {
                dispatcher.offerActivity(activity(seq));
            }
            assertEquals(2, dispatcher.droppedActivities(), "five offers against a bound of three drop two");
            gate.countDown();

            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");
            List<Integer> sequences = new ArrayList<>();
            for (OutputSchema event : written) {
                Map<String, Object> projection = (Map<String, Object>) payloadOf(event)
                        .get(ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE);
                sequences.add(((Number) projection.get("seq")).intValue());
            }
            assertEquals(List.of(1, 4, 5, 6), sequences,
                    "the in-flight event is written and the two oldest queued ones were evicted");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            gate.countDown();
            dispatcher.close();
        }
    }

    @Test
    void statusAndTranscriptEventsAreNotDroppedWhenTheirChannelIsFull() {
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = mock(AgentSessionApi.class);
        doAnswer(invocation -> {
            entered.countDown();
            try {
                gate.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            attempts.incrementAndGet();
            return null;
        }).when(session).writeStream(any());
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 8);
        try {
            dispatcher.offerStatus(status("sub1"));
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the writer never started");
            int offers = SubagentEventDispatcher.LOSS_FREE_QUEUE_CAPACITY + 10;
            for (int index = 0; index < offers; index++) {
                dispatcher.offerStatus(status("sub1"));
            }
            gate.countDown();
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");

            assertEquals(1 + SubagentEventDispatcher.LOSS_FREE_QUEUE_CAPACITY, attempts.get(),
                    "a full status channel refuses new events instead of evicting queued ones");
            assertEquals(0, dispatcher.droppedActivities());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            gate.countDown();
            dispatcher.close();
        }
    }

    // ---------------------------------------------------------------- circuit breaker

    @Test
    void theActivityChannelStopsAfterThreeConsecutiveWriteFailures() {
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = failingSession(attempts);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 6; seq++) {
                dispatcher.offerActivity(activity(seq));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");

            assertTrue(dispatcher.activityDisabled(), "three failures must disable the channel");
            assertEquals(SubagentEventDispatcher.MAX_CONSECUTIVE_FAILURES, attempts.get(),
                    "no write is attempted after the channel was disabled");
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void oneFailingChannelLeavesTheOthersWriting() {
        AtomicInteger statusWrites = new AtomicInteger(0);
        AgentSessionApi session = mock(AgentSessionApi.class);
        doAnswer(invocation -> {
            OutputSchema event = invocation.getArgument(0);
            if (ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE.equals(event.getType())) {
                throw new IllegalStateException("activity stream is gone");
            }
            statusWrites.incrementAndGet();
            return null;
        }).when(session).writeStream(any());
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 4; seq++) {
                dispatcher.offerActivity(activity(seq));
            }
            for (int index = 0; index < 4; index++) {
                dispatcher.offerStatus(status("sub1"));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");

            assertTrue(dispatcher.activityDisabled());
            assertFalse(dispatcher.statusDisabled(), "the status channel keeps working");
            assertEquals(4, statusWrites.get());
            assertTrue(dispatcher.droppedActivities() == 0, "failures are not counted as queue drops");
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void consecutiveSuccessesResetTheFailureCounter() {
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = mock(AgentSessionApi.class);
        doAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            // Two failures, one success, then failures again: the counter must restart.
            if (attempt != 3) {
                throw new IllegalStateException("flaky stream");
            }
            return null;
        }).when(session).writeStream(any());
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 5; seq++) {
                dispatcher.offerActivity(activity(seq));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");

            assertFalse(dispatcher.activityDisabled(),
                    "a success inside the streak resets the failure counter");
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void theTranscriptChannelStopsAfterThreeConsecutiveWriteFailures() {
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = failingSession(attempts);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 5; seq++) {
                dispatcher.offerTranscript(message(seq));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");

            assertTrue(dispatcher.transcriptDisabled());
            assertEquals(SubagentEventDispatcher.MAX_CONSECUTIVE_FAILURES, attempts.get());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void theStatusChannelStopsAfterThreeConsecutiveWriteFailures() {
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = failingSession(attempts);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int index = 0; index < 5; index++) {
                dispatcher.offerStatus(status("sub1"));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");

            assertTrue(dispatcher.statusDisabled());
            assertEquals(SubagentEventDispatcher.MAX_CONSECUTIVE_FAILURES, attempts.get());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void aDisabledChannelIgnoresFurtherOffers() {
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = failingSession(attempts);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 3; seq++) {
                dispatcher.offerActivity(activity(seq));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS));
            dispatcher.offerActivity(activity(4));

            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "an ignored offer leaves nothing pending");
            assertEquals(SubagentEventDispatcher.MAX_CONSECUTIVE_FAILURES, attempts.get());
        } finally {
            dispatcher.close();
        }
    }

    // ---------------------------------------------------------------- idle anchor

    @Test
    void awaitIdleReturnsImmediatelyWhenNothingIsQueued() {
        AgentSessionApi session = recordingSession(Collections.synchronizedList(new ArrayList<>()));
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            assertTrue(dispatcher.awaitIdle(0L), "an empty dispatcher is idle without waiting");
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void awaitIdleReportsTrueOnlyAfterTheLastEventWasWritten() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            for (int seq = 1; seq <= 10; seq++) {
                dispatcher.offerTranscript(message(seq));
            }
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS), "the dispatcher never drained");
            assertEquals(10, written.size(), "awaitIdle must not return before the last write");
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void closeDrainsTheQueuedEventsBeforeReturning() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);

        for (int seq = 1; seq <= 5; seq++) {
            dispatcher.offerActivity(activity(seq));
        }
        dispatcher.close();

        assertEquals(5, written.size(), "closing must not drop queued events");
        dispatcher.offerActivity(activity(6));
        assertEquals(5, written.size(), "a closed dispatcher accepts nothing");
    }

    // ---------------------------------------------------------------- emitters

    @Test
    void aSingleWriteFailureLeavesTheChannelEnabled() {
        AtomicInteger attempts = new AtomicInteger(0);
        AgentSessionApi session = failingSession(attempts);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 2);
        ActivityEmitter emitter = new ActivityEmitter(dispatcher);
        try {
            emitter.emit(activity(1));
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS));

            assertFalse(emitter.disabled(), "one failure must not disable the channel");
            assertEquals(0, emitter.dropped());
            assertEquals(1, attempts.get());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void theTranscriptEmitterHonoursTheTranscriptSwitch() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            TranscriptEmitter off = new TranscriptEmitter(dispatcher,
                    SubagentRuntimeConfig.builder().enableTranscriptStream(false).build());
            off.emit(message(1));
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS));
            assertTrue(written.isEmpty(), "the transcript switch must suppress emission");

            TranscriptEmitter on = new TranscriptEmitter(dispatcher, SubagentRuntimeConfig.defaults());
            on.emit(message(2));
            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS));
            assertEquals(1, written.size());
            assertEquals(TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE, eventTypeOf(written.get(0)));
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void emittersIgnoreNullEvents() {
        List<OutputSchema> written = Collections.synchronizedList(new ArrayList<>());
        AgentSessionApi session = recordingSession(written);
        SubagentEventDispatcher dispatcher =
                new SubagentEventDispatcher(() -> session, PARENT_SESSION_ID, 256);
        try {
            new ActivityEmitter(dispatcher).emit(null);
            new TranscriptEmitter(dispatcher, SubagentRuntimeConfig.defaults()).emit(null);
            dispatcher.offerStatus(null);

            assertTrue(dispatcher.awaitIdle(AWAIT_MILLIS));
            assertTrue(written.isEmpty());
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void theActivityPayloadKeepsTheUnsetOptionalFieldsOut() {
        Map<String, Object> payload = ActivityEmitter.buildActivityPayload(activity(1));

        assertEquals("sub1", payload.get("subagent_id"));
        assertEquals("tool_call", payload.get("kind"));
        assertFalse(payload.containsKey("tool_name"), "an unset optional field must not reach the wire");
        assertFalse(payload.containsKey("dropped"));
        assertTrue(ActivityEmitter.buildActivityPayload(null).isEmpty());
    }
}

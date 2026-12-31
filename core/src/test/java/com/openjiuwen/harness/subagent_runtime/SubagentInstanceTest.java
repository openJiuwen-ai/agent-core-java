/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.model.UserInputOp;
import com.openjiuwen.harness.subagent_runtime.project.TurnOutputAggregator;
import com.openjiuwen.harness.subagent_runtime.status.StatusReceiver;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.mockito.ArgumentMatchers;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers the serial op loop, the state transitions and the eviction predicates of one instance.
 */
class SubagentInstanceTest {

    private static final long AWAIT_MILLIS = 5_000L;

    private static AgentSessionApi noopSession() {
        return mock(AgentSessionApi.class);
    }

    private static DeepAgent streamingAgent(List<Object> chunks) {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> chunks.iterator());
        return agent;
    }

    private static DeepAgent streamingAgent(List<Object> chunks, CountDownLatch entered, CountDownLatch release) {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            entered.countDown();
            try {
                release.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("stream interrupted", e);
            }
            return chunks.iterator();
        });
        return agent;
    }

    private static DeepAgent failingAgent(RuntimeException failure) {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenThrow(failure);
        return agent;
    }

    private static Map<String, Object> chunk(String type, Map<String, Object> payload) {
        return Map.of("type", type, "payload", payload);
    }

    private static SubagentInstanceParams.Builder params(DeepAgent agent) {
        return SubagentInstanceParams.builder()
                .subagentId("parent1_sub_code_agent")
                .subagentType("code_agent")
                .displayName("Coder")
                .role("writes code")
                .parentSessionId("parent1")
                .agent(agent)
                .sessionFactory(SubagentInstanceTest::noopSession)
                .runningSemaphore(new Semaphore(4))
                .workerPool(SubagentExecutors.workerPool(2))
                .turnPool(SubagentExecutors.turnPool(2))
                .turnTimeoutMillis(SubagentRuntimeConfig.DEFAULT_TURN_TIMEOUT_MS);
    }

    private static void awaitFinal(SubagentInstance instance, SubagentStatusKind expected) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MILLIS);
        StatusReceiver receiver = instance.subscribeStatus();
        while (receiver.current().kind() != expected) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                break;
            }
            receiver.awaitChange(remaining);
        }
        assertEquals(expected, receiver.current().kind(),
                "instance never reached " + expected + ", current=" + instance.agentStatus());
    }

    private static void awaitTurnCount(SubagentInstance instance, int expected, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (instance.turnCount() < expected && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(expected, instance.turnCount());
    }

    private static void awaitTurnCount(SubagentInstance instance, int expected) {
        awaitTurnCount(instance, expected, AWAIT_MILLIS);
    }

    /**
     * Spins until the instance reports no active turn, i.e. both the turn future completed and the
     * worker thread finished its bookkeeping. The turn counter is bumped inside the turn body, so
     * it can be observed before the worker has fully released the turn.
     */
    private static void awaitIdle(SubagentInstance instance) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MILLIS);
        while (instance.hasActiveTurn() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertFalse(instance.hasActiveTurn(), "instance never became idle");
    }

    @Test
    void singleTurnCompletesWithAggregatedOutput() {
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("llm_output", Map.of("content", "hello ")),
                chunk("llm_output", Map.of("content", "world")),
                chunk("answer", Map.of("result_type", "answer", "output", "hello world"))
        ))).build(), null);

        instance.enqueue(new UserInputOp("do it", "task1"));
        awaitFinal(instance, SubagentStatusKind.COMPLETED);

        assertEquals("hello world", instance.lastOutput());
        assertEquals("task1", instance.lastTaskId());
        assertEquals(SubagentStatusKind.COMPLETED, instance.agentStatus().kind());
        assertEquals("hello world", instance.agentStatus().message());
        instance.shutdown("manual");
    }

    @Test
    void llmOutputChunksAccumulateWithoutAnswer() {
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("llm_output", Map.of("content", "a")),
                chunk("llm_output", Map.of("content", "b"))
        ))).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.COMPLETED);

        assertEquals("ab", instance.lastOutput());
        instance.shutdown("manual");
    }

    @Test
    void streamErrorResultTypeBecomesErrored() {
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("answer", Map.of("result_type", "error", "output", "boom"))
        ))).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.ERRORED);

        assertEquals("boom", instance.agentStatus().message());
        assertEquals(null, instance.lastOutput());
        instance.shutdown("manual");
    }

    @Test
    void streamErrorWithoutOutputUsesFallbackMessage() {
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("answer", Map.of("result_type", "error", "content", ""))
        ))).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.ERRORED);

        assertEquals("subagent stream reported error", instance.agentStatus().message());
        instance.shutdown("manual");
    }

    @Test
    void turnTimeoutSetsTimeoutCodeAndRequestsCancellation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DeepAgent agent = streamingAgent(List.of(), entered, release);
        AgentSessionApi session = noopSession();
        SubagentInstance instance = new SubagentInstance(params(agent)
                .sessionFactory(() -> session)
                .turnTimeoutMillis(100L)
                .build(), null);

        instance.enqueue(new UserInputOp("slow", "task1"));
        assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        awaitFinal(instance, SubagentStatusKind.ERRORED);

        assertEquals("TIMEOUT", instance.agentStatus().errorCode());
        assertEquals("turn timeout", instance.agentStatus().message());
        release.countDown();
        instance.shutdown("manual");
    }

    @Test
    void interruptPublishesInterruptedWithoutRethrowing() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DeepAgent agent = streamingAgent(List.of(), entered, release);
        SubagentInstance instance = new SubagentInstance(params(agent).build(), null);

        instance.enqueue(new UserInputOp("long", "task1"));
        assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        assertTrue(instance.interrupt());
        assertEquals(SubagentStatusKind.INTERRUPTED, instance.agentStatus().kind());

        release.countDown();
        instance.shutdown("manual");
        assertEquals(SubagentStatusKind.CLOSED, instance.agentStatus().kind());
        assertTrue(instance.isClosed());
        assertEquals("manual", instance.agentStatus().closeReason());
    }

    @Test
    void interruptWithoutRunningTurnReturnsFalse() {
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of())).build(), null);

        assertFalse(instance.interrupt());
    }

    @Test
    void queuedOpsRunSerially() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        List<String> order = new ArrayList<>();
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            int active = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(active, Math::max);
            Map<String, Object> inputs = invocation.getArgument(0);
            order.add(String.valueOf(inputs.get("query")));
            if (order.size() == 1) {
                entered.countDown();
                try {
                    release.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            concurrent.decrementAndGet();
            return List.of(chunk("answer", Map.of("result_type", "answer", "output", "done"))).iterator();
        });

        SubagentInstance instance = new SubagentInstance(params(agent).build(), null);
        instance.enqueue(new UserInputOp("first", "task1"));
        instance.enqueue(new UserInputOp("second", "task2"));

        assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        release.countDown();
        awaitTurnCount(instance, 2);

        assertEquals(List.of("first", "second"), order);
        assertEquals(1, maxConcurrent.get());
        assertEquals("task2", instance.lastTaskId());
        instance.shutdown("manual");
    }

    @Test
    void hooksSeeStreamStartChunkAndTurnEnd() {
        List<String> events = new ArrayList<>();
        AtomicReference<String> seenOutput = new AtomicReference<>();
        SubagentInstance.Hooks hooks = new SubagentInstance.Hooks() {
            @Override
            public void onChunk(Object chunkValue) {
                events.add("chunk");
            }

            @Override
            public void onTurnStart(AgentSessionApi turnSession) {
                events.add("start");
            }

            @Override
            public void onTurnStreamStart(UserInputOp op) {
                events.add("streamStart");
            }

            @Override
            public void onTurnStreamEnd(UserInputOp op, TurnOutputAggregator aggregator) {
                events.add("streamEnd");
                seenOutput.set(aggregator.output());
            }

            @Override
            public void onTurnFinished(AgentSessionApi turnSession, boolean succeeded) {
                events.add("finished:" + succeeded);
            }
        };
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("answer", Map.of("result_type", "answer", "output", "ok"))
        ))).build(), hooks);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitTurnCount(instance, 1);

        assertEquals("ok", seenOutput.get());
        assertEquals(0, events.indexOf("start"));
        assertEquals(1, events.indexOf("streamStart"));
        assertEquals(2, events.indexOf("chunk"));
        assertEquals(3, events.indexOf("streamEnd"));
        assertTrue(events.contains("finished:true"));
        instance.shutdown("manual");
    }

    @Test
    void statusChangeHookFiresAfterChannelUpdate() {
        List<int[]> observed = new ArrayList<>();
        SubagentInstance[] holder = new SubagentInstance[1];
        SubagentInstance.Hooks hooks = new SubagentInstance.Hooks() {
            @Override
            public void onStatusChanged(SubagentStatus status) {
                observed.add(new int[] {status.kind() == SubagentStatusKind.RUNNING ? 1 : 0,
                        holder[0].agentStatus().kind() == status.kind() ? 1 : 0});
            }
        };
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("answer", Map.of("result_type", "answer", "output", "ok"))
        ))).build(), hooks);
        holder[0] = instance;

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitTurnCount(instance, 1);

        assertFalse(observed.isEmpty());
        for (int[] sample : observed) {
            assertEquals(1, sample[1], "channel must be updated before the hook runs");
        }
        instance.shutdown("manual");
    }

    @Test
    void shutdownPublishesClosedReasonAndClosesChannel() {
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(
                chunk("answer", Map.of("result_type", "answer", "output", "ok"))
        ))).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.COMPLETED);
        instance.shutdown("parent_ended");
        instance.shutdown("parent_ended");

        assertTrue(instance.isClosed());
        assertEquals(SubagentStatusKind.CLOSED, instance.agentStatus().kind());
        assertEquals("parent_ended", instance.agentStatus().closeReason());
    }

    @Test
    void shutdownDropsQueuedInputThatNeverStarted() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger turns = new AtomicInteger();
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            turns.incrementAndGet();
            entered.countDown();
            try {
                release.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of(chunk("answer", Map.of("result_type", "answer", "output", "ok"))).iterator();
        });
        SubagentInstance instance = new SubagentInstance(params(agent).build(), null);

        instance.enqueue(new UserInputOp("first", "task1"));
        assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        instance.enqueue(new UserInputOp("second", "task2"));
        release.countDown();
        instance.shutdown("manual");

        assertEquals(1, turns.get());
        assertTrue(instance.isClosed());
    }

    @Test
    void evictionMatrixFollowsTheStatusAndQueueState() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(), entered, release))
                .build(), null);

        // Fresh instance: PENDING_INIT, empty queue, no turn -> evictable, but PENDING_INIT still
        // counts as pending work while no turn has been claimed yet.
        assertTrue(instance.isEvictable());
        assertTrue(instance.hasPendingWork());
        assertFalse(instance.hasActiveTurn());

        instance.enqueue(new UserInputOp("q", "task1"));
        assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));

        // RUNNING with a live turn -> never evictable, and pending work is reported.
        assertEquals(SubagentStatusKind.RUNNING, instance.agentStatus().kind());
        assertFalse(instance.isEvictable());
        assertTrue(instance.hasPendingWork());
        assertTrue(instance.hasActiveTurn());

        release.countDown();
        awaitTurnCount(instance, 1);
        awaitIdle(instance);

        // COMPLETED with an idle queue and no live turn -> evictable again.
        assertEquals(SubagentStatusKind.COMPLETED, instance.agentStatus().kind());
        assertTrue(instance.isEvictable());
        assertFalse(instance.hasPendingWork());
        assertFalse(instance.hasActiveTurn());

        instance.shutdown("manual");
        // CLOSED is never evictable and never reports pending work.
        assertFalse(instance.isEvictable());
        assertFalse(instance.hasPendingWork());
    }

    @Test
    void pendingInitWithLiveTurnIsNotEvictable() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentInstance instance = new SubagentInstance(params(streamingAgent(List.of(), entered, release))
                .build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        // Move the status back to PENDING_INIT while the turn is still alive.
        instance.publishStatus(SubagentStatus.pendingInit());

        assertFalse(instance.isEvictable());
        assertTrue(instance.hasPendingWork());
        assertTrue(instance.hasActiveTurn());

        release.countDown();
        instance.shutdown("manual");
    }

    @Test
    void concurrencySlotQueuesTurnsWithoutReportingIdle() throws Exception {
        Semaphore slot = new Semaphore(1);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            firstEntered.countDown();
            try {
                releaseFirst.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            active.decrementAndGet();
            return List.of(chunk("answer", Map.of("result_type", "answer", "output", "ok"))).iterator();
        });

        SubagentInstance first = new SubagentInstance(params(agent).runningSemaphore(slot).build(), null);
        SubagentInstance second = new SubagentInstance(params(agent).runningSemaphore(slot)
                .subagentId("parent1_sub_plan_agent").build(), null);

        first.enqueue(new UserInputOp("first", "task1"));
        assertTrue(firstEntered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
        second.enqueue(new UserInputOp("second", "task2"));

        // The queued instance waits for the slot while already claiming its turn, so it must not
        // be reported as idle even though the op left the queue and no turn exists yet.
        assertTrue(second.hasActiveTurn(), "a turn waiting for the slot must report active work");
        assertTrue(second.hasPendingWork(), "a turn waiting for the slot must report pending work");

        releaseFirst.countDown();
        awaitTurnCount(first, 1);
        awaitTurnCount(second, 1);

        assertEquals(1, maxActive.get());
        assertEquals(SubagentStatusKind.COMPLETED, second.agentStatus().kind());
        first.shutdown("manual");
        second.shutdown("manual");
    }

    @Test
    void baseErrorFromStreamPublishesErroredWithStatusCode() {
        BaseError failure = SubagentErrors.runtimeError("agent exploded");
        SubagentInstance instance = new SubagentInstance(params(failingAgent(failure)).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.ERRORED);

        assertNotNull(instance.agentStatus().message());
        assertEquals(failure.getStatus().name(), instance.agentStatus().errorCode());
        instance.shutdown("manual");
    }

    @Test
    void runtimeErrorFromStreamPublishesErroredWithoutCode() {
        SubagentInstance instance = new SubagentInstance(
                params(failingAgent(new IllegalStateException("boom"))).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.ERRORED);

        assertEquals("boom", instance.agentStatus().message());
        assertEquals(null, instance.agentStatus().errorCode());
        assertEquals(null, instance.lastOutput());
        instance.shutdown("manual");
    }

    @Test
    void streamInputsCarryQueryAndConversationId() {
        List<Map<String, Object>> seen = new ArrayList<>();
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            seen.add(new java.util.LinkedHashMap<>(invocation.getArgument(0)));
            return List.of(chunk("answer", Map.of("result_type", "answer", "output", "ok"))).iterator();
        });
        SubagentInstance instance = new SubagentInstance(params(agent).build(), null);

        instance.enqueue(new UserInputOp("the query", "task1"));
        awaitTurnCount(instance, 1);

        assertEquals("the query", seen.get(0).get("query"));
        assertEquals("parent1_sub_code_agent", seen.get(0).get("conversation_id"));
        assertFalse(seen.get(0).containsKey("parent_session_id"));
        instance.shutdown("manual");
    }

    @Test
    void includeParentSessionIdAddsTheAffinityInput() {
        List<Map<String, Object>> seen = new ArrayList<>();
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            seen.add(new java.util.LinkedHashMap<>(invocation.getArgument(0)));
            return new ArrayList<>().iterator();
        });
        SubagentInstance instance = new SubagentInstance(params(agent)
                .includeParentSessionId(true)
                .build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitTurnCount(instance, 1);

        assertEquals("parent1", seen.get(0).get("parent_session_id"));
        instance.shutdown("manual");
    }

    @Test
    void requiresWorkerAndTurnPool() {
        assertThrows(IllegalArgumentException.class, () -> new SubagentInstance(
                SubagentInstanceParams.builder().subagentId("x").build(), null));
    }

    @Test
    void iteratorThatFailsMidStreamBecomesErrored() {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class))).thenAnswer(invocation -> new Iterator<>() {
            private boolean first = true;

            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public Object next() {
                if (first) {
                    first = false;
                    return chunk("llm_output", Map.of("content", "partial"));
                }
                throw new IllegalStateException("stream broke");
            }
        });
        SubagentInstance instance = new SubagentInstance(params(agent).build(), null);

        instance.enqueue(new UserInputOp("q", "task1"));
        awaitFinal(instance, SubagentStatusKind.ERRORED);

        assertEquals("stream broke", instance.agentStatus().message());
        instance.shutdown("manual");
    }
}

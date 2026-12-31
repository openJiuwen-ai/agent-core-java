/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.model.ResumeResult;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.model.SubagentSnapshot;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.StatusReceiver;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import com.openjiuwen.harness.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers the orchestration surface of the control layer: non-blocking spawn, bounded waits,
 * quota eviction, resume, bulk cancel and cursor pagination.
 */
class SubagentControlTest {

    private static final long AWAIT_MILLIS = 10_000L;
    private static final String RUNTIME_ERROR_CODE = "DEEPAGENT_SUBAGENT_RUNTIME_ERROR";
    private static final String NOT_FOUND_CODE = "DEEPAGENT_SUBAGENT_NOT_FOUND";
    private static final String CAPACITY_CODE = "DEEPAGENT_SUBAGENT_CAPACITY_INVALID";

    @TempDir
    Path workspaceDir;

    // ---------------------------------------------------------------- fixtures

    private AgentSessionApi parentSession() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("parent1");
        return session;
    }

    /**
     * Mocked parent agent: {@code createSubagent} returns a fresh mocked subagent bound to the
     * given stream body, and the workspace points at the per-test temp directory so turn output
     * files never escape it.
     */
    private DeepAgent parentAgent(DeepAgent subagent) {
        DeepAgent parent = mock(DeepAgent.class);
        when(parent.getWorkspace()).thenReturn(new Workspace(workspaceDir.toString(), "cn"));
        when(parent.createSubagent(any(String.class), any(String.class))).thenReturn(subagent);
        return parent;
    }

    private static DeepAgent answeringAgent(String answer) {
        DeepAgent subagent = mock(DeepAgent.class);
        when(subagent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class)))
                .thenAnswer(invocation -> List.of(chunk("answer", Map.of("result_type", "answer", "output", answer)))
                        .iterator());
        return subagent;
    }

    /**
     * Subagent whose turn blocks until the test releases it, so RUNNING and the quota state can be
     * observed deterministically.
     */
    private static DeepAgent blockingAgent(CountDownLatch entered, CountDownLatch release, String answer) {
        DeepAgent subagent = mock(DeepAgent.class);
        when(subagent.stream(ArgumentMatchers.<Map<String, Object>>any(), any(AgentSessionApi.class)))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    try {
                        release.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("stream interrupted", e);
                    }
                    return List.of(chunk("answer", Map.of("result_type", "answer", "output", answer))).iterator();
                });
        return subagent;
    }

    private static Map<String, Object> chunk(String type, Map<String, Object> payload) {
        return Map.of("type", type, "payload", payload);
    }

    private static SubagentRuntimeConfig.Builder config() {
        return SubagentRuntimeConfig.builder()
                .turnTimeoutMs(SubagentRuntimeConfig.DEFAULT_TURN_TIMEOUT_MS)
                .enableActivityStream(false)
                .enableTranscriptStream(false);
    }

    private static void awaitStatusKind(SubagentControl control, String subagentId, SubagentStatusKind expected) {
        StatusReceiver receiver = control.subscribeStatus(subagentId);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MILLIS);
        while (receiver.current().kind() != expected) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                break;
            }
            receiver.awaitChange(remaining);
        }
        assertEquals(expected, receiver.current().kind(),
                "instance never reached " + expected + ", current=" + control.getStatus(subagentId));
    }

    private static void awaitQuiet(SubagentControl control) {
        assertTrue(control.awaitQuiescent(AWAIT_MILLIS), "control never became quiescent");
    }

    // ---------------------------------------------------------------- spawn

    @Test
    void spawnReturnsBeforeTheTurnFinishes() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentControl control = new SubagentControl(parentAgent(blockingAgent(entered, release, "done")),
                "parent1", config().build(), parentSession());
        try {
            AtomicReference<SpawnResult> holder = new AtomicReference<>();
            Thread spawner = new Thread(() -> holder.set(
                    control.spawn("code_agent", "write the code", "sub1", null, null)));
            spawner.setDaemon(true);
            spawner.start();
            spawner.join(AWAIT_MILLIS);

            assertFalse(spawner.isAlive(), "spawn blocked until the turn finished");
            SpawnResult result = holder.get();
            assertNotNull(result);
            assertEquals("sub1", result.subagentId());
            assertNotNull(result.taskId());
            assertTrue(result.status().kind() == SubagentStatusKind.PENDING_INIT
                    || result.status().kind() == SubagentStatusKind.RUNNING);

            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
            assertEquals(SubagentStatusKind.RUNNING, control.getStatus("sub1").kind());
            release.countDown();
            assertEquals(SubagentStatusKind.COMPLETED,
                    control.waitFor(List.of("sub1"), null).statuses().get("sub1").kind());
        } finally {
            release.countDown();
            control.close();
        }
    }

    @Test
    void spawnOnALiveIdIsRejected() {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentControl control = new SubagentControl(parentAgent(blockingAgent(entered, release, "done")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            BaseError error = assertThrows(BaseError.class,
                    () -> control.spawn("code_agent", "second", "sub1", null, null));
            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
        } finally {
            release.countDown();
            control.close();
        }
    }

    @Test
    void spawnResolvesDisplayNameFromTheSubagentTypeWhenUnset() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "  write the code  ", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);

            Map<String, Object> row = control.describeOne("sub1");
            assertNotNull(row);
            assertEquals("sub1", row.get("subagent_id"));
            assertEquals("code_agent", row.get("display_name"));
            assertEquals("write the code", row.get("task_description"));
            assertEquals("idle", row.get("status"));
            assertEquals("completed", row.get("turn_outcome"));
        } finally {
            control.close();
        }
    }

    // ---------------------------------------------------------------- wait

    @Test
    void waitForUnknownIdReportsNotFoundWithoutBlocking() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            WaitResult result = control.waitFor(List.of("ghost"), null);

            assertEquals(SubagentStatusKind.NOT_FOUND, result.statuses().get("ghost").kind());
            assertFalse(result.timedOut());
            assertTrue(result.results().isEmpty());
            assertTrue(result.outputFiles().isEmpty());
        } finally {
            control.close();
        }
    }

    @Test
    void waitForTimesOutWhenTheTurnOutlivesTheClampedTimeout() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentControl control = new SubagentControl(parentAgent(blockingAgent(entered, release, "done")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "slow", "sub1", null, null);
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));

            // The requested timeout is clamped to the 10s floor, so this waits out the floor.
            WaitResult result = control.waitFor(List.of("sub1"), 1L);

            assertTrue(result.timedOut());
            assertEquals(SubagentStatusKind.RUNNING, result.statuses().get("sub1").kind());
        } finally {
            release.countDown();
            control.close();
        }
    }

    @Test
    void waitForReturnsTheAnswerAndTheTurnOutputFile() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("the answer")),
                "parent1", config().build(), parentSession());
        try {
            SpawnResult spawn = control.spawn("code_agent", "write the code", "sub1", null, null);

            WaitResult result = control.waitFor(List.of("sub1"), null);

            assertFalse(result.timedOut());
            assertEquals(SubagentStatusKind.COMPLETED, result.statuses().get("sub1").kind());
            assertEquals("the answer", result.results().get("sub1"));
            String outputFile = result.outputFiles().get("sub1");
            assertNotNull(outputFile);
            assertTrue(outputFile.endsWith(Path.of("sub_agents", "sub1", "outputs", spawn.taskId() + ".md")
                    .toString()), "unexpected output file: " + outputFile);
            assertTrue(java.nio.file.Files.exists(Path.of(outputFile)), "output file was not written");
        } finally {
            control.close();
        }
    }

    // ---------------------------------------------------------------- close / resume / cancel

    @Test
    void closeOnARunningInstanceIsRejected() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentControl control = new SubagentControl(parentAgent(blockingAgent(entered, release, "done")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "long task", "sub1", null, null);
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
            awaitStatusKind(control, "sub1", SubagentStatusKind.RUNNING);

            BaseError error = assertThrows(BaseError.class, () -> control.close("sub1", "manual"));
            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
            assertEquals(1, control.capacity().get("used").intValue());
        } finally {
            release.countDown();
            control.close();
        }
    }

    @Test
    void closeOnAnIdleInstanceMovesItToTheClosedView() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "task", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);

            SubagentStatus previous = control.close("sub1", "manual");

            assertEquals(SubagentStatusKind.COMPLETED, previous.kind());
            assertEquals(0, control.capacity().get("used").intValue());
            assertEquals(SubagentStatusKind.NOT_FOUND, control.getStatus("sub1").kind());
            List<Map<String, Object>> closed = control.describeClosed();
            assertEquals(1, closed.size());
            assertEquals("closed", closed.get(0).get("status"));
            assertEquals("manual", closed.get(0).get("closed_reason"));
        } finally {
            control.close();
        }
    }

    @Test
    void closeOnUnknownInstanceThrowsNotFound() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            BaseError error = assertThrows(BaseError.class, () -> control.close("ghost", "manual"));
            assertEquals(NOT_FOUND_CODE, error.getStatus().name());
        } finally {
            control.close();
        }
    }

    @Test
    void resumeOnALiveInstanceReportsItWasNotRestored() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "task", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);

            ResumeResult result = control.resume("sub1");

            assertFalse(result.restored());
            assertNotNull(result.message());
            assertEquals(SubagentStatusKind.COMPLETED, result.status().kind());
        } finally {
            control.close();
        }
    }

    @Test
    void resumeOnAnUnknownInstanceThrowsNotFound() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            BaseError error = assertThrows(BaseError.class, () -> control.resume("ghost"));
            assertEquals(NOT_FOUND_CODE, error.getStatus().name());
        } finally {
            control.close();
        }
    }

    @Test
    void resumeOnAClosedInstanceRestoresItFromTheCheckpoint() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "task", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);
            control.close("sub1", "manual");

            ResumeResult result = control.resume("sub1");

            assertTrue(result.restored());
            assertEquals(SubagentStatusKind.COMPLETED, result.status().kind());
            assertEquals(1, control.listLive().size());
            assertEquals("sub1", control.listLive().get(0).getSubagentId());
            assertTrue(control.describeClosed().isEmpty());
        } finally {
            control.close();
        }
    }

    @Test
    void resumeOnAClosedInstanceWithoutACheckpointThrowsNotFound() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        InMemoryCheckpointer freshCheckpointer = new InMemoryCheckpointer();
        try {
            control.spawn("code_agent", "task", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);
            control.close("sub1", "manual");

            // A fresh checkpointer has no record of the sub-session, which is what a restarted
            // process sees: the closed record is known but there is nothing to restore from.
            CheckpointerFactory.setDefaultCheckpointer(freshCheckpointer);
            BaseError error = assertThrows(BaseError.class, () -> control.resume("sub1"));
            assertEquals(NOT_FOUND_CODE, error.getStatus().name());
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(null);
            freshCheckpointer.close();
            control.close();
        }
    }

    @Test
    void cancelAllClosesEveryLiveInstance() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentControl control = new SubagentControl(parentAgent(blockingAgent(entered, release, "done")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.spawn("code_agent", "second", "sub2", null, null);
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));

            List<String> closed = control.cancelAll("parent_ended");

            assertEquals(List.of("sub1", "sub2"), closed);
            assertEquals(0, control.capacity().get("used").intValue());
            assertTrue(control.listLive().isEmpty());
            assertEquals(2, control.describeClosed().size());
            for (Map<String, Object> row : control.describeClosed()) {
                assertEquals("parent_ended", row.get("closed_reason"));
            }
        } finally {
            release.countDown();
            control.close();
        }
    }

    // ---------------------------------------------------------------- quota / eviction

    @Test
    void quotaExhaustionRaisesCapacityErrorWhenEvictionIsDisabled() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")), "parent1",
                config().maxSubagents(1).enableLruEviction(false).build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);

            BaseError error = assertThrows(BaseError.class,
                    () -> control.spawn("code_agent", "second", "sub2", null, null));
            assertEquals(CAPACITY_CODE, error.getStatus().name());
            assertEquals(1, control.capacity().get("used").intValue());
        } finally {
            control.close();
        }
    }

    @Test
    void lruEvictionClosesTheLeastRecentlyUsedInstanceToFreeASlot() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")), "parent1",
                config().maxSubagents(1).enableLruEviction(true).build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);
            assertEquals(1, control.capacity().get("used").intValue());

            SpawnResult second = control.spawn("code_agent", "second", "sub2", null, null);

            assertEquals("sub2", second.subagentId());
            assertEquals(1, control.capacity().get("used").intValue());
            assertEquals(1, control.listLive().size());
            assertEquals("sub2", control.listLive().get(0).getSubagentId());
            List<Map<String, Object>> closed = control.describeClosed();
            assertEquals(1, closed.size());
            assertEquals("sub1", closed.get(0).get("subagent_id"));
            assertEquals("evicted", closed.get(0).get("closed_reason"));
        } finally {
            control.close();
        }
    }

    @Test
    void lruEvictionSkipsInstancesThatAreNotEvictable() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SubagentControl control = new SubagentControl(parentAgent(blockingAgent(entered, release, "done")),
                "parent1", config().maxSubagents(1).enableLruEviction(true).build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            assertTrue(entered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS));

            // The only candidate is RUNNING, so eviction has to give up and report the quota error.
            BaseError error = assertThrows(BaseError.class,
                    () -> control.spawn("code_agent", "second", "sub2", null, null));
            assertEquals(CAPACITY_CODE, error.getStatus().name());
            assertEquals(1, control.capacity().get("used").intValue());
        } finally {
            release.countDown();
            control.close();
        }
    }

    // ---------------------------------------------------------------- sendInput

    @Test
    void sendInputQueuesAFollowUpTurnAndReportsANewTaskId() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            String firstTaskId = control.spawn("code_agent", "first", "sub1", null, null).taskId();
            control.waitFor(List.of("sub1"), null);

            String secondTaskId = control.sendInput("sub1", "second", false);

            assertFalse(firstTaskId.equals(secondTaskId));
            WaitResult result = control.waitFor(List.of("sub1"), null);
            assertEquals(SubagentStatusKind.COMPLETED, result.statuses().get("sub1").kind());
            assertTrue(control.capacity().get("used").intValue() >= 1);
        } finally {
            control.close();
        }
    }

    @Test
    void sendInputOnAClosedInstanceIsRejected() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);
            control.close("sub1", "manual");

            BaseError error = assertThrows(BaseError.class, () -> control.sendInput("sub1", "again", false));
            assertEquals(RUNTIME_ERROR_CODE, error.getStatus().name());
        } finally {
            control.close();
        }
    }

    // ---------------------------------------------------------------- describe / snapshot

    @Test
    void describeListSeparatesLiveAndClosedSubagents() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "kept", "sub1", null, null);
            control.spawn("code_agent", "dropped", "sub2", null, null);
            control.waitFor(List.of("sub1", "sub2"), null);
            control.close("sub2", "manual");

            Map<String, Object> view = control.describeList();

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> live = (List<Map<String, Object>>) view.get("live_subagents");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> closed = (List<Map<String, Object>>) view.get("closed_subagents");
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) view.get("summary");
            assertEquals(1, live.size());
            assertEquals("sub1", live.get(0).get("subagent_id"));
            assertEquals(1, closed.size());
            assertEquals("sub2", closed.get(0).get("subagent_id"));
            assertEquals(1, summary.get("live_count"));
            assertEquals(1, summary.get("closed_count"));
            assertTrue(view.containsKey("capacity"));
            assertTrue(view.containsKey("subagents"));
        } finally {
            control.close();
        }
    }

    @Test
    void describeOneOnAnUnknownIdReturnsNull() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            assertNull(control.describeOne("ghost"));
        } finally {
            control.close();
        }
    }

    @Test
    void snapshotPaginatesTurnsWithACursor() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);
            control.sendInput("sub1", "second", false);
            control.waitFor(List.of("sub1"), null);
            control.sendInput("sub1", "third", false);
            control.waitFor(List.of("sub1"), null);

            SubagentSnapshot first = control.snapshot(null, 1);
            assertEquals(1, first.turns().size());
            assertNotNull(first.cursor());
            assertEquals(1, first.subagents().size());

            SubagentSnapshot second = control.snapshot(first.cursor(), 1);
            assertEquals(1, second.turns().size());
            assertEquals(2, second.turns().get(0).seq());
            assertNotNull(second.cursor());

            SubagentSnapshot third = control.snapshot(second.cursor(), 1);
            assertEquals(1, third.turns().size());
            assertEquals(3, third.turns().get(0).seq());
            assertNull(third.cursor());
        } finally {
            control.close();
        }
    }

    @Test
    void snapshotWithAnUnknownCursorReturnsTheFirstPage() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.waitFor(List.of("sub1"), null);

            SubagentSnapshot page = control.snapshot("not-a-cursor", 20);

            assertEquals(1, page.turns().size());
            assertNull(page.cursor());
        } finally {
            control.close();
        }
    }

    // ---------------------------------------------------------------- quiescence anchor

    @Test
    void awaitQuiescentReturnsTrueOnceEveryTurnFinished() {
        SubagentControl control = new SubagentControl(parentAgent(answeringAgent("ok")),
                "parent1", config().build(), parentSession());
        try {
            control.spawn("code_agent", "first", "sub1", null, null);
            control.spawn("code_agent", "second", "sub2", null, null);

            awaitQuiet(control);

            List<String> ids = new ArrayList<>();
            for (var metadata : control.listLive()) {
                ids.add(metadata.getSubagentId());
            }
            assertEquals(List.of("sub1", "sub2"), ids);
        } finally {
            control.close();
        }
    }
}

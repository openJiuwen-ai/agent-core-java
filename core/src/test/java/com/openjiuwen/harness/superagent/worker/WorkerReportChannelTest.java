/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TriggerKind;
import com.openjiuwen.harness.superagent.trigger.TriggerQueue;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class WorkerReportChannelTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private TriggerQueue queue;
    private AtomicInteger wakeups;
    private List<WorkerEventSink.ApprovalRequest> approvals;

    @BeforeEach
    void setUp() {
        queue = new TriggerQueue(10);
        wakeups = new AtomicInteger();
        approvals = new ArrayList<>();
    }

    @Test
    void progressIsThrottledFlushedAndQueuedInProgressLane() {
        WorkerReportChannel channel = channel();

        channel.onProgress(progress("w1", WorkerState.RUNNING, "first", List.of("src/A.java")));
        channel.onProgress(progress("w1", WorkerState.RUNNING, "second", List.of()));

        List<Trigger> firstBatch = queue.drain();
        assertThat(firstBatch).hasSize(1);
        Trigger first = firstBatch.get(0);
        assertThat(first.sourceId()).isEqualTo(WorkerReportChannel.SOURCE_ID);
        assertThat(first.kind()).isEqualTo(TriggerKind.STATE_WAKE);
        assertThat(first.content().get(0).text()).isEqualTo("first");
        assertThat(first.attributes())
                .containsEntry("worker_id", "w1")
                .containsEntry("state", "RUNNING")
                .containsEntry("artifacts", List.of("src/A.java"));
        assertThat(wakeups).hasValue(0);

        channel.flush("w1");

        List<Trigger> flushed = queue.drain();
        assertThat(flushed).hasSize(1);
        assertThat(flushed.get(0).content().get(0).text()).isEqualTo("second");
    }

    @Test
    void completedResultIsQueuedImmediatelyAndWakesMaster() {
        WorkerReportChannel channel = channel();

        channel.onResult(result("w1", WorkerState.COMPLETED, "done", List.of("build/report.txt"), "task-7"));

        List<Trigger> batch = queue.drain();
        assertThat(batch).hasSize(1);
        Trigger trigger = batch.get(0);
        assertThat(trigger.kind()).isEqualTo(TriggerKind.BACKGROUND_RESULT);
        assertThat(trigger.content().get(0).text()).isEqualTo("done");
        assertThat(trigger.attributes())
                .containsEntry("worker_id", "w1")
                .containsEntry("state", "COMPLETED")
                .containsEntry("task_id", "task-7")
                .containsEntry("artifacts", List.of("build/report.txt"));
        assertThat(wakeups).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(value = WorkerState.class, names = {"FAILED", "CANCELLED", "STALLED"})
    void nonCompletedResultAlsoQueuesDecisionConflict(WorkerState state) {
        WorkerReportChannel channel = channel();

        channel.onResult(result("w1", state, "stopped", List.of(), "task-8"));

        List<Trigger> batch = queue.drain();
        assertThat(batch).extracting(Trigger::kind)
                .containsExactly(TriggerKind.BACKGROUND_RESULT, TriggerKind.STATE_WAKE);
        Trigger conflict = batch.get(1);
        assertThat(conflict.content().get(0).text()).isEqualTo("worker ended in state " + state);
        assertThat(conflict.attributes()).containsEntry("state", state.name());
        assertThat(wakeups).hasValue(2);
    }

    @Test
    void resultIsDrainedBeforeProgress() {
        WorkerReportChannel channel = channel();
        channel.onProgress(progress("w1", WorkerState.RUNNING, "still working", List.of()));

        channel.onResult(result("w1", WorkerState.COMPLETED, "done", List.of(), "task-9"));

        List<Trigger> batch = queue.drain();
        assertThat(batch).extracting(Trigger::kind)
                .containsExactly(TriggerKind.BACKGROUND_RESULT, TriggerKind.STATE_WAKE);
        assertThat(batch.get(0).content().get(0).text()).isEqualTo("done");
    }

    @Test
    void approvalRequestIsQueuedAndForwardedToHostSink() {
        WorkerReportChannel channel = channel();
        WorkerEventSink.ApprovalRequest request = new WorkerEventSink.ApprovalRequest(
                "w1", "deploy to production?", List.of("approve", "reject"), NOW);

        channel.onApprovalRequired(request);

        List<Trigger> batch = queue.drain();
        assertThat(batch).hasSize(1);
        Trigger trigger = batch.get(0);
        assertThat(trigger.kind()).isEqualTo(TriggerKind.STATE_WAKE);
        assertThat(trigger.content().get(0).text()).isEqualTo("deploy to production?");
        assertThat(trigger.attributes())
                .containsEntry("worker_id", "w1")
                .containsEntry("options", List.of("approve", "reject"));
        assertThat(approvals).containsExactly(request);
        assertThat(wakeups).hasValue(1);
    }

    @Test
    void failingApprovalSinkDoesNotEscape() {
        WorkerReportChannel channel = new WorkerReportChannel(queue, Duration.ofSeconds(5), CLOCK,
                request -> {
                    throw new IllegalStateException("host hook unavailable");
                }, wakeups::incrementAndGet);
        WorkerEventSink.ApprovalRequest request = new WorkerEventSink.ApprovalRequest(
                "w1", "continue?", List.of(), NOW);

        assertThatCode(() -> channel.onApprovalRequired(request)).doesNotThrowAnyException();
        assertThat(queue.drain()).hasSize(1);
    }

    @Test
    void backgroundResultCarriesCompletedStateAndOptionalTaskId() {
        WorkerReportChannel channel = channel();

        channel.backgroundResult("w1", "task-3", "late output");
        channel.backgroundResult("w2", "plain output");

        List<Trigger> first = queue.drain();
        assertThat(first).hasSize(1);
        assertThat(first.get(0).kind()).isEqualTo(TriggerKind.BACKGROUND_RESULT);
        assertThat(first.get(0).content().get(0).text()).isEqualTo("late output");
        assertThat(first.get(0).attributes())
                .containsEntry("worker_id", "w1")
                .containsEntry("state", "COMPLETED")
                .containsEntry("task_id", "task-3");

        List<Trigger> second = queue.drain();
        assertThat(second).hasSize(1);
        assertThat(second.get(0).attributes())
                .containsEntry("worker_id", "w2")
                .doesNotContainKey("task_id");
    }

    @Test
    void triggersCarryStableWorkerIdentity() {
        WorkerReportChannel channel = channel();

        channel.onResult(result("w1", WorkerState.COMPLETED, "one", List.of(), null));
        channel.onResult(result("w1", WorkerState.COMPLETED, "two", List.of(), null));

        List<Trigger> batch = queue.drain();
        assertThat(batch).hasSize(2);
        assertThat(batch).allSatisfy(trigger -> assertThat(trigger.triggerId())
                .startsWith(WorkerReportChannel.SOURCE_ID + ":w1:"));
        assertThat(batch).extracting(Trigger::triggerId).doesNotHaveDuplicates();
        Trigger trigger = batch.get(0);
        assertThat(trigger.dedupKey()).isEqualTo(trigger.triggerId());
        assertThat(trigger.thread()).isEqualTo(new Trigger.ThreadRef("worker", "w1", false));
        assertThat(trigger.actor()).isEqualTo(new Trigger.Actor("w1", "w1", true));
        assertThat(trigger.provenance().trust()).isEqualTo(TrustLevel.TRUSTED_INTERNAL);
        assertThat(trigger.provenance().transport()).isEqualTo("autonomy");
        assertThat(trigger.occurredAt()).isEqualTo(NOW);
    }

    @Test
    void nullSummaryIsQueuedAsEmptyText() {
        WorkerReportChannel channel = channel();

        channel.onResult(result("w1", WorkerState.COMPLETED, null, List.of(), null));

        List<Trigger> batch = queue.drain();
        assertThat(batch).hasSize(1);
        assertThat(batch.get(0).content()).hasSize(1);
        assertThat(batch.get(0).content().get(0).text()).isEmpty();
        assertThat(batch.get(0).attributes()).doesNotContainKey("task_id");
    }

    private WorkerReportChannel channel() {
        return new WorkerReportChannel(queue, Duration.ofSeconds(5), CLOCK,
                approvals::add, wakeups::incrementAndGet);
    }

    private static WorkerEventSink.WorkerProgress progress(String workerId, WorkerState state, String summary,
                                                           List<String> artifacts) {
        return new WorkerEventSink.WorkerProgress(workerId, state, summary, artifacts, NOW);
    }

    private static WorkerEventSink.WorkerResult result(String workerId, WorkerState state, String summary,
                                                       List<String> artifacts, String taskId) {
        return new WorkerEventSink.WorkerResult(workerId, state, summary, artifacts, NOW, taskId);
    }
}

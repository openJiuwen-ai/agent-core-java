/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TriggerKind;
import com.openjiuwen.harness.superagent.trigger.TriggerQueue;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Turns worker events into master inbox items.
 *
 * <p>Workers cannot address a user directly. Progress is throttled by the
 * {@link Outbox}; results and approval requests enter the master queue
 * immediately.</p>
 *
 * @since 0.1.17
 */
public final class WorkerReportChannel implements WorkerEventSink {
    /** Source identifier used for worker-originated triggers. */
    public static final String SOURCE_ID = "superagent.worker";

    private final TriggerQueue queue;
    private final Outbox outbox;
    private final Consumer<ApprovalRequest> approvalSink;
    private final Runnable wakeup;
    private final Clock clock;
    private final AtomicLong sequence = new AtomicLong();

    /**
     * Create a channel with default throttling and no approval handler.
     *
     * @param queue master queue
     */
    public WorkerReportChannel(TriggerQueue queue) {
        this(queue, Duration.ofSeconds(5), Clock.systemUTC(), null);
    }

    /**
     * Create a channel.
     *
     * @param queue master queue
     * @param progressInterval minimum interval between progress reports per worker
     * @param clock clock used for throttling and timestamps
     * @param approvalSink optional host handler for approval requests
     */
    public WorkerReportChannel(TriggerQueue queue, Duration progressInterval, Clock clock,
                               Consumer<ApprovalRequest> approvalSink) {
        this(queue, progressInterval, clock, approvalSink, null);
    }

    /**
     * Create a channel.
     *
     * @param queue master queue
     * @param progressInterval minimum interval between progress reports per worker
     * @param clock clock used for throttling and timestamps
     * @param approvalSink optional host handler for approval requests
     * @param wakeup called after a report is queued, so the master drains it
     */
    public WorkerReportChannel(TriggerQueue queue, Duration progressInterval, Clock clock,
                               Consumer<ApprovalRequest> approvalSink, Runnable wakeup) {
        this.queue = Objects.requireNonNull(queue, "queue must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.approvalSink = approvalSink;
        this.wakeup = wakeup == null ? () -> { } : wakeup;
        this.outbox = new Outbox(progress -> enqueue(TriggerQueue.Lane.PROGRESS, TriggerKind.STATE_WAKE,
                progress.workerId(), progress.summary(), Map.of("state", progress.state().name(),
                        "artifacts", progress.artifacts())), progressInterval, this.clock);
    }

    @Override
    public void onProgress(WorkerProgress progress) {
        outbox.progress(progress.workerId(), progress.state(), progress.summary(), progress.artifacts());
    }

    @Override
    public void onResult(WorkerResult result) {
        outbox.result(result);
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("state", result.state().name());
        attributes.put("artifacts", result.artifacts());
        if (result.taskId() != null) {
            attributes.put("task_id", result.taskId());
        }
        enqueue(TriggerQueue.Lane.WORKER_REPORT, TriggerKind.BACKGROUND_RESULT, result.workerId(),
                result.summary(), attributes);
        if (result.state() != WorkerState.COMPLETED) {
            enqueue(TriggerQueue.Lane.DECISION_CONFLICT, TriggerKind.STATE_WAKE, result.workerId(),
                    "worker ended in state " + result.state(), Map.of("state", result.state().name()));
        }
    }

    @Override
    public void onApprovalRequired(ApprovalRequest request) {
        enqueue(TriggerQueue.Lane.DECISION_CONFLICT, TriggerKind.STATE_WAKE, request.workerId(),
                request.question(), Map.of("options", request.options()));
        if (approvalSink != null) {
            try {
                approvalSink.accept(request);
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // The master queue already carries the request; the host hook is best effort.
            }
        }
    }

    /**
     * Flush pending progress of one worker.
     *
     * @param workerId worker whose pending progress is flushed
     */
    public void flush(String workerId) {
        outbox.flush(workerId);
    }

    /**
     * Report a background command result that arrived after the worker stopped.
     *
     * @param workerId worker identifier
     * @param summary result text
     */
    public void backgroundResult(String workerId, String summary) {
        backgroundResult(workerId, null, summary);
    }

    /**
     * Report a background command result that arrived after the worker stopped.
     *
     * @param workerId worker identifier
     * @param taskId task identifier, or {@code null}
     * @param summary result text
     */
    public void backgroundResult(String workerId, String taskId, String summary) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("state", WorkerState.COMPLETED.name());
        if (taskId != null) {
            attributes.put("task_id", taskId);
        }
        enqueue(TriggerQueue.Lane.WORKER_REPORT, TriggerKind.BACKGROUND_RESULT, workerId, summary, attributes);
    }

    private void enqueue(TriggerQueue.Lane lane, TriggerKind kind, String workerId, String summary,
                         Map<String, Object> attributes) {
        Instant now = clock.instant();
        String triggerId = SOURCE_ID + ':' + workerId + ':' + sequence.incrementAndGet();
        Map<String, Object> data = new LinkedHashMap<>(attributes);
        data.put("worker_id", workerId);
        Trigger trigger = new Trigger(
                triggerId,
                SOURCE_ID,
                kind,
                now,
                new Trigger.ThreadRef("worker", workerId, false),
                new Trigger.Actor(workerId, workerId, true),
                List.of(Trigger.ContentPart.text(summary == null ? "" : summary)),
                data,
                new Trigger.Provenance(TrustLevel.TRUSTED_INTERNAL, "superagent", List.of(), null),
                triggerId);
        queue.offer(lane, trigger);
        if (lane != TriggerQueue.Lane.PROGRESS) {
            wakeup.run();
        }
    }
}

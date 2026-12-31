/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.time.Instant;

/**
 * Domain notifications published by the super agent runtime.
 *
 * <p>Host adapters subscribe to these events; they are not model-facing messages.</p>
 *
 * @since 0.1.17
 */
public sealed interface SuperAgentEvent {
    /**
     * Timestamp when the event was produced.
     *
     * @return time the event was produced
     */
    Instant occurredAt();

    /** Runtime started and is ready to accept inputs. */
    record Started(Instant occurredAt) implements SuperAgentEvent {
    }

    /** Runtime stopped; no further inputs are accepted. */
    record Stopped(Instant occurredAt) implements SuperAgentEvent {
    }

    /** Runtime failed; {@code reason} carries the failure category. */
    record Failed(Instant occurredAt, String reason, String message) implements SuperAgentEvent {
    }

    /**
     * A worker entered or left a running state.
     *
     * @param occurredAt transition time
     * @param workerId stable worker id
     * @param taskId contract task id, or {@code null}
     * @param title human-readable task title
     * @param state worker state after the transition
     * @param workerSessionId worker agent session id
     */
    record WorkerStateChanged(Instant occurredAt, String workerId, String taskId, String title,
            WorkerState state, String workerSessionId) implements SuperAgentEvent {
    }

    /**
     * A background command finished.
     *
     * @param occurredAt completion time
     * @param workerId worker that started the command
     * @param handleId background handle
     * @param status terminal status
     */
    record BackgroundResult(Instant occurredAt, String workerId, String handleId, String status)
            implements SuperAgentEvent {
    }
}

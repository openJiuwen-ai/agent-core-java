/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import com.openjiuwen.harness.superagent.api.WorkerState;

import java.time.Instant;
import java.util.List;

/**
 * Outbound events emitted by a worker.
 *
 * <p>Workers never write to a channel; they report here and the runtime decides
 * what reaches the user.</p>
 *
 * @since 0.1.17
 */
public interface WorkerEventSink {
    /**
     * Report a throttled progress summary.
     *
     * @param progress progress emitted by the worker
     */
    void onProgress(WorkerProgress progress);

    /**
     * Report the terminal result of the worker.
     *
     * @param result terminal worker result
     */
    void onResult(WorkerResult result);

    /**
     * Request a human decision.
     *
     * @param request approval request awaiting a decision
     */
    void onApprovalRequired(ApprovalRequest request);

    /** Throttled progress summary. */
    record WorkerProgress(String workerId, WorkerState state, String summary,
                        List<String> artifacts, Instant at) {
        public WorkerProgress {
            artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        }
    }

    /** Terminal result. */
    record WorkerResult(String workerId, WorkerState state, String summary,
                        List<String> artifacts, Instant at, String taskId) {
        public WorkerResult {
            artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        }
    }

    /** Request for a human decision. */
    record ApprovalRequest(String workerId, String question, List<String> options, Instant at) {
        public ApprovalRequest {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }
}

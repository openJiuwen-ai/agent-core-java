/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

/**
 * Outcome of a dispatch request, returned to the master as tool output.
 *
 * <p>Rejections are data, not exceptions: the master must be able to see why
 * a dispatch failed and decide again.</p>
 *
 * @param workerId worker identifier when accepted or queued; {@code null} when rejected
 * @param status admission result
 * @param reason rejection category, {@link RejectReason#NONE} when not rejected
 * @param detail machine-readable detail (queue position, conflicting worker, ...)
 * @param contract signed contract returned on admission, or {@code null} when rejected
 * @since 0.1.17
 */
public record DispatchResult(String workerId, DispatchStatus status, RejectReason reason, String detail,
                            ProgressContract contract) {

    /** Admission results. */
    public enum DispatchStatus {
        ACCEPTED,
        QUEUED,
        REJECTED
    }

    /** Rejection categories; stable identifiers used by prompts and tests. */
    public enum RejectReason {
        NONE,
        WRITE_CONFLICT,
        BUDGET_EXCEEDED,
        MODE_UNSUPPORTED,
        WORKER_LIMIT,
        DUPLICATE,
        INVALID_SPEC
    }

    /**
     * Accepted without a signed contract.
     *
     * @param workerId worker identifier
     * @return accepted dispatch result
     */
    public static DispatchResult accepted(String workerId) {
        return accepted(workerId, null);
    }

    /**
     * Accepted with the signed contract.
     *
     * @param workerId worker identifier
     * @param contract signed contract carried on the result, or {@code null}
     * @return accepted dispatch result
     */
    public static DispatchResult accepted(String workerId, ProgressContract contract) {
        return new DispatchResult(workerId, DispatchStatus.ACCEPTED, RejectReason.NONE, null, contract);
    }

    /**
     * Queued without a contract.
     *
     * @param workerId worker identifier
     * @param position queue position detail
     * @return queued dispatch result
     */
    public static DispatchResult queued(String workerId, String position) {
        return queued(workerId, position, null);
    }

    /**
     * Queued with the proposed contract.
     *
     * @param workerId worker identifier
     * @param position queue position detail
     * @param contract proposed contract carried on the result, or {@code null}
     * @return queued dispatch result
     */
    public static DispatchResult queued(String workerId, String position, ProgressContract contract) {
        return new DispatchResult(workerId, DispatchStatus.QUEUED, RejectReason.NONE, position, contract);
    }

    /**
     * Rejected with a rejection category.
     *
     * @param reason rejection category
     * @param detail machine-readable detail
     * @return rejected dispatch result
     */
    public static DispatchResult rejected(RejectReason reason, String detail) {
        return new DispatchResult(null, DispatchStatus.REJECTED, reason, detail, null);
    }

    /**
     * True when the worker was created or queued.
     *
     * @return {@code true} when the dispatch status is not rejected
     */
    public boolean isAdmitted() {
        return status != DispatchStatus.REJECTED;
    }
}

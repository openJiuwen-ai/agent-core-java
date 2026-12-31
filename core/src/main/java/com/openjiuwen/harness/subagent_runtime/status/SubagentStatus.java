/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.status;

import java.util.EnumSet;
import java.util.Set;

/**
 * Immutable status snapshot of a subagent instance.
 *
 * <p>Mirrors {@code SubagentStatus} in {@code openjiuwen/harness/subagent_runtime/models.py}.
 * {@code INTERRUPTED} is deliberately not final: an interrupted instance can accept new input,
 * while {@code NOT_FOUND} is final.</p>
 *
 * @param kind lifecycle kind
 * @param message human readable detail, typically the answer of a completed turn or an error text
 * @param errorCode machine readable error code, currently only {@code TIMEOUT}
 * @param closeReason reason recorded when the instance was closed
 * @since 0.1.19
 */
public record SubagentStatus(SubagentStatusKind kind, String message, String errorCode, String closeReason) {

    private static final Set<SubagentStatusKind> NON_FINAL_KINDS = EnumSet.of(
            SubagentStatusKind.PENDING_INIT,
            SubagentStatusKind.RUNNING,
            SubagentStatusKind.INTERRUPTED
    );

    /**
     * Status of an instance that was created and has not started its first turn.
     *
     * @return {@code PENDING_INIT} status
     */
    public static SubagentStatus pendingInit() {
        return new SubagentStatus(SubagentStatusKind.PENDING_INIT, null, null, null);
    }

    /**
     * Status of an instance currently executing a turn.
     *
     * @return {@code RUNNING} status
     */
    public static SubagentStatus running() {
        return new SubagentStatus(SubagentStatusKind.RUNNING, null, null, null);
    }

    /**
     * Status of an instance whose last turn finished successfully.
     *
     * @param message answer produced by the turn, may be {@code null}
     * @return {@code COMPLETED} status
     */
    public static SubagentStatus completed(String message) {
        return new SubagentStatus(SubagentStatusKind.COMPLETED, message, null, null);
    }

    /**
     * Status of an instance whose current turn was cancelled on request.
     *
     * @return {@code INTERRUPTED} status
     */
    public static SubagentStatus interrupted() {
        return new SubagentStatus(SubagentStatusKind.INTERRUPTED, null, null, null);
    }

    /**
     * Status of an instance whose last turn failed.
     *
     * @param message failure message
     * @return {@code ERRORED} status with no error code
     */
    public static SubagentStatus errored(String message) {
        return errored(message, null);
    }

    /**
     * Status of an instance whose last turn failed with a machine readable code.
     *
     * @param message failure message
     * @param code error code such as {@code TIMEOUT}, may be {@code null}
     * @return {@code ERRORED} status
     */
    public static SubagentStatus errored(String message, String code) {
        return new SubagentStatus(SubagentStatusKind.ERRORED, message, code, null);
    }

    /**
     * Status of an instance removed from the live set.
     *
     * @param reason close reason
     * @return {@code CLOSED} status
     */
    public static SubagentStatus closed(String reason) {
        return new SubagentStatus(SubagentStatusKind.CLOSED, null, null, reason);
    }

    /**
     * Status reported for a requested instance that does not exist.
     *
     * @return {@code NOT_FOUND} status
     */
    public static SubagentStatus notFound() {
        return new SubagentStatus(SubagentStatusKind.NOT_FOUND, null, null, null);
    }

    /**
     * Reports whether waiting for this instance can stop.
     *
     * @return {@code true} unless the kind is {@code PENDING_INIT}, {@code RUNNING} or
     *         {@code INTERRUPTED}
     */
    public boolean isFinal() {
        return !NON_FINAL_KINDS.contains(kind);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

/**
 * Signals that a Master turn ended because the user interrupted it, either
 * while it was running or before it started.
 *
 * <p>Hosts use it to close the turn with a "stopped" message instead of an
 * error or the usual reply.</p>
 *
 * @since 0.2.5
 */
public final class TurnInterruptedException extends RuntimeException {

    /**
     * Create the exception for a turn that was stopped.
     *
     * @param message what happened
     */
    public TurnInterruptedException(String message) {
        super(message);
    }

    /**
     * Create the exception for a turn that was stopped.
     *
     * @param message what happened
     * @param cause failure the abort produced in the running turn
     */
    public TurnInterruptedException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Whether an error, or anything in its cause chain, is this interruption.
     *
     * @param error error to inspect; may be {@code null}
     * @return {@code true} when the error chain contains a {@link TurnInterruptedException}
     */
    public static boolean causedBy(Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof TurnInterruptedException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}

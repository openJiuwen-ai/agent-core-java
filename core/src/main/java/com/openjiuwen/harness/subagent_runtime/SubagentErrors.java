/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;

import java.util.Map;

/**
 * Error factory for subagent runtime failures.
 *
 * <p>Mirrors Python's {@code openjiuwen/harness/subagent_runtime/errors.py}. The message templates
 * live in {@link StatusCode} and are shared verbatim with the Python implementation, so both
 * languages render identical text for the same failure.</p>
 *
 * @since 0.1.19
 */
public final class SubagentErrors {

    private SubagentErrors() {
    }

    /**
     * Builds the error raised when a subagent instance cannot be located.
     *
     * @param subagentId requested subagent id, may be {@code null}
     * @return error with {@link StatusCode#DEEPAGENT_SUBAGENT_NOT_FOUND}
     */
    public static BaseError notFound(String subagentId) {
        return ErrorHelper.buildError(
                StatusCode.DEEPAGENT_SUBAGENT_NOT_FOUND,
                "error_msg",
                "subagent_id=" + (subagentId == null ? "" : subagentId)
        );
    }

    /**
     * Builds the error raised when the subagent quota is exhausted and no eviction happened.
     *
     * @param used number of live instances at the time of the failure
     * @param limit configured {@code maxSubagents}
     * @return error with {@link StatusCode#DEEPAGENT_SUBAGENT_CAPACITY_INVALID}
     */
    public static BaseError capacityExceeded(int used, int limit) {
        return ErrorHelper.buildError(
                StatusCode.DEEPAGENT_SUBAGENT_CAPACITY_INVALID,
                "error_msg",
                "used=" + used + ", limit=" + limit
        );
    }

    /**
     * Builds a generic subagent runtime error.
     *
     * @param reason failure reason rendered into the message template
     * @return error with {@link StatusCode#DEEPAGENT_SUBAGENT_RUNTIME_ERROR}
     */
    public static BaseError runtimeError(String reason) {
        return runtimeError(reason, null);
    }

    /**
     * Builds a generic subagent runtime error carrying an underlying cause.
     *
     * @param reason failure reason rendered into the message template
     * @param cause underlying failure, may be {@code null}
     * @return error with {@link StatusCode#DEEPAGENT_SUBAGENT_RUNTIME_ERROR}
     */
    public static BaseError runtimeError(String reason, Throwable cause) {
        String message = reason == null ? "" : reason;
        return ErrorHelper.buildError(
                StatusCode.DEEPAGENT_SUBAGENT_RUNTIME_ERROR,
                null,
                null,
                cause,
                Map.of("error_msg", message)
        );
    }
}

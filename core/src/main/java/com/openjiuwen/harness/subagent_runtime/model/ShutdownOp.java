/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

/**
 * Queued shutdown request for the serial worker.
 *
 * <p>Mirrors {@code ShutdownOp} in {@code openjiuwen/harness/subagent_runtime/models.py}.</p>
 *
 * @param reason close reason recorded on the final status; defaults to {@code manual}
 * @since 0.1.19
 */
public record ShutdownOp(String reason) implements SubagentOp {

    /** Close reason used when the caller does not supply one. */
    public static final String DEFAULT_REASON = "manual";

    /**
     * Creates a shutdown request with the default reason.
     */
    public ShutdownOp() {
        this(DEFAULT_REASON);
    }

    /**
     * Returns the close reason, falling back to the default when blank.
     *
     * @return non-blank close reason
     */
    public String resolvedReason() {
        if (reason == null || reason.isBlank()) {
            return DEFAULT_REASON;
        }
        return reason;
    }
}

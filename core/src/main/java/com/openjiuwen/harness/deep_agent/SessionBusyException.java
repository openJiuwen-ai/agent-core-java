/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.deep_agent;

/**
 * Signals that a request was rejected by the per-session task-loop guard because
 * another task loop is already active for the same session ID.
 *
 * <p>This is an expected, caller-retryable concurrency conflict, not an internal
 * failure: the caller may retry the same request once the active task loop
 * completes. Extends {@link IllegalStateException} so every existing catch block
 * that handles the guard rejection keeps working unchanged.</p>
 *
 * @since 0.1.19
 */
public class SessionBusyException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a busy-signal exception for the given session.
     *
     * @param sessionId the session ID whose task loop is already active
     */
    public SessionBusyException(String sessionId) {
        super("Task loop already active for session: " + sessionId);
    }
}

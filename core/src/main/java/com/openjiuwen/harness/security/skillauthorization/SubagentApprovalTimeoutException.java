/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * A displayed approval card reached its response time-to-live without an answer.
 *
 * <p>Mirrors {@code SubagentApprovalTimeout} in
 * {@code openjiuwen/harness/security/skill_authorization/subagent_approval_registry.py}.</p>
 *
 * @since 2026-12-26
 */
public class SubagentApprovalTimeoutException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message detail message
     */
    public SubagentApprovalTimeoutException(String message) {
        super(message);
    }
}

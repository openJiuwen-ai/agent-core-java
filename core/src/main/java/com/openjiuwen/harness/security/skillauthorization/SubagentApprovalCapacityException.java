/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * A scope or a session already reached its delegated approval capacity.
 *
 * <p>Mirrors {@code SubagentApprovalCapacityError} in
 * {@code openjiuwen/harness/security/skill_authorization/subagent_approval_registry.py}.</p>
 *
 * @since 2026-12-26
 */
public class SubagentApprovalCapacityException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message detail message
     */
    public SubagentApprovalCapacityException(String message) {
        super(message);
    }
}

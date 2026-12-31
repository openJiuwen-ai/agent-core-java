/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * A pending delegated approval was withdrawn by lifecycle management, such as a cancelled task or a cleared scope.
 *
 * <p>Mirrors {@code SubagentApprovalCancelled} in
 * {@code openjiuwen/harness/security/skill_authorization/subagent_approval_registry.py}.</p>
 *
 * @since 2026-12-26
 */
public class SubagentApprovalCancelledException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     */
    public SubagentApprovalCancelledException() {
        this("delegated approval was cancelled");
    }

    /**
     * Creates the exception.
     *
     * @param message detail message
     */
    public SubagentApprovalCancelledException(String message) {
        super(message);
    }
}

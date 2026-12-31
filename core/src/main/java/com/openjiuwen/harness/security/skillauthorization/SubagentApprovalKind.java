/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * Kinds of delegated request. An answer never crosses from one kind to another.
 *
 * <p>Mirrors {@code SubagentApprovalKind} in
 * {@code openjiuwen/harness/security/skill_authorization/subagent_approval_registry.py}.</p>
 *
 * @since 2026-12-26
 */
public enum SubagentApprovalKind {
    /**
     * A child agent asks to load a skill.
     */
    SKILL_LOAD("skill_load"),
    /**
     * A child agent asks to run a restricted tool.
     */
    TOOL_PERMISSION("tool_permission");

    private final String value;

    SubagentApprovalKind(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value of the kind.
     *
     * @return the wire value of the kind
     */
    public String value() {
        return value;
    }
}

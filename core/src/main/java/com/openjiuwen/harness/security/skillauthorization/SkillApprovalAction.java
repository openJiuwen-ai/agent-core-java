/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.Optional;

/**
 * Actions a user may take on a skill approval card. A host may also answer {@code "reject"}, which the gate reads
 * before it parses an action; it is not a card action because the card never offers it.
 *
 * <p>Mirrors {@code SkillApprovalAction} in {@code openjiuwen/harness/security/skill_authorization/models.py}.
 * An unrecognized answer resolves to an empty optional rather than an exception, so the gate fails closed.</p>
 *
 * @since 2026-12-26
 */
public enum SkillApprovalAction {
    /**
     * Allow once, for the current activation of the skill.
     */
    APPROVE_ONCE("approve_once"),
    /**
     * Allow for the session; offered for built-in skills only.
     */
    APPROVE_SESSION("approve_session"),
    /**
     * Load the skill without granting anything.
     */
    CONTINUE_WITHOUT_OVERLAY("continue_without_overlay");

    private final String value;

    SkillApprovalAction(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value of the action.
     *
     * @return the wire value of the action
     */
    public String value() {
        return value;
    }

    /**
     * Resolves an action from a wire value.
     *
     * @param value wire value; it is matched after surrounding whitespace is removed, as the Python gate does
     * @return the matching action, or an empty optional when the value names no action
     */
    public static Optional<SkillApprovalAction> fromValue(String value) {
        String normalized = value == null ? "" : value.strip();
        for (SkillApprovalAction action : values()) {
            if (action.value.equals(normalized)) {
                return Optional.of(action);
            }
        }
        return Optional.empty();
    }
}

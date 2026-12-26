/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * Scope of a user's approval.
 *
 * <ul>
 *   <li>{@link #LOCAL}: allowed once; the grant lives while the skill is active and is retired on
 *   {@code skill_complete}.</li>
 *   <li>{@link #SESSION}: allowed for the session; the approval record survives the skill
 *   ({@link GrantStatus#APPROVED_INACTIVE}).</li>
 * </ul>
 *
 * <p>Mirrors {@code GrantDecision} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 *
 * @since 2026-12-26
 */
public enum GrantDecision {
    /**
     * Allowed for the current activation of the skill only.
     */
    LOCAL("local"),
    /**
     * Allowed for the rest of the session.
     */
    SESSION("session");

    private final String value;

    GrantDecision(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value of the decision.
     *
     * @return the wire value of the decision
     */
    public String value() {
        return value;
    }

    /**
     * Resolves a decision from its wire value.
     *
     * @param value wire value, case sensitive
     * @return the matching decision
     * @throws IllegalArgumentException when no decision has the value
     */
    public static GrantDecision fromValue(String value) {
        for (GrantDecision decision : values()) {
            if (decision.value.equals(value)) {
                return decision;
            }
        }
        throw new IllegalArgumentException("Unknown GrantDecision: " + value);
    }
}

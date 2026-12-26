/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * Lifecycle state of a skill grant.
 *
 * <ul>
 *   <li>{@link #PENDING_ACTIVATION}: the user approved the skill; the grant yields no permission until the skill
 *   body loads successfully.</li>
 *   <li>{@link #ACTIVE}: the body loaded and the skill identity matched; the grant takes part in permission
 *   composition.</li>
 *   <li>{@link #APPROVED_INACTIVE}: only the in-session approval is remembered; the grant yields no permission.</li>
 * </ul>
 *
 * <p>Mirrors {@code GrantStatus} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 *
 * @since 2026-12-26
 */
public enum GrantStatus {
    /**
     * Approved, waiting for the skill body to load.
     */
    PENDING_ACTIVATION("PENDING_ACTIVATION"),
    /**
     * Yielding permissions for the current scope.
     */
    ACTIVE("ACTIVE"),
    /**
     * Approved earlier in the session, not yielding permissions.
     */
    APPROVED_INACTIVE("APPROVED_INACTIVE");

    private final String value;

    GrantStatus(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value of the status.
     *
     * @return the wire value of the status
     */
    public String value() {
        return value;
    }

    /**
     * Resolves a status from its wire value.
     *
     * @param value wire value, case sensitive
     * @return the matching status
     * @throws IllegalArgumentException when no status has the value
     */
    public static GrantStatus fromValue(String value) {
        for (GrantStatus status : values()) {
            if (status.value.equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown GrantStatus: " + value);
    }
}

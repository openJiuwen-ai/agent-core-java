/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * Trust marker of a skill. {@link #BUILTIN} skills are the only ones a user may approve for a whole session.
 *
 * <p>Mirrors {@code SkillTrustLevel} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 *
 * @since 2026-12-26
 */
public enum SkillTrustLevel {
    /**
     * A skill the host declares as built in or preinstalled.
     */
    BUILTIN("builtin"),
    /**
     * Any other skill.
     */
    OTHER("other");

    private final String value;

    SkillTrustLevel(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value of the level.
     *
     * @return the wire value of the level
     */
    public String value() {
        return value;
    }

    /**
     * Resolves a level from its wire value.
     *
     * @param value wire value, case sensitive
     * @return the matching level
     * @throws IllegalArgumentException when no level has the value
     */
    public static SkillTrustLevel fromValue(String value) {
        for (SkillTrustLevel level : values()) {
            if (level.value.equals(value)) {
                return level;
            }
        }
        throw new IllegalArgumentException("Unknown SkillTrustLevel: " + value);
    }
}

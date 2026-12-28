/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.List;

/**
 * Thrown when the content of {@code skill_permissions.json} is invalid. {@link #getErrors()} lists every reason,
 * so a skill author can fix the declaration in one pass.
 *
 * <p>Mirrors {@code SkillPermissionValidationError} in
 * {@code openjiuwen/harness/security/skill_authorization/schema.py}.</p>
 *
 * @since 2026-12-26
 */
public class SkillPermissionValidationError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final List<String> errors;

    /**
     * Creates the error.
     *
     * @param errors every reason the declaration is invalid
     */
    public SkillPermissionValidationError(List<String> errors) {
        super(String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    /**
     * Returns every reason the declaration is invalid, in detection order.
     *
     * @return every reason the declaration is invalid, in detection order
     */
    public List<String> getErrors() {
        return errors;
    }
}

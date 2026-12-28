/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.abi;

import com.openjiuwen.core.extension.exception.PluginException;

import java.util.List;

/**
 * Raised when a plugin was compiled against a contract shape the platform no longer provides.
 *
 * <p>Surfacing this at install time converts a class of runtime {@code NoSuchMethodError} failures into
 * an actionable install error that names the exact member.</p>
 *
 * @since 2026-12-17
 */
public class AbiIncompatibleException extends PluginException {
    private static final long serialVersionUID = 1L;

    private final transient List<AbiViolation> violations;

    /**
     * Creates the exception.
     *
     * @param pluginId   the incompatible plugin
     * @param violations the findings
     */
    public AbiIncompatibleException(String pluginId, List<AbiViolation> violations) {
        super(pluginId, "plugin " + pluginId + " is not binary compatible: " + violations);
        this.violations = List.copyOf(violations);
    }

    /**
     * The recorded findings.
     *
     * @return the violations
     */
    public List<AbiViolation> violations() {
        return violations;
    }
}

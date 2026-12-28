/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.abi;

import java.util.List;

/**
 * Outcome of an ABI compatibility check.
 *
 * @param pluginId   the inspected plugin
 * @param violations every binary incompatibility found
 */
public record AbiCheckResult(String pluginId, List<AbiViolation> violations) {

    public AbiCheckResult {
        violations = violations == null ? List.of() : List.copyOf(violations);
    }

    /**
     * Whether the plugin is binary compatible with the platform contracts.
     *
     * @return {@code true} when no violation was found
     */
    public boolean isCompatible() {
        return violations.isEmpty();
    }

    /**
     * Throws when the plugin is incompatible.
     *
     * @throws AbiIncompatibleException when at least one violation exists
     */
    public void throwIfIncompatible() throws AbiIncompatibleException {
        if (!isCompatible()) {
            throw new AbiIncompatibleException(pluginId, violations);
        }
    }
}

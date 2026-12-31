/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.exception;

/**
 * Raised when plugin dependency requirements cannot be satisfied.
 *
 * @since 2026-12-17
 */
public class PluginDependencyException extends PluginException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param pluginId the plugin whose dependency is missing
     * @param message  the unsatisfied requirement
     */
    public PluginDependencyException(String pluginId, String message) {
        super(pluginId, message);
    }
}

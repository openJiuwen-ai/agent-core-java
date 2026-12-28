/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.exception;

/**
 * Raised when a plugin attempts an operation its trust level does not permit.
 *
 * @since 2026-12-17
 */
public class PluginSecurityException extends PluginException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param pluginId the offending plugin
     * @param message  description of the denied operation
     */
    public PluginSecurityException(String pluginId, String message) {
        super(pluginId, message);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.exception;

/**
 * Base class for every failure raised by the plugin subsystem.
 *
 * <p>Checked so that callers of lifecycle operations are forced to consider failure. Runtime errors
 * inside handler dispatch are wrapped into {@link HandlerExecutionException} instead.</p>
 *
 * @since 2026-12-17
 */
public class PluginException extends Exception {
    private static final long serialVersionUID = 1L;

    /** Plugin the failure relates to, when known. */
    private final String pluginId;

    /**
     * Creates an exception without an associated plugin id.
     *
     * @param message the detail message
     */
    public PluginException(String message) {
        this(null, message, null);
    }

    /**
     * Creates an exception with a cause.
     *
     * @param message the detail message
     * @param cause   the underlying cause
     */
    public PluginException(String message, Throwable cause) {
        this(null, message, cause);
    }

    /**
     * Creates an exception scoped to a plugin.
     *
     * @param pluginId the plugin identifier, may be {@code null}
     * @param message  the detail message
     */
    public PluginException(String pluginId, String message) {
        this(pluginId, message, null);
    }

    /**
     * Creates an exception scoped to a plugin with a cause.
     *
     * @param pluginId the plugin identifier, may be {@code null}
     * @param message  the detail message
     * @param cause    the underlying cause
     */
    public PluginException(String pluginId, String message, Throwable cause) {
        super(message, cause);
        this.pluginId = pluginId;
    }

    /**
     * The plugin this failure relates to.
     *
     * @return the plugin id, or {@code null} when not scoped
     */
    public String pluginId() {
        return pluginId;
    }
}

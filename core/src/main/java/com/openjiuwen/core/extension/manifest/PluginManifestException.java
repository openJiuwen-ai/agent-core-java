/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.manifest;

import com.openjiuwen.core.extension.exception.PluginException;

/**
 * Raised when {@code META-INF/jiuwen-plugin.yaml} cannot be parsed into a valid descriptor.
 *
 * <p>Separate from the generic {@link PluginException} so callers can distinguish "the artifact is
 * structurally wrong" from "installation policy rejected it". Both abort installation, but only the
 * former is a packaging bug on the plugin author's side.</p>
 *
 * @since 2026-12-17
 */
public class PluginManifestException extends PluginException {
    private static final long serialVersionUID = 1L;

    /** Descriptor path inside the artifact. */
    private final String location;

    /**
     * Creates a manifest failure.
     *
     * @param pluginId the plugin id when it could be determined, otherwise {@code null}
     * @param location descriptor location for diagnostics
     * @param message  what is wrong
     */
    public PluginManifestException(String pluginId, String location, String message) {
        super(pluginId, location + ": " + message);
        this.location = location;
    }

    /**
     * Creates a manifest failure with a cause.
     *
     * @param pluginId the plugin id when known
     * @param location descriptor location for diagnostics
     * @param message  what is wrong
     * @param cause    the underlying parser failure
     */
    public PluginManifestException(String pluginId, String location, String message, Throwable cause) {
        super(pluginId, location + ": " + message, cause);
        this.location = location;
    }

    /**
     * Where the descriptor lives.
     *
     * @return the descriptor location
     */
    public String location() {
        return location;
    }
}

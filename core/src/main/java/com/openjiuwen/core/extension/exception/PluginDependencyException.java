package com.openjiuwen.core.extension.exception;

/**
 * Raised when plugin dependency requirements cannot be satisfied.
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

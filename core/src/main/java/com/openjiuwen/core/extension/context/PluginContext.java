/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.context;

import com.openjiuwen.core.extension.descriptor.PluginConfig;
import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.events.ExtensionEventBus;

import java.nio.file.Path;

/**
 * Runtime environment handed to a plugin when it is created.
 *
 * <p>Every accessor is safe to call for the whole lifetime of the plugin. The context does not expose
 * installation or uninstallation: those remain platform responsibilities.</p>
 *
 * @since 2026-12-17
 */
public interface PluginContext {
    /**
     * The descriptor this plugin was installed from.
     *
     * @return the parsed descriptor
     */
    PluginDescriptor descriptor();

    /**
     * Class loader that defined this plugin's classes.
     *
     * <p>Typed as {@link ClassLoader} rather than a concrete loader so the API stays free of runtime
     * internals; a plugin rarely needs more than resource lookup and sibling class loading.</p>
     *
     * @return the loader owning the plugin, never {@code null}
     */
    ClassLoader classLoader();

    /**
     * Writable directory dedicated to this plugin.
     *
     * @return an existing directory the plugin may freely write to
     */
    Path dataDir();

    /**
     * Effective configuration for this plugin.
     *
     * @return the merged configuration
     */
    PluginConfig config();

    /**
     * Read-only platform services.
     *
     * @return the platform service registry
     */
    PlatformServices platformServices();

    /**
     * Logger pre-tagged with the plugin id.
     *
     * @return a logger suitable for plugin diagnostics
     */
    org.slf4j.Logger logger();

    /**
     * This plugin's unique identifier.
     *
     * @return the plugin id
     */
    String pluginId();

    /**
     * Read-only view of the event bus.
     *
     * <p>Registration must go through {@code ExtensionRegistrar} so that publishing stays atomic. This
     * handle exists for introspection such as listing live handlers.</p>
     *
     * @return the shared event bus
     */
    ExtensionEventBus eventBus();
}

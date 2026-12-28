/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.context;

import com.openjiuwen.core.extension.context.PlatformServices;
import com.openjiuwen.core.extension.context.PluginContext;
import com.openjiuwen.core.extension.descriptor.PluginConfig;
import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.events.ExtensionEventBus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Default {@link PluginContext}, one instance per plugin enable.
 *
 * <p>The logger is derived per plugin so every plugin log line carries its id, which is what makes
 * multi-tenant dispatch debugging tractable.</p>
 *
 * @since 2026-12-17
 */
public final class DefaultPluginContext implements PluginContext {
    private final PluginDescriptor descriptor;
    private final ClassLoader classLoader;
    private final Path dataDir;
    private final PluginConfig config;
    private final PlatformServices platformServices;
    private final ExtensionEventBus eventBus;
    private final Logger logger;

    /**
     * Creates the context.
     *
     * @param descriptor       the plugin descriptor
     * @param classLoader      the plugin class loader
     * @param dataDir          writable plugin data directory
     * @param config           effective plugin configuration
     * @param platformServices read-only platform services
     * @param eventBus         shared event bus
     */
    public DefaultPluginContext(
            PluginDescriptor descriptor,
            ClassLoader classLoader,
            Path dataDir,
            PluginConfig config,
            PlatformServices platformServices,
            ExtensionEventBus eventBus) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
        this.config = Objects.requireNonNull(config, "config");
        this.platformServices = Objects.requireNonNull(platformServices, "platformServices");
        this.eventBus = new com.openjiuwen.core.events.ReadOnlyEventBus(
                Objects.requireNonNull(eventBus, "eventBus"));
        this.logger = LoggerFactory.getLogger("plugin." + descriptor.id());
    }

    @Override
    public PluginDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public ClassLoader classLoader() {
        return classLoader;
    }

    @Override
    public Path dataDir() {
        return dataDir;
    }

    @Override
    public PluginConfig config() {
        return config;
    }

    @Override
    public PlatformServices platformServices() {
        return platformServices;
    }

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public String pluginId() {
        return descriptor.id();
    }

    @Override
    public ExtensionEventBus eventBus() {
        return eventBus;
    }
}

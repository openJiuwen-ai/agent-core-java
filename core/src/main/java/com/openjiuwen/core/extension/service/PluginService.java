/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.service;

import com.openjiuwen.core.events.EventBusImpl;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.drain.DrainCoordinator;
import com.openjiuwen.core.extension.exception.PluginException;
import com.openjiuwen.core.extension.lifecycle.PluginManager;
import com.openjiuwen.core.extension.manager.DefaultPluginManager;
import com.openjiuwen.core.extension.manager.PluginStorageLayout;
import com.openjiuwen.core.extension.model.PluginSnapshot;
import com.openjiuwen.core.extension.model.UnloadResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Composition root and public facade for the plugin subsystem.
 *
 * <p>Wires the event bus, drain coordinator, retention detector and manager into one object so a host
 * application has a single entry point. Everything is created eagerly and shared: there is exactly one
 * bus, which is what makes the "one bus instead of fourteen registries" design hold at runtime.</p>
 *
 * <p>All implementation classes ({@code DefaultPluginManager}, {@code PluginClassLoader},
 * {@code DrainCoordinator} and friends) are package-private; this service is the only type host code
 * needs to touch.</p>
 *
 * <p>Typical use:</p>
 *
 * <pre>
 * PluginService plugins = PluginService.create(Path.of("plugins"), "0.1.19");
 * plugins.install(Path.of("search-plugin-1.0.0.jar"));
 * plugins.enable("com.example.search");
 * </pre>
 *
 * <p>The service is {@link AutoCloseable} so a host can shut every plugin down deterministically at
 * process exit instead of relying on JVM teardown.</p>
 *
 * @since 2026-12-17
 */
public final class PluginService implements AutoCloseable {
    private final PluginStorageLayout layout;
    private final ExtensionEventBus eventBus;
    private final DrainCoordinator drainCoordinator;
    private final DefaultPluginManager manager;
    private final String platformVersion;

    private PluginService(
            PluginStorageLayout layout,
            ExtensionEventBus eventBus,
            DrainCoordinator drainCoordinator,
            DefaultPluginManager manager,
            String platformVersion) {
        this.layout = layout;
        this.eventBus = eventBus;
        this.drainCoordinator = drainCoordinator;
        this.manager = manager;
        this.platformVersion = platformVersion;
    }

    /**
     * Creates a service rooted at a directory.
     *
     * @param pluginHome      directory for installed plugins and plugin data
     * @param platformVersion version string reported to plugins
     * @return a ready service
     * @throws UncheckedIOException when the directory skeleton cannot be created
     */
    public static PluginService create(Path pluginHome, String platformVersion) {
        Bootstrap bs = bootstrap(pluginHome, platformVersion);
        DefaultPluginManager manager = new DefaultPluginManager(
                bs.layout, bs.bus, bs.drain, platformVersion);
        return new PluginService(bs.layout, bs.bus, bs.drain, manager, platformVersion);
    }

    /**
     * Connects the bus's dispatch path to the drain coordinator so plugin invocations are counted
     * in flight and a withdrawal waits for them instead of closing the loader underneath.
     *
     * @param bus   the bus to wire
     * @param drain the coordinator receiving call tracking
     */
    private static void wireInvocationGate(EventBusImpl bus, DrainCoordinator drain) {
        bus.setInvocationGate(com.openjiuwen.core.events.InvocationGate.of(
                pluginId -> {
                    try {
                        drain.beginCall(pluginId);
                        return true;
                    } catch (IllegalStateException withdrawn) {
                        // The gate is closed: the handler is skipped and the chain continues.
                        return false;
                    }
                },
                drain::endCall));
    }

    /**
     * Creates a service with a custom drain timeout, mainly for tests that must observe the timeout path.
     *
     * @param pluginHome      directory for installed plugins and plugin data
     * @param platformVersion version string reported to plugins
     * @param drainTimeout    grace period granted to in-flight calls during withdrawal
     * @return a ready service
     */
    public static PluginService create(Path pluginHome, String platformVersion,
                                       java.time.Duration drainTimeout) {
        Objects.requireNonNull(drainTimeout, "drainTimeout");
        Bootstrap bs = bootstrap(pluginHome, platformVersion);
        DefaultPluginManager manager = new DefaultPluginManager(
                bs.layout, bs.bus, bs.drain, platformVersion, drainTimeout);
        return new PluginService(bs.layout, bs.bus, bs.drain, manager, platformVersion);
    }

    /**
     * Shared initialisation for both {@code create} variants: layout, bus, drain, invocation gate.
     *
     * @param pluginHome      directory for installed plugins and plugin data
     * @param platformVersion version string reported to plugins
     * @return the wired bootstrap components
     */
    private static Bootstrap bootstrap(Path pluginHome, String platformVersion) {
        Objects.requireNonNull(pluginHome, "pluginHome");
        Objects.requireNonNull(platformVersion, "platformVersion");

        PluginStorageLayout layout = new PluginStorageLayout(pluginHome);
        try {
            layout.initialize();
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot initialise plugin storage at " + pluginHome, failure);
        }

        EventBusImpl bus = new EventBusImpl();
        DrainCoordinator drain = new DrainCoordinator();
        wireInvocationGate(bus, drain);
        return new Bootstrap(layout, bus, drain);
    }

    private record Bootstrap(PluginStorageLayout layout, EventBusImpl bus, DrainCoordinator drain) {
    }

    /**
     * Installs a plugin artifact.
     *
     * @param artifactPath path to the plugin jar or zip
     * @return the parsed descriptor
     * @throws PluginException when the artifact fails validation
     */
    public PluginDescriptor install(Path artifactPath) throws PluginException {
        return manager.install(artifactPath);
    }

    /**
     * Enables an installed plugin.
     *
     * @param pluginId the plugin identifier
     * @throws PluginException when the plugin is missing or fails to start
     */
    public void enable(String pluginId) throws PluginException {
        manager.enable(pluginId);
    }

    /**
     * Disables an enabled plugin, draining in-flight calls first.
     *
     * @param pluginId the plugin identifier
     * @throws PluginException when the plugin is missing or not enabled
     */
    public void disable(String pluginId) throws PluginException {
        manager.disable(pluginId);
    }

    /**
     * Uninstalls an installed plugin and removes its files.
     *
     * @param pluginId the plugin identifier
     * @return the unload outcome
     * @throws PluginException when the plugin is missing or still enabled
     */
    public UnloadResult uninstall(String pluginId) throws PluginException {
        return manager.uninstall(pluginId);
    }

    /**
     * Hot-updates a plugin: install the new artifact, publish replacement handlers, then withdraw the
     * old generation, all without dropping an in-flight call.
     *
     * @param pluginId the plugin identifier
     * @param newJar   path to the replacement artifact
     * @return the unload outcome of the withdrawn generation
     * @throws PluginException when any step fails; the previous generation stays live
     */
    public UnloadResult hotUpdate(String pluginId, Path newJar) throws PluginException {
        return manager.hotUpdate(pluginId, newJar);
    }

    /**
     * The plugin manager, for code that needs lifecycle listeners or finer control.
     *
     * @return the manager behind this service
     */
    public PluginManager manager() {
        return manager;
    }

    /**
     * The shared event bus, for host code that needs to register CORE handlers or dispatch events.
     *
     * @return the bus
     */
    public ExtensionEventBus eventBus() {
        return eventBus;
    }

    /**
     * The shared drain coordinator, for host code that wraps plugin invocations.
     *
     * @return the coordinator
     */
    public DrainCoordinator drainCoordinator() {
        return drainCoordinator;
    }

    /**
     * The storage layout.
     *
     * @return the layout
     */
    public PluginStorageLayout layout() {
        return layout;
    }

    /**
     * Version string reported to plugins.
     *
     * @return the platform version
     */
    public String platformVersion() {
        return platformVersion;
    }

    /**
     * A point-in-time view of every plugin's state, handlers and in-flight counts.
     *
     * @return the snapshot
     */
    public PluginSnapshot snapshot() {
        return manager.snapshot();
    }

    /**
     * Disables every enabled plugin, most recently enabled first.
     *
     * <p>Failures are logged and do not stop the remaining shutdown, so one broken plugin cannot block
     * process exit.</p>
     */
    @Override
    public void close() {
        for (var descriptor : manager.listEnabled()) {
            try {
                manager.disable(descriptor.id());
            } catch (PluginException failure) {
                org.slf4j.LoggerFactory.getLogger(PluginService.class)
                        .warn("could not disable plugin {} during shutdown", descriptor.id(), failure);
            }
        }
    }
}

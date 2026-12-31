/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.lifecycle;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.exception.PluginException;
import com.openjiuwen.core.extension.model.PluginSnapshot;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.model.RestartReason;
import com.openjiuwen.core.extension.model.UnloadResult;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Orchestrates the full lifecycle of every plugin.
 *
 * <h2>Operation phases</h2>
 *
 * <p>Installation and activation are deliberately separate. {@link #install(Path)} only extracts and
 * validates an artifact: no plugin code runs, so a malicious or broken artifact cannot affect the
 * running system. {@link #enable(String)} is what instantiates plugin code and publishes handlers.</p>
 *
 * <h2>Atomic activation</h2>
 *
 * <p>Enablement is all-or-nothing. Handler declarations are staged through
 * {@code ExtensionRegistrar} and published in one bus call, so dispatch never observes a
 * half-enabled plugin. If any step fails, everything already created is torn down again.</p>
 *
 * <h2>Ordered withdrawal</h2>
 *
 * <p>Disablement drains before it unpublishes: in-flight calls finish against the old handlers, then
 * the handlers are withdrawn, then the class loader is closed. Closing a loader while its code is
 * still executing would produce {@code NoClassDefFoundError}, so the order is not negotiable.</p>
 *
 * <p>Implementations must be thread safe. Lifecycle operations on the same plugin serialise; distinct
 * plugins may proceed concurrently.</p>
 *
 * @since 2026-12-17
 */
public interface PluginManager {

    // ---------------------------------------------------------------- install / uninstall
    /**
     * Installs a plugin artifact without running any of its code.
     *
     * <p>Performs the security checks (symlink, zip bomb, path escape, optional signature), extracts
     * the artifact into the plugin directory, parses {@code META-INF/jiuwen-plugin.yaml} and verifies
     * that declared plugin dependencies are already installed.</p>
     *
     * @param pluginFile the plugin jar or zip
     * @return the parsed descriptor; the plugin is left in {@link PluginState#INSTALLED}
     * @throws PluginException when the artifact is unsafe, malformed, or has unmet dependencies
     */
    PluginDescriptor install(Path pluginFile) throws PluginException;

    /**
     * Removes a plugin and its files.
     *
     * <p>An enabled plugin is disabled first. The descriptor is forgotten only after the drain report
     * shows nothing retained.</p>
     *
     * @param pluginId the plugin to remove
     * @return the drain report describing what was cleaned up
     * @throws PluginException when the plugin is unknown or withdrawal fails
     */
    UnloadResult uninstall(String pluginId) throws PluginException;

    // ---------------------------------------------------------------- enable / disable

    /**
     * Activates a plugin: creates its class loader, instantiates its extensions, and publishes their
     * handlers.
     *
     * <p>Idempotent for an already enabled plugin.</p>
     *
     * @param pluginId the plugin to activate
     * @throws PluginException when loading, prepare or publish fails; the plugin ends in
     *                         {@link PluginState#ERROR} with everything rolled back
     */
    void enable(String pluginId) throws PluginException;

    /**
     * Deactivates a plugin: drains, unpublishes, destroys extensions and closes the class loader.
     *
     * <p>Idempotent for an already disabled plugin.</p>
     *
     * @param pluginId the plugin to deactivate
     * @throws PluginException when the plugin is unknown
     */
    void disable(String pluginId) throws PluginException;

    // ---------------------------------------------------------------- hot update

    /**
     * Replaces a running plugin with a new artifact.
     *
     * <p>The new generation is published before the old one is withdrawn, then the old generation is
     * drained and its class loader closed. Callers therefore never see a window with no handler.</p>
     *
     * @param pluginId      the plugin to update
     * @param newPluginFile the replacement artifact
     * @return the drain report for the retired generation
     * @throws PluginException when the new artifact fails to load or the plugin is unknown
     */
    UnloadResult hotUpdate(String pluginId, Path newPluginFile) throws PluginException;

    /**
     * Restarts a plugin by disabling and re-enabling it.
     *
     * @param pluginId the plugin to restart
     * @param reason   why the restart was requested, recorded for diagnostics
     * @return the drain report from the disable half
     * @throws PluginException when the plugin is unknown or cannot be re-enabled
     */
    UnloadResult restart(String pluginId, RestartReason reason) throws PluginException;

    // ---------------------------------------------------------------- queries

    /**
     * Descriptor of an installed plugin.
     *
     * @param pluginId the plugin to look up
     * @return the descriptor, or empty when the plugin is not installed
     */
    Optional<PluginDescriptor> getDescriptor(String pluginId);

    /**
     * Every installed plugin, in installation order.
     *
     * @return descriptors of all installed plugins
     */
    List<PluginDescriptor> listInstalled();

    /**
     * Every plugin currently serving dispatch.
     *
     * @return descriptors of enabled plugins
     */
    List<PluginDescriptor> listEnabled();

    /**
     * Current lifecycle state.
     *
     * @param pluginId the plugin to inspect
     * @return the state, or {@link PluginState#UNINSTALLED} when the plugin is unknown
     */
    PluginState getState(String pluginId);

    /**
     * Point-in-time view of all plugins.
     *
     * @return the snapshot
     */
    PluginSnapshot snapshot();

    // ---------------------------------------------------------------- observers

    /**
     * Registers a lifecycle observer.
     *
     * @param listener the observer to add
     */
    void addLifecycleListener(PluginLifecycleListener listener);

    /**
     * Removes a lifecycle observer.
     *
     * @param listener the observer to remove
     */
    void removeLifecycleListener(PluginLifecycleListener listener);
}

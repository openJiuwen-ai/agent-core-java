/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.manager;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.factory.ExtensionFactory;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.classloader.PluginClassLoader;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Mutable runtime record for one installed plugin.
 *
 * <p>Separates what the platform knows about a plugin (descriptor, state) from what it currently has
 * loaded (class loader, extension factories, published handler ids). Those two halves move
 * independently: a disabled plugin keeps its descriptor but holds no live resources.</p>
 *
 * <p>All fields are guarded by the owning {@code DefaultPluginManager}'s per-plugin lock. This class
 * is not thread safe on its own and is never exposed outside the manager.</p>
 */
final class PluginRecord {
    /** Installation facts; replaced wholesale by a hot update. */
    private PluginDescriptor descriptor;

    /** Directory the current version was extracted into. */
    private Path artifactDir;

    /** Current lifecycle state. */
    private PluginState state = PluginState.UNINSTALLED;

    /** Loader owning the current generation, {@code null} when not loaded. */
    private PluginClassLoader classLoader;

    /** Factories created for the current generation, in descriptor order. */
    private final List<ExtensionFactory> factories = new ArrayList<>();

    /** Handler ids published for the current generation. */
    private final List<String> publishedHandlerIds = new ArrayList<>();

    /**
     * Factories of generations that could not be drained yet, kept so they are destroyed once a later
     * withdrawal succeeds in draining them.
     */
    private final List<ExtensionFactory> retiredFactories = new ArrayList<>();

    /** Loaders of generations that could not be drained yet, kept open to avoid NoClassDefFoundError. */
    private final List<PluginClassLoader> retiredLoaders = new ArrayList<>();

    /** When the plugin was first installed. */
    private final Instant installedAt = Instant.now();

    /** Last failure recorded for this plugin, {@code null} when healthy. */
    private Throwable lastFailure;

    /**
     * Creates a record for a freshly installed plugin.
     *
     * @param descriptor  the parsed descriptor
     * @param artifactDir where the artifact was extracted
     */
    PluginRecord(PluginDescriptor descriptor, Path artifactDir) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.artifactDir = Objects.requireNonNull(artifactDir, "artifactDir");
    }

    PluginDescriptor descriptor() {
        return descriptor;
    }

    void descriptor(PluginDescriptor replacement) {
        this.descriptor = Objects.requireNonNull(replacement, "replacement");
    }

    String pluginId() {
        return descriptor.id();
    }

    Path artifactDir() {
        return artifactDir;
    }

    void artifactDir(Path dir) {
        this.artifactDir = Objects.requireNonNull(dir, "dir");
    }

    PluginState state() {
        return state;
    }

    void state(PluginState newState) {
        this.state = Objects.requireNonNull(newState, "newState");
    }

    PluginClassLoader classLoader() {
        return classLoader;
    }

    void classLoader(PluginClassLoader loader) {
        this.classLoader = loader;
    }

    List<ExtensionFactory> factories() {
        return factories;
    }

    void addFactory(ExtensionFactory factory) {
        factories.add(Objects.requireNonNull(factory, "factory"));
    }

    List<String> publishedHandlerIds() {
        return publishedHandlerIds;
    }

    void publishedHandlerIds(List<String> ids) {
        publishedHandlerIds.clear();
        if (ids != null) {
            publishedHandlerIds.addAll(ids);
        }
    }

    Instant installedAt() {
        return installedAt;
    }

    Throwable lastFailure() {
        return lastFailure;
    }

    void lastFailure(Throwable failure) {
        this.lastFailure = failure;
    }

    List<ExtensionFactory> retiredFactories() {
        return retiredFactories;
    }

    List<PluginClassLoader> retiredLoaders() {
        return retiredLoaders;
    }

    void retire(List<ExtensionFactory> factories, PluginClassLoader loader) {
        if (factories != null) {
            retiredFactories.addAll(factories);
        }
        if (loader != null) {
            retiredLoaders.add(loader);
        }
    }

    /**
     * Drops every handle to the loaded generation so a reload starts clean.
     */
    void clearLoadedGeneration() {
        factories.clear();
        publishedHandlerIds.clear();
        classLoader = null;
    }

    /**
     * Whether any live resource is still attached.
     *
     * @return {@code true} when a loader, factory or handler id remains
     */
    boolean hasLiveResources() {
        return classLoader != null || !factories.isEmpty() || !publishedHandlerIds.isEmpty()
                || !retiredFactories.isEmpty() || !retiredLoaders.isEmpty();
    }

    @Override
    public String toString() {
        return "PluginRecord{" + pluginId() + " " + descriptor.version() + " " + state + "}";
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.manager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Directory layout used to store installed plugins.
 *
 * <pre>
 * &lt;root&gt;/
 *   plugins/&lt;pluginId&gt;/&lt;version&gt;/        extracted artifact
 *   data/&lt;pluginId&gt;/                      writable data directory handed to the plugin
 *   staging/                              temporary extraction area
 * </pre>
 *
 * <p>The version level lets two versions of a plugin coexist during a hot update: the new artifact is
 * extracted beside the old one, then the old directory is deleted only after its generation has been
 * drained. Without that, extraction would have to overwrite files still mapped by a live class
 * loader.</p>
 *
 * @since 2026-12-17
 */
public final class PluginStorageLayout {
    private final Path root;

    /**
     * Creates a layout rooted at a directory.
     *
     * @param root the platform's plugin home
     */
    public PluginStorageLayout(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    /**
     * Creates the directory skeleton.
     *
     * @throws IOException when a directory cannot be created
     */
    public void initialize() throws IOException {
        Files.createDirectories(pluginsRoot());
        Files.createDirectories(dataRoot());
        Files.createDirectories(stagingRoot());
    }

    /**
     * Root of the layout.
     *
     * @return the absolute root path
     */
    public Path root() {
        return root;
    }

    /**
     * Directory holding every extracted plugin.
     *
     * @return {@code <root>/plugins}
     */
    public Path pluginsRoot() {
        return root.resolve("plugins");
    }

    /**
     * Directory holding per-plugin writable data.
     *
     * @return {@code <root>/data}
     */
    public Path dataRoot() {
        return root.resolve("data");
    }

    /**
     * Scratch directory for extraction.
     *
     * @return {@code <root>/staging}
     */
    public Path stagingRoot() {
        return root.resolve("staging");
    }

    /**
     * Directory a specific plugin version extracts into.
     *
     * @param pluginId the plugin id
     * @param version  the plugin version
     * @return the versioned directory
     */
    public Path pluginVersionDir(String pluginId, String version) {
        return pluginsRoot().resolve(sanitize(pluginId)).resolve(sanitize(version));
    }

    /**
     * Directory holding all versions of one plugin.
     *
     * @param pluginId the plugin id
     * @return the plugin directory
     */
    public Path pluginDir(String pluginId) {
        return pluginsRoot().resolve(sanitize(pluginId));
    }

    /**
     * Writable data directory for a plugin.
     *
     * @param pluginId the plugin id
     * @return the data directory
     */
    public Path dataDir(String pluginId) {
        return dataRoot().resolve(sanitize(pluginId));
    }

    /**
     * Creates the data directory for a plugin.
     *
     * @param pluginId the plugin id
     * @return the created data directory
     * @throws IOException when the directory cannot be created
     */
    public Path ensureDataDir(String pluginId) throws IOException {
        Path dir = dataDir(pluginId);
        Files.createDirectories(dir);
        return dir;
    }

    /**
     * Creates a fresh staging directory for an extraction.
     *
     * @return a uniquely named staging directory
     * @throws IOException when the directory cannot be created
     */
    public Path newStagingDir() throws IOException {
        Files.createDirectories(stagingRoot());
        return Files.createTempDirectory(stagingRoot(), "install-");
    }

    /**
     * Rejects ids and versions that would escape the layout.
     *
     * <p>The manifest parser already constrains plugin ids to a safe character set. This second check
     * exists because the layout is also reachable from code paths that never parsed a manifest.</p>
     *
     * @param component the id or version component to validate
     * @return the validated component
     */
    private static String sanitize(String component) {
        Objects.requireNonNull(component, "component");
        if (component.isEmpty()
                || component.contains("..")
                || component.contains("/")
                || component.contains("\\")
                || component.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("unsafe path component: '" + component + "'");
        }
        return component;
    }
}

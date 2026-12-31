/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.descriptor;

import com.openjiuwen.core.extension.exception.PluginException;
import com.openjiuwen.core.extension.manifest.PluginManifestException;
import com.openjiuwen.core.extension.manifest.PluginManifestParser;

import java.nio.file.Path;

/**
 * Loads a descriptor from a manifest file.
 *
 * <p>A thin seam over {@link PluginManifestParser} so the manager depends on "load a descriptor from
 * this path" rather than on the parser's shape. It also centralises the translation of a manifest
 * failure into the checked {@link PluginException} the manager's contract promises.</p>
 *
 * @since 2026-12-17
 */
public final class DescriptorLoader {
    private DescriptorLoader() {
    }

    /**
     * Parses a manifest file.
     *
     * @param manifest the manifest path
     * @param parser   the parser to use
     * @return the descriptor and its source path
     * @throws PluginException when the manifest is missing or invalid
     */
    public static LoadedDescriptor load(Path manifest, PluginManifestParser parser) throws PluginException {
        try {
            return new LoadedDescriptor(parser.parse(manifest), manifest);
        } catch (PluginManifestException failure) {
            // Preserve the plugin id the parser managed to recover before failing.
            throw new PluginException(failure.pluginId(), failure.getMessage(), failure);
        }
    }
}

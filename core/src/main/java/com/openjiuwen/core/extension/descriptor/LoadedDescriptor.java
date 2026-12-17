package com.openjiuwen.core.extension.descriptor;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;

import java.nio.file.Path;

/**
 * A descriptor together with the path it was read from.
 *
 * @param descriptor the parsed descriptor
 * @param source     file the descriptor was parsed from
 */
public record LoadedDescriptor(PluginDescriptor descriptor, Path source) {
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.descriptor;

import com.openjiuwen.core.extension.descriptor.PluginConfig;
import com.openjiuwen.core.extension.descriptor.PluginDescriptor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Derives runtime objects from a parsed descriptor.
 *
 * <p>Keeps the descriptor-to-runtime translation in one place so a hot update, a fresh enable and a
 * test all build the same context shape.</p>
 *
 * @since 2026-12-17
 */
public final class DescriptorSupport {
    private DescriptorSupport() {
    }

    /**
     * Builds the configuration handed to a plugin.
     *
     * <p>The descriptor's declarative fields are flattened into string-keyed values. Plugins therefore
     * read configuration through one uniform mechanism instead of reaching into the descriptor, which
     * keeps the plugin-facing surface small and stable.</p>
     *
     * @param descriptor the plugin descriptor
     * @return the configuration view
     */
    public static PluginConfig configFrom(PluginDescriptor descriptor) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("plugin.id", descriptor.id());
        values.put("plugin.version", descriptor.version());
        values.put("plugin.domain", descriptor.domain());
        values.put("plugin.enabled", descriptor.isEnabled());
        values.put("plugin.bundle", descriptor.isBundle());
        values.put("security.trustLevel", descriptor.securityConfig().trustLevel());
        values.put("classloader.mode", descriptor.classloaderConfig().mode());
        return new PluginConfig(descriptor.id(), values);
    }

    /**
     * Package names a descriptor's extensions live in.
     *
     * <p>Used for split package detection: two plugins contributing the same package would otherwise
     * produce classes that cannot be cast to each other.</p>
     *
     * @param descriptor the plugin descriptor
     * @return distinct package names, in declaration order
     */
    public static java.util.List<String> packagesOf(PluginDescriptor descriptor) {
        java.util.Set<String> packages = new java.util.LinkedHashSet<>();
        for (PluginDescriptor.ExtensionDescriptor extension : descriptor.extensions()) {
            String module = extension.module();
            int lastDot = module.lastIndexOf('.');
            if (lastDot > 0) {
                packages.add(module.substring(0, lastDot));
            }
        }
        return java.util.List.copyOf(packages);
    }
}

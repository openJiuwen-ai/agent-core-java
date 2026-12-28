/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.descriptor;

import java.util.List;

/**
 * Parsed form of {@code META-INF/jiuwen-plugin.yaml}.
 *
 * @param id                 unique plugin identifier, conventionally reverse-DNS
 * @param version            semantic version of the plugin
 * @param domain             functional domain the plugin belongs to
 * @param requiresPackages   other plugin ids that must be installed first
 * @param minJavaVersion     minimum JVM version the plugin supports
 * @param isEnabled          whether the plugin is enabled on install
 * @param isBundle           whether this descriptor aggregates member plugins
 * @param members            member plugin ids when {@code isBundle} is {@code true}
 * @param extensions         extension entry points this plugin contributes
 * @param classloaderConfig  class loader isolation policy
 * @param securityConfig     trust level and granted permissions
 */
public record PluginDescriptor(
        String id,
        String version,
        String domain,
        List<String> requiresPackages,
        String minJavaVersion,
        boolean isEnabled,
        boolean isBundle,
        List<String> members,
        List<ExtensionDescriptor> extensions,
        ClassLoaderConfig classloaderConfig,
        SecurityConfig securityConfig) {

    public PluginDescriptor {
        requiresPackages = requiresPackages == null ? List.of() : List.copyOf(requiresPackages);
        members = members == null ? List.of() : List.copyOf(members);
        extensions = extensions == null ? List.of() : List.copyOf(extensions);
    }

    /**
     * One contributed extension entry point.
     *
     * @param id       extension identifier, unique within its plugin
     * @param runtime  extension point family, for example {@code TOOL} or {@code PROMPT}
     * @param module   fully-qualified {@code ExtensionFactory} implementation
     * @param requires other extension ids this one depends on
     */
    public record ExtensionDescriptor(
            String id,
            String runtime,
            String module,
            List<String> requires) {

        public ExtensionDescriptor {
            requires = requires == null ? List.of() : List.copyOf(requires);
        }
    }

    /**
     * Class loader isolation policy.
     *
     * @param mode      {@code PARENT_FIRST_WHITELIST} or {@code CHILD_FIRST}
     * @param whitelist package prefixes that resolve through the parent loader first
     */
    public record ClassLoaderConfig(String mode, List<String> whitelist) {

        /** Default policy: everything except whitelisted prefixes loads child-first. */
        public static final String PARENT_FIRST_WHITELIST = "PARENT_FIRST_WHITELIST";

        /** Alternative policy: always delegate to the parent loader first. */
        public static final String CHILD_FIRST = "CHILD_FIRST";

        public ClassLoaderConfig {
            whitelist = whitelist == null ? List.of() : List.copyOf(whitelist);
        }

        /**
         * Whether whitelisted prefixes should be resolved parent-first.
         *
         * @return {@code true} for the default policy
         */
        public boolean isParentFirstWhitelist() {
            return PARENT_FIRST_WHITELIST.equals(mode);
        }
    }

    /**
     * Security posture of the plugin.
     *
     * @param trustLevel  one of {@code PLATFORM}, {@code PARTNER}, {@code UNTRUSTED}
     * @param permissions granted permission tokens
     */
    public record SecurityConfig(String trustLevel, List<String> permissions) {

        public SecurityConfig {
            permissions = permissions == null ? List.of() : List.copyOf(permissions);
        }
    }

    /**
     * Whether this plugin needs a dedicated class loader.
     *
     * @return {@code true} when at least one extension entry point is declared
     */
    public boolean hasExtensions() {
        return !extensions.isEmpty();
    }
}

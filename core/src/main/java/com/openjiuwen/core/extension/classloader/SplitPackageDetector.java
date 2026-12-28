/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.classloader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Detects packages that more than one plugin contributes to.
 *
 * <p>Split packages are a JVM-specific hazard with no Python analogue. When two loaders each define a
 * class in the same package, code compiled against one definition fails a cast against the other even
 * though the source is identical. Because the platform's loader policy is parent-first for whitelisted
 * prefixes and child-first elsewhere, a split package silently produces two distinct classes where the
 * developer expects one.</p>
 *
 * <p>This detector runs before a plugin is enabled and reports collisions so they can be rejected at
 * install time rather than surfacing as a runtime cast failure.</p>
 *
 * @since 2026-12-17
 */
public final class SplitPackageDetector {
    /** Map of package name to the plugins contributing it. */
    private final Map<String, Set<String>> packageOwners = new HashMap<>();

    /**
     * Records the packages a plugin contributes.
     *
     * @param pluginId      the plugin
     * @param packageNames  binary package names the plugin ships classes for
     */
    public synchronized void register(String pluginId, List<String> packageNames) {
        Objects.requireNonNull(pluginId, "pluginId");
        if (packageNames == null) {
            return;
        }
        for (String packageName : packageNames) {
            if (packageName == null || packageName.isEmpty()) {
                continue;
            }
            packageOwners.computeIfAbsent(packageName, key -> new LinkedHashSet<>()).add(pluginId);
        }
    }

    /**
     * Removes a plugin's contributions.
     *
     * @param pluginId the plugin that was uninstalled
     */
    public synchronized void unregister(String pluginId) {
        if (pluginId == null) {
            return;
        }
        List<String> emptied = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : packageOwners.entrySet()) {
            entry.getValue().remove(pluginId);
            if (entry.getValue().isEmpty()) {
                emptied.add(entry.getKey());
            }
        }
        for (String packageName : emptied) {
            packageOwners.remove(packageName);
        }
    }

    /**
     * Finds packages shared by two or more plugins.
     *
     * @return a map of package name to the plugins that collide on it
     */
    public synchronized Map<String, Set<String>> detect() {
        Map<String, Set<String>> collisions = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : packageOwners.entrySet()) {
            if (entry.getValue().size() > 1) {
                collisions.put(entry.getKey(), Set.copyOf(entry.getValue()));
            }
        }
        return collisions;
    }

    /**
     * Checks whether adding a plugin would introduce a split package.
     *
     * <p>Used as an install-time gate: a plugin whose packages already belong to another plugin is
     * rejected before anything is extracted.</p>
     *
     * @param pluginId     the candidate plugin
     * @param packageNames packages it would contribute
     * @return the packages that already belong to a different plugin
     */
    public synchronized List<String> conflictingPackages(String pluginId, List<String> packageNames) {
        if (packageNames == null || packageNames.isEmpty()) {
            return List.of();
        }
        List<String> conflicts = new ArrayList<>();
        for (String packageName : packageNames) {
            Set<String> owners = packageOwners.get(packageName);
            if (owners == null) {
                continue;
            }
            boolean isOwnedByOther = owners.stream().anyMatch(owner -> !owner.equals(pluginId));
            if (isOwnedByOther) {
                conflicts.add(packageName);
            }
        }
        return conflicts;
    }

    /**
     * Packages currently tracked.
     *
     * @return the tracked package names
     */
    public synchronized Set<String> trackedPackages() {
        return Set.copyOf(packageOwners.keySet());
    }
}

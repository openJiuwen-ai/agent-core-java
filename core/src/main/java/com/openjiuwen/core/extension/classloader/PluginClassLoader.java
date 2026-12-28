/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.classloader;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Isolating class loader for plugins.
 *
 * <p>The isolation policy is <em>parent-first for whitelisted prefixes, child-first otherwise</em>.
 * That asymmetry matters:</p>
 *
 * <ul>
 *   <li>Contract types such as {@code com.openjiuwen.core.extension.} and {@code java.} must resolve
 *       through the parent, because a plugin's implementation of a contract is useless if it
 *       implements a different copy of that interface than the platform checks against. This is the
 *       classic {@code ClassCastException: X cannot be cast to X}.</li>
 *   <li>Everything else must resolve child-first so two plugins can ship conflicting versions of the
 *       same library without colliding.</li>
 * </ul>
 *
 * <p>The loader tracks the class names it defined itself, which {@code RetentionDetector} uses to
 * attribute leaks after uninstall.</p>
 *
 * @since 2026-12-17
 */
public class PluginClassLoader extends URLClassLoader {
    /** Prefixes that must always resolve through the parent loader. */
    private static final List<String> MANDATORY_PREFIXES = List.of(
            "com.openjiuwen.core.extension.",
            "com.openjiuwen.core.events.",
            "java.",
            "javax.",
            "jdk.");

    /** Packages that always resolve through the parent loader by default. */
    private static final List<String> DEFAULT_WHITELIST = List.of(
            "com.openjiuwen.core.extension.",
            "com.openjiuwen.core.events.",
            "java.",
            "javax.",
            "jdk.",
            "org.slf4j.");

    private final String pluginId;
    private final List<String> whitelistPrefixes;
    private final boolean isParentFirstAll;
    private final Set<String> selfDefinedClasses = ConcurrentHashMap.newKeySet();

    /**
     * Closure flag.
     *
     * <p>Tracked explicitly because {@link URLClassLoader} offers no way to observe closure: on JDK 17
     * {@code findResource} keeps returning {@code null} after {@code close()} rather than throwing, so a
     * behavioural probe cannot distinguish open from closed. Retention detection therefore relies on
     * this flag instead of guessing.</p>
     */
    private volatile boolean isClosed;

    /**
     * Creates a loader with the default whitelist.
     *
     * @param pluginId the plugin this loader belongs to
     * @param urls     plugin artifact locations
     * @param parent   delegation parent, normally the platform loader
     */
    public PluginClassLoader(String pluginId, URL[] urls, ClassLoader parent) {
        this(pluginId, urls, parent, DEFAULT_WHITELIST);
    }

    /**
     * Creates a loader with an explicit whitelist.
     *
     * @param pluginId the plugin this loader belongs to
     * @param urls     plugin artifact locations
     * @param parent   delegation parent
     * @param whitelist package prefixes resolved parent-first
     */
    public PluginClassLoader(String pluginId, URL[] urls, ClassLoader parent, List<String> whitelist) {
        this(pluginId, urls, parent, whitelist,
                com.openjiuwen.core.extension.descriptor.PluginDescriptor.ClassLoaderConfig
                        .PARENT_FIRST_WHITELIST);
    }

    /**
     * Creates a loader with an explicit whitelist and delegation mode.
     *
     * @param pluginId the plugin this loader belongs to
     * @param urls     plugin artifact locations
     * @param parent   delegation parent
     * @param whitelist package prefixes resolved parent-first
     * @param mode     {@code PARENT_FIRST_WHITELIST} or {@code CHILD_FIRST}; in {@code CHILD_FIRST}
     *                 mode every class resolves through the parent before the plugin is consulted
     */
    public PluginClassLoader(String pluginId, URL[] urls, ClassLoader parent, List<String> whitelist,
                             String mode) {
        super(urls, parent);
        this.pluginId = Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(parent, "parent");
        this.whitelistPrefixes = mergeWhitelist(whitelist);
        this.isParentFirstAll = com.openjiuwen.core.extension.descriptor.PluginDescriptor.ClassLoaderConfig
                .CHILD_FIRST.equals(mode);
    }

    /**
     * Merges a plugin-supplied whitelist with the mandatory contract prefixes.
     *
     * <p>A plugin may add prefixes but cannot remove the mandatory ones, because dropping the
     * contract prefixes would let the plugin redefine platform interfaces and cause
     * {@code ClassCastException} across every boundary.</p>
     *
     * @param supplied the plugin-supplied prefixes, may be {@code null}
     * @return the merged, deduplicated whitelist
     */
    private static List<String> mergeWhitelist(List<String> supplied) {
        if (supplied == null || supplied.isEmpty()) {
            return DEFAULT_WHITELIST;
        }
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(MANDATORY_PREFIXES);
        merged.addAll(supplied);
        return List.copyOf(merged);
    }

    @Override
    protected Class<?> loadClass(String name, boolean isResolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                if (isResolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }

            if (isParentFirstAll || isWhitelisted(name)) {
                // Contract and JDK types must be shared with the platform, never redefined here.
                return super.loadClass(name, isResolve);
            }

            try {
                Class<?> defined = findClass(name);
                selfDefinedClasses.add(name);
                if (isResolve) {
                    resolveClass(defined);
                }
                return defined;
            } catch (ClassNotFoundException notInPlugin) {
                // Not shipped by the plugin: fall back to the parent so platform utilities still work.
                return super.loadClass(name, isResolve);
            }
        }
    }

    /**
     * Whether a class name must resolve through the parent loader.
     *
     * @param className the binary class name
     * @return {@code true} when the name matches a whitelisted prefix
     */
    public boolean isWhitelisted(String className) {
        for (String prefix : whitelistPrefixes) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Class names this loader defined itself.
     *
     * @return an immutable snapshot of the self-defined class names
     */
    public Set<String> getSelfDefinedClasses() {
        return Set.copyOf(selfDefinedClasses);
    }

    /**
     * The plugin this loader belongs to.
     *
     * @return the plugin id
     */
    public String pluginId() {
        return pluginId;
    }

    /**
     * Whitelist prefixes in effect.
     *
     * @return the resolved whitelist
     */
    public List<String> whitelistPrefixes() {
        return whitelistPrefixes;
    }

    /**
     * Whether this loader has been closed.
     *
     * @return {@code true} after {@link #close()} has run
     */
    public boolean isClosed() {
        return isClosed;
    }

    @Override
    public void close() throws IOException {
        // Only mark closed once the underlying loader actually closed: a failed close must remain
        // observable to retention detection.
        super.close();
        selfDefinedClasses.clear();
        isClosed = true;
    }
}

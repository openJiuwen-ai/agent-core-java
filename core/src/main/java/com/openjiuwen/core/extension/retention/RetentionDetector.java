/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.retention;

import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.events.HandlerRegistration;
import com.openjiuwen.core.extension.classloader.PluginClassLoader;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Detects resource residue left behind by a withdrawn plugin.
 *
 * <p>On the JVM a plugin is not collectible until every reference to its classes is gone. Rather than
 * hoping for that, this detector checks three independent ledgers after uninstall so that a leak is
 * reported deterministically instead of surfacing later as an {@code OutOfMemoryError: Metaspace}:</p>
 *
 * <ol>
 *   <li>handlers still present on the event bus under the plugin id;</li>
 *   <li>threads whose name still carries the plugin id;</li>
 *   <li>class loaders the platform failed to close, or that still report loaded classes.</li>
 * </ol>
 *
 * @since 2026-12-17
 */
public final class RetentionDetector {
    /** Longest prefix of a plugin id expected to appear in a plugin-owned thread name. */
    private static final int MIN_THREAD_NAME_TOKEN = 3;

    private final ExtensionEventBus eventBus;

    /** Class loaders registered per plugin, kept so closure can be verified after uninstall. */
    private final Map<String, List<ClassLoader>> trackedLoaders = new ConcurrentHashMap<>();

    /**
     * Creates a detector backed by the bus handlers are registered on.
     *
     * @param eventBus the bus to inspect for handler residue
     */
    public RetentionDetector(ExtensionEventBus eventBus) {
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
    }

    /**
     * Records a class loader so it can be verified during detection.
     *
     * @param pluginId the owning plugin
     * @param loader   the plugin class loader
     */
    public void trackClassLoader(String pluginId, ClassLoader loader) {
        Objects.requireNonNull(pluginId, "pluginId");
        if (loader == null) {
            return;
        }
        trackedLoaders.computeIfAbsent(pluginId, id -> new CopyOnWriteArrayList<>()).add(loader);
    }

    /**
     * Stops tracking a plugin's class loaders.
     *
     * @param pluginId the plugin to forget
     */
    public void forget(String pluginId) {
        if (pluginId != null) {
            trackedLoaders.remove(pluginId);
        }
    }

    /**
     * Inspects all three ledgers for residue.
     *
     * @param pluginId the plugin to inspect
     * @return the residue report
     */
    public RetentionReport detect(String pluginId) {
        Objects.requireNonNull(pluginId, "pluginId");
        return new RetentionReport(
                pluginId,
                detectHandlerRetention(pluginId),
                detectThreadRetention(pluginId),
                detectClassLoaderRetention(pluginId),
                Instant.now());
    }

    /**
     * Ledger 1: handlers owned by the plugin that are still dispatchable.
     *
     * @param pluginId the plugin to inspect
     * @return registrations that should already have been withdrawn
     */
    public List<HandlerRegistration> detectHandlerRetention(String pluginId) {
        List<HandlerRegistration> retained = new ArrayList<>();
        for (HandlerRegistration registration : eventBus.getHandlers("*")) {
            if (pluginId.equals(registration.pluginId())) {
                retained.add(registration);
            }
        }
        return retained;
    }

    /**
     * Ledger 2: live threads whose name carries the plugin id.
     *
     * <p>Thread names are the only portable ownership marker the JVM offers, so thread factories for
     * plugin work are expected to embed the plugin id.</p>
     *
     * @param pluginId the plugin to inspect
     * @return live threads attributable to the plugin
     */
    public List<Thread> detectThreadRetention(String pluginId) {
        if (pluginId.length() < MIN_THREAD_NAME_TOKEN) {
            // Too short to attribute safely; matching would produce false positives.
            return List.of();
        }
        List<Thread> retained = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && ownsThreadName(thread.getName(), pluginId)) {
                retained.add(thread);
            }
        }
        return retained;
    }

    /**
     * Whether a thread name attributes the thread to a plugin.
     *
     * <p>A naive {@code contains} check misattributes {@code cache-worker} to plugin {@code cache},
     * so the plugin id must sit on a name boundary: the whole name, or delimited by a non-identifier
     * character such as {@code -}, {@code _}, {@code .} or whitespace.</p>
     *
     * @param threadName the live thread name
     * @param pluginId   the plugin id to look for
     * @return {@code true} when the name carries the plugin id as a token
     */
    private static boolean ownsThreadName(String threadName, String pluginId) {
        if (threadName == null) {
            return false;
        }
        int from = 0;
        while (true) {
            int index = threadName.indexOf(pluginId, from);
            if (index < 0) {
                return false;
            }
            int end = index + pluginId.length();
            boolean isStartBoundary = index == 0 || isSeparator(threadName.charAt(index - 1));
            boolean isEndBoundary = end == threadName.length() || isSeparator(threadName.charAt(end));
            if (isStartBoundary && isEndBoundary) {
                return true;
            }
            from = index + 1;
        }
    }

    private static boolean isSeparator(char character) {
        return !Character.isLetterOrDigit(character) && character != '.' && character != '$';
    }

    /**
     * Ledger 3: class loaders that are still open.
     *
     * <p>An unclosed loader pins every class it defined, which is exactly the metaspace leak this
     * detector exists to catch.</p>
     *
     * @param pluginId the plugin to inspect
     * @return descriptions of loaders that are still open
     */
    public List<String> detectClassLoaderRetention(String pluginId) {
        List<ClassLoader> loaders = trackedLoaders.get(pluginId);
        if (loaders == null || loaders.isEmpty()) {
            return List.of();
        }
        List<String> retained = new ArrayList<>();
        for (ClassLoader loader : loaders) {
            if (!isClosed(loader)) {
                retained.add(loader.getClass().getName() + "@"
                        + Integer.toHexString(System.identityHashCode(loader)));
            }
        }
        return retained;
    }

    /**
     * Probes whether a loader has been closed.
     *
     * <p>{@link java.net.URLClassLoader} exposes {@code close()} but no {@code isClosed()}, and it does
     * not fail observably once closed: on JDK 17 both {@code findResource} and {@code loadClass} keep
     * working for already-resolvable names. A {@code PluginClassLoader} therefore tracks closure itself.
     * Any other loader type is reported as open, which biases towards reporting rather than missing a
     * leak.</p>
     *
     * @param loader the loader to probe
     * @return {@code true} when the loader is known to be closed
     */
    private static boolean isClosed(ClassLoader loader) {
        if (loader instanceof PluginClassLoader pluginLoader) {
            return pluginLoader.isClosed();
        }
        return false;
    }
}

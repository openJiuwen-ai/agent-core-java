/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.retention;

import com.openjiuwen.core.events.HandlerRegistration;

import java.time.Instant;
import java.util.List;

/**
 * Result of a post-uninstall residue inspection.
 *
 * @param pluginId            the inspected plugin
 * @param retainedHandlers    handlers still registered on the bus
 * @param retainedThreads     live threads still carrying the plugin id in their name
 * @param retainedClassLoaders class loaders that could not be closed or still hold classes
 * @param detectedAt          inspection instant
 */
public record RetentionReport(
        String pluginId,
        List<HandlerRegistration> retainedHandlers,
        List<Thread> retainedThreads,
        List<String> retainedClassLoaders,
        Instant detectedAt) {

    public RetentionReport {
        retainedHandlers = retainedHandlers == null ? List.of() : List.copyOf(retainedHandlers);
        retainedThreads = retainedThreads == null ? List.of() : List.copyOf(retainedThreads);
        retainedClassLoaders =
                retainedClassLoaders == null ? List.of() : List.copyOf(retainedClassLoaders);
        detectedAt = detectedAt == null ? Instant.now() : detectedAt;
    }

    /**
     * Whether any residue was found.
     *
     * @return {@code true} when at least one ledger is non-empty
     */
    public boolean hasRetention() {
        return !retainedHandlers.isEmpty()
                || !retainedThreads.isEmpty()
                || !retainedClassLoaders.isEmpty();
    }

    /**
     * Alias used by the manager when deciding whether a plugin is clean enough to be marked disabled.
     *
     * @return {@code true} when any ledger is non-empty
     */
    public boolean hasResidue() {
        return hasRetention();
    }

    /**
     * Ids of handlers that survived unpublish.
     *
     * @return the retained handler ids
     */
    public java.util.List<String> retainedHandlerIds() {
        return retainedHandlers.stream()
                .map(HandlerRegistration::handlerId)
                .toList();
    }

    /**
     * Total number of retained items across all three ledgers.
     *
     * @return the summed residue count
     */
    public int totalRetained() {
        return retainedHandlers.size() + retainedThreads.size() + retainedClassLoaders.size();
    }

    /**
     * Renders a single-line summary suitable for an audit log.
     *
     * @return a compact description of the residue
     */
    public String summary() {
        return "plugin=" + pluginId
                + " handlers=" + retainedHandlers.size()
                + " threads=" + retainedThreads.size()
                + " classloaders=" + retainedClassLoaders.size();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.model;

/**
 * Lifecycle states a plugin moves through.
 *
 * <p>The normal path is {@code INSTALLED → LOADING → ENABLED → DISABLING → DISABLED → UNINSTALLED}.
 * {@link #STALE} is the terminal verdict for a plugin that could not be drained before its deadline:
 * its handlers are gone but resources may linger, which the retention detector will surface.</p>
 *
 * @since 2026-12-17
 */
public enum PluginState {
    /** Artifact extracted and descriptor parsed, no code loaded yet. */
    INSTALLED,

    /** Class loader and extension factory are being created. */
    LOADING,

    /** Handlers are published and dispatchable. */
    ENABLED,

    /** Drain and unpublish are in progress. */
    DISABLING,

    /** Handlers withdrawn and class loader closed. */
    DISABLED,

    /** Withdrawal in progress. */
    UNINSTALLING,

    /** Artifact removed. */
    UNINSTALLED,

    /** The plugin failed; inspect the recorded failure for detail. */
    ERROR,

    /** Drain timed out, so resources may still be held. */
    STALE;

    /**
     * Whether the plugin currently contributes live handlers.
     *
     * @return {@code true} only for {@link #ENABLED}
     */
    public boolean isActive() {
        return this == ENABLED;
    }

    /**
     * Whether the plugin has left the active lifecycle and cannot serve dispatch.
     *
     * @return {@code true} for the withdrawn states
     */
    public boolean isTerminal() {
        return this == DISABLED || this == UNINSTALLED || this == ERROR || this == STALE;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

/**
 * Handler priority tiers used by the extension event bus.
 *
 * <p>The dispatch order is {@link #USER} then {@link #BUILTIN} then {@link #CORE}. A handler that
 * returns a non-null output at a higher tier short-circuits the remaining tiers. {@link #CORE} is
 * the terminal tier: it always runs last and can never be short-circuited out of existence by
 * another core handler.</p>
 *
 * <p>Plugins are only allowed to declare {@link #USER} or {@link #BUILTIN}. The {@link #CORE} tier
 * is reserved for platform code so an installed plugin can never displace a built-in fallback.</p>
 *
 * @since 2026-12-17
 */
public enum HandlerLevel {
    /** Plugin contributed handler with the highest priority; may short-circuit lower tiers. */
    USER,

    /** Platform-provided handler shipped with the core distribution. */
    BUILTIN,

    /** Default fallback handler registered by the platform; always evaluated last. */
    CORE;

    /**
     * Whether a handler at this tier is allowed to terminate the dispatch chain by returning a
     * non-null output.
     *
     * @return {@code true} for {@link #USER} and {@link #BUILTIN}, {@code false} for {@link #CORE}
     */
    public boolean canShortCircuit() {
        return this == USER || this == BUILTIN;
    }

    /**
     * Whether a plugin is permitted to register handlers at this tier.
     *
     * @return {@code true} for every tier except {@link #CORE}
     */
    public boolean isPluginAssignable() {
        return this != CORE;
    }
}

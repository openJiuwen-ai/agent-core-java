/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.context;

/**
 * Platform capabilities exposed to plugins as read-only services.
 *
 * <p>Plugins receive platform services rather than direct access to platform internals. Each accessor
 * returns {@code null} when the host has not installed that service, so plugin code must tolerate
 * absence instead of assuming a fully featured platform.</p>
 *
 * @since 2026-12-17
 */
public interface PlatformServices {
    /**
     * Resolves a named service the platform chose to publish.
     *
     * @param serviceType the service contract
     * @param <T>         the service type
     * @return the service instance, or {@code null} when unavailable
     */
    <T> T lookup(Class<T> serviceType);

    /**
     * Whether a service is available.
     *
     * @param serviceType the service contract
     * @return {@code true} when {@link #lookup(Class)} would return a non-null instance
     */
    default boolean has(Class<?> serviceType) {
        return lookup(serviceType) != null;
    }

    /**
     * Platform version string, useful for compatibility checks inside a plugin.
     *
     * @return the host platform version
     */
    String platformVersion();
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.context;

import com.openjiuwen.core.extension.context.PlatformServices;

import java.util.Map;
import java.util.Objects;

/**
 * Default {@link PlatformServices} backed by a fixed service map.
 *
 * <p>Services are captured at construction, so a plugin sees a stable view for its whole lifetime and
 * cannot observe platform internals being swapped underneath it.</p>
 *
 * @since 2026-12-17
 */
public final class DefaultPlatformServices implements PlatformServices {
    private final Map<Class<?>, Object> services;
    private final String platformVersion;

    /**
     * Creates the registry.
     *
     * @param services        service instances keyed by their contract
     * @param platformVersion the host platform version string
     */
    public DefaultPlatformServices(Map<Class<?>, Object> services, String platformVersion) {
        this.services = services == null ? Map.of() : Map.copyOf(services);
        this.platformVersion = Objects.requireNonNull(platformVersion, "platformVersion");
    }

    /**
     * Creates an empty registry, useful for tests and for hosts that expose no services.
     *
     * @param platformVersion the host platform version string
     */
    public DefaultPlatformServices(String platformVersion) {
        this(Map.of(), platformVersion);
    }

    @Override
    public <T> T lookup(Class<T> serviceType) {
        if (serviceType == null) {
            return null;
        }
        return serviceType.cast(services.get(serviceType));
    }

    @Override
    public String platformVersion() {
        return platformVersion;
    }
}

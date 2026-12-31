/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.guard;

/**
 * Process-wide cache of {@link ToolResultGuardConfig#loadDefault()}.
 *
 * <p>{@link ToolResultGuardConfig} stays a value object with public constructors.
 * The cached instance lives here so those constructors are not part of a singleton.</p>
 *
 * @since 0.1.19
 */
final class ToolResultGuardConfigCache {
    private static volatile ToolResultGuardConfig defaultConfig;

    private ToolResultGuardConfigCache() {
        // Prevent instantiation; this class only holds the cached default.
    }

    static ToolResultGuardConfig loadDefault() {
        ToolResultGuardConfig cached = defaultConfig;
        if (cached != null) {
            return cached;
        }
        synchronized (ToolResultGuardConfigCache.class) {
            if (defaultConfig == null) {
                defaultConfig = ToolResultGuardConfig.resolveDefault();
            }
            return defaultConfig;
        }
    }
}

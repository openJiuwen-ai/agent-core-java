/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.descriptor;

import java.util.Map;
import java.util.Objects;

/**
 * Effective configuration handed to a plugin at enable time.
 *
 * @param pluginId the owning plugin
 * @param values   flattened configuration values
 */
public record PluginConfig(String pluginId, Map<String, Object> values) {

    public PluginConfig {
        Objects.requireNonNull(pluginId, "pluginId");
        values = values == null ? Map.of() : Map.copyOf(values);
    }

    /**
     * Typed lookup with a fallback.
     *
     * @param key          configuration key
     * @param type         expected value type
     * @param defaultValue value returned when the key is absent or of the wrong type
     * @param <T>          value type
     * @return the configured value or {@code defaultValue}
     */
    public <T> T get(String key, Class<T> type, T defaultValue) {
        Object raw = values.get(key);
        return type.isInstance(raw) ? type.cast(raw) : defaultValue;
    }

    /**
     * String lookup with a fallback.
     *
     * @param key          configuration key
     * @param defaultValue value returned when the key is absent
     * @return the configured string or {@code defaultValue}
     */
    public String getString(String key, String defaultValue) {
        return get(key, String.class, defaultValue);
    }

    /**
     * Boolean lookup with a fallback.
     *
     * @param key          configuration key
     * @param isDefaultValue value returned when the key is absent
     * @return the configured boolean or {@code isDefaultValue}
     */
    public boolean getBoolean(String key, boolean isDefaultValue) {
        return get(key, Boolean.class, isDefaultValue);
    }
}

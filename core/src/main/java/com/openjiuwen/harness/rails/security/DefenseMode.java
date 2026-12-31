/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

/**
 * Execution strength of one agent-guard defense.
 *
 * <p>The value is parsed from user configuration and is case sensitive:
 * only {@code off}, {@code observe} and {@code enforce} are recognized.
 * Any other type or spelling falls back to the caller supplied default, so an
 * unquoted YAML {@code off} (which parses as the boolean {@code false}) is
 * rejected instead of silently disabling a defense.</p>
 *
 * @since 0.1.19
 */
public enum DefenseMode {
    /**
     * Detect only: no blocking, no rewriting, no alert.
     */
    OFF("off"),

    /**
     * Detect and alert: no blocking, no rewriting.
     */
    OBSERVE("observe"),

    /**
     * Detect and act: block or rewrite.
     */
    ENFORCE("enforce");

    private final String value;

    DefenseMode(String value) {
        this.value = value;
    }

    /**
     * Returns the configuration spelling of this mode.
     *
     * @return {@code off}, {@code observe} or {@code enforce}
     * @since 0.1.19
     */
    public String value() {
        return value;
    }

    /**
     * Parses a configured mode value.
     *
     * @param value    raw configuration value, may be {@code null} or a non-string type
     * @param fallback mode returned when {@code value} is not a recognized string
     * @return parsed mode, or {@code fallback} when the value is not recognized
     * @since 0.1.19
     */
    public static DefenseMode parse(Object value, DefenseMode fallback) {
        if (value instanceof String text) {
            for (DefenseMode mode : values()) {
                if (mode.value.equals(text)) {
                    return mode;
                }
            }
        }
        return fallback;
    }

    /**
     * Returns whether this mode performs detection side effects.
     *
     * @return {@code true} for {@link #OBSERVE} and {@link #ENFORCE}
     * @since 0.1.19
     */
    public boolean isEnabled() {
        return this != OFF;
    }

    /**
     * Returns whether this mode blocks or rewrites.
     *
     * @return {@code true} only for {@link #ENFORCE}
     * @since 0.1.19
     */
    public boolean isEnforced() {
        return this == ENFORCE;
    }
}

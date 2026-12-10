/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

/**
 * Per-defense operating mode.
 *
 * <p>{@code OBSERVE} audits and lets the call continue. {@code ENFORCE} blocks or
 * rewrites. This is independent of the tool permission {@code ASK} decision, which
 * pauses for a person.</p>
 */
public enum DefenseMode {
    OFF,
    OBSERVE,
    ENFORCE;

    public boolean enabled() {
        return this != OFF;
    }

    public boolean enforced() {
        return this == ENFORCE;
    }

    /**
     * Parse a config token. Unknown values fall back to {@code fallback}.
     *
     * @param raw config value
     * @param fallback mode used when {@code raw} is missing or unknown
     * @return parsed mode
     */
    public static DefenseMode parse(Object raw, DefenseMode fallback) {
        if (raw instanceof DefenseMode mode) {
            return mode;
        }
        if (raw instanceof String text) {
            for (DefenseMode mode : values()) {
                if (mode.name().equalsIgnoreCase(text)) {
                    return mode;
                }
            }
        }
        return fallback == null ? OFF : fallback;
    }
}

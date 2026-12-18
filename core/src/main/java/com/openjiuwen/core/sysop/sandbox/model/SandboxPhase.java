/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * Lifecycle phase reported by the JiuwenBox sandbox service.
 *
 * @since 0.1.19
 */
public enum SandboxPhase {
    PROVISIONING("provisioning"),
    READY("ready"),
    STOPPED("stopped"),
    ERROR("error"),
    DELETING("deleting");

    private final String value;

    SandboxPhase(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    /**
     * Parses the server-provided phase name.
     *
     * @param raw phase text returned by the service
     * @return the matching phase
     * @throws IllegalArgumentException when the text is blank or unknown
     * @since 0.1.19
     */
    @JsonCreator
    public static SandboxPhase from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Sandbox phase is missing");
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Unknown sandbox phase: " + raw, exception);
        }
    }
}

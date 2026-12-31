/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;
import java.util.Objects;

/**
 * Detailed snapshot of a JiuwenBox sandbox.
 *
 * @since 0.1.19
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SandboxInfo(
        String id,
        SandboxPhase phase,
        String runtime,
        Long pid,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("started_at") String startedAt,
        @JsonProperty("last_active_at") String lastActiveAt,
        @JsonProperty("error_message") String errorMessage,
        Map<String, String> env,
        String stdout,
        String stderr,
        @JsonProperty("ip_address") String ipAddress) {

    public SandboxInfo {
        Objects.requireNonNull(phase, "phase");
        if (runtime == null || runtime.isBlank()) {
            runtime = "process";
        }
        if (env == null) {
            env = Map.of();
        }
    }

    /**
     * Whether the sandbox accepts commands.
     *
     * @return {@code true} when the phase is {@link SandboxPhase#READY}
     * @since 0.1.19
     */
    public boolean ready() {
        return phase == SandboxPhase.READY;
    }
}

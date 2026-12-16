/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sandbox gateway configuration.
 * <p>
 * Mirrors Python's {@code SandboxGatewayConfig} in
 * {@code openjiuwen/core/sys_operation/config.py}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SandboxGatewayConfig {

    @Builder.Default
    private SandboxIsolationConfig isolation = new SandboxIsolationConfig();

    @JsonProperty("launcher_config")
    private SandboxLauncherConfig launcherConfig;

    @Builder.Default
    @JsonProperty("timeout_seconds")
    private int timeoutSeconds = 30;

    @Builder.Default
    @JsonProperty("auth_headers")
    private Map<String, String> authHeaders = new LinkedHashMap<>();

    @Builder.Default
    @JsonProperty("auth_query_params")
    private Map<String, String> authQueryParams = new LinkedHashMap<>();

    /** Legacy compatibility: gateway base URL used by profiles/clients. */
    @Builder.Default
    @JsonProperty("gateway_url")
    private String gatewayUrl = "";

    /**
     * Bearer token handed to the jiuwenbox client at construction time. It mirrors Python's
     * {@code build_jiuwenbox_http_client(api_token=...)} argument: a blank value (the default)
     * means "not configured" and lets the client use {@code JIUWENBOX_API_TOKEN}, while a
     * non-blank value wins over the environment.
     */
    @Builder.Default
    @JsonProperty("api_token")
    private String apiToken = "";

    /** Legacy compatibility: free-form params (root_path, shell_allowlist, etc.). */
    @Builder.Default
    @JsonProperty("params")
    private Map<String, Object> params = new LinkedHashMap<>();

    @Override
    public String toString() {
        return "SandboxGatewayConfig(apiToken="
                + (apiToken == null || apiToken.isBlank() ? "<empty>" : "***")
                + ", launcherConfig=" + launcherConfig
                + ", timeoutSeconds=" + timeoutSeconds + ")";
    }
}

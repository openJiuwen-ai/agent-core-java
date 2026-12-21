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

    /** Legacy compatibility: free-form params (root_path, shell_allowlist, etc.). */
    @Builder.Default
    @JsonProperty("params")
    private Map<String, Object> params = new LinkedHashMap<>();

    @Override
    public String toString() {
        return "SandboxGatewayConfig("
                + "isolation=" + isolation
                + ", launcherConfig=" + launcherConfig
                + ", timeoutSeconds=" + timeoutSeconds
                + ", authHeaders=" + maskHeaderValues(authHeaders)
                + ", authQueryParams=" + maskHeaderValues(authQueryParams)
                + ", gatewayUrl='" + gatewayUrl + '\''
                + ", params=" + maskedParams()
                + ')';
    }

    private static String maskHeaderValues(Map<String, String> headers) {
        if (headers == null) {
            return "null";
        }
        Map<String, String> masked = new LinkedHashMap<>();
        headers.forEach((name, value) -> masked.put(name, "***"));
        return masked.toString();
    }

    private String maskedParams() {
        if (params == null) {
            return "null";
        }
        Map<String, Object> masked = new LinkedHashMap<>();
        params.forEach((name, value) -> {
            if ("_ojw_auth_headers".equalsIgnoreCase(name)) {
                masked.put(name, maskNestedHeaders(value));
            } else {
                masked.put(name, value);
            }
        });
        return masked.toString();
    }

    private static Object maskNestedHeaders(Object value) {
        if (!(value instanceof Map<?, ?> headers)) {
            return "***";
        }
        Map<Object, Object> masked = new LinkedHashMap<>();
        headers.forEach((name, headerValue) -> masked.put(name, "***"));
        return masked;
    }
}

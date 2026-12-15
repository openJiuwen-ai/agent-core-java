/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;

import java.io.IOException;
import java.util.Map;

/**
 * Policy management entry point for JiuwenBox.
 *
 * <p>Only maps connection parameters to {@code JiuwenBoxClient} and the
 * {@code /api/v1/policies} endpoints. It does not hold provider state and never
 * triggers sandbox creation.</p>
 *
 * @since 0.1.19
 */
public final class JiuwenBoxPolicyAdmin {

    private final SandboxGatewayConfig config;

    public JiuwenBoxPolicyAdmin(SandboxGatewayConfig config) {
        this.config = config;
    }

    public Map<String, Object> getDefaultPolicy() throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.getDefaultPolicy();
        }
    }

    public Map<String, Object> updateDefaultPolicy(SandboxPolicyUpdateRequest request)
            throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.updateDefaultPolicy(request);
        }
    }

    public Map<String, Object> getSandboxPolicy(String sandboxId)
            throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.getSandboxPolicy(sandboxId);
        }
    }

    public Map<String, Object> updateSandboxPolicy(
            String sandboxId, SandboxPolicyUpdateRequest request)
            throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.updateSandboxPolicy(sandboxId, request);
        }
    }

    private JiuwenBoxProviderSupport.JiuwenBoxClient newClient() {
        String baseUrl = resolveBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("jiuwenbox policy admin requires base_url");
        }
        return new JiuwenBoxProviderSupport.JiuwenBoxClient(
                baseUrl,
                JiuwenBoxProviderSupport.resolveProviderTimeoutSeconds(config),
                null,
                JiuwenBoxProviderSupport.blankToNull(config == null ? null : config.getApiToken()));
    }

    private String resolveBaseUrl() {
        if (config == null || config.getLauncherConfig() == null) {
            return null;
        }
        if (config.getLauncherConfig() instanceof PreDeployLauncherConfig preDeployLauncherConfig) {
            return preDeployLauncherConfig.getBaseUrl();
        }
        return null;
    }
}

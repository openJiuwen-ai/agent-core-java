/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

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

    /**
     * Creates the admin for the supplied gateway config.
     *
     * @param config gateway config carrying the endpoint and token
     * @since 0.1.19
     */
    public JiuwenBoxPolicyAdmin(SandboxGatewayConfig config) {
        this.config = config;
    }

    /**
     * Reads the default policy.
     *
     * @return the default policy document
     * @throws IOException when the request cannot be sent
     * @throws InterruptedException when the calling thread is interrupted
     * @since 0.1.19
     */
    public Map<String, Object> getDefaultPolicy() throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.getDefaultPolicy();
        }
    }

    /**
     * Updates the default policy.
     *
     * @param request policy document plus batch switches
     * @return the server response
     * @throws IOException when the request cannot be sent
     * @throws InterruptedException when the calling thread is interrupted
     * @since 0.1.19
     */
    public Map<String, Object> updateDefaultPolicy(SandboxPolicyUpdateRequest request)
            throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.updateDefaultPolicy(request);
        }
    }

    /**
     * Reads the policy of one sandbox.
     *
     * @param sandboxId physical sandbox ID
     * @return the sandbox policy document
     * @throws IOException when the request cannot be sent
     * @throws InterruptedException when the calling thread is interrupted
     * @since 0.1.19
     */
    public Map<String, Object> getSandboxPolicy(String sandboxId)
            throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.getSandboxPolicy(sandboxId);
        }
    }

    /**
     * Updates the policy of one sandbox.
     *
     * @param sandboxId physical sandbox ID
     * @param request policy document plus merge mode
     * @return the server response
     * @throws IOException when the request cannot be sent
     * @throws InterruptedException when the calling thread is interrupted
     * @since 0.1.19
     */
    public Map<String, Object> updateSandboxPolicy(
            String sandboxId, SandboxPolicyUpdateRequest request)
            throws IOException, InterruptedException {
        try (JiuwenBoxProviderSupport.JiuwenBoxClient client = newClient()) {
            return client.updateSandboxPolicy(sandboxId, request);
        }
    }

    private JiuwenBoxProviderSupport.JiuwenBoxClient newClient() {
        String baseUrl = resolveBaseUrl().filter(url -> !url.isBlank())
                .orElseThrow(() -> new IllegalArgumentException(
                        "jiuwenbox policy admin requires base_url"));
        return new JiuwenBoxProviderSupport.JiuwenBoxClient(
                baseUrl,
                JiuwenBoxProviderSupport.resolveProviderTimeoutSeconds(config),
                null,
                JiuwenBoxProviderSupport.resolveAuthHeaders(config));
    }

    private Optional<String> resolveBaseUrl() {
        if (config == null || config.getLauncherConfig() == null) {
            return Optional.empty();
        }
        if (config.getLauncherConfig() instanceof PreDeployLauncherConfig preDeployLauncherConfig) {
            return Optional.ofNullable(preDeployLauncherConfig.getBaseUrl());
        }
        return Optional.empty();
    }
}

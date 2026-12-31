/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox;

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxPolicyAdmin;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Policy management facade.
 *
 * <p>This is not a provider and does not participate in the
 * {@code (sandboxType, opType)} routing. It only exposes the control-plane policy
 * API so the data-plane operations stay free of policy concerns.</p>
 *
 * @since 0.1.19
 */
public final class SandboxPolicyService {
    private final JiuwenBoxPolicyAdmin admin;

    /**
     * Creates the facade for the supplied gateway config.
     *
     * @param config gateway config carrying the endpoint and token
     * @since 0.1.19
     */
    public SandboxPolicyService(SandboxGatewayConfig config) {
        this.admin = new JiuwenBoxPolicyAdmin(config);
    }

    /**
     * Reads the default policy.
     *
     * @return a future completed with the default policy document
     * @since 0.1.19
     */
    public CompletableFuture<Map<String, Object>> getDefaultPolicy() {
        return run(admin::getDefaultPolicy);
    }

    /**
     * Updates the default policy.
     *
     * @param policy policy fragment sent to the server
     * @param policyMode {@code override} or {@code append}
     * @param isUpdateDefault whether the default policy is replaced
     * @param isUpdateExisting whether existing sandboxes are updated
     * @return a future completed with the server response
     * @since 0.1.19
     */
    public CompletableFuture<Map<String, Object>> updateDefaultPolicy(
            Map<String, Object> policy,
            String policyMode,
            boolean isUpdateDefault,
            boolean isUpdateExisting) {
        return run(() -> admin.updateDefaultPolicy(
                SandboxPolicyUpdateRequest.batch(
                        policy,
                        policyMode == null ? "override" : policyMode,
                        isUpdateDefault,
                        isUpdateExisting)));
    }

    /**
     * Reads the policy of one sandbox.
     *
     * @param sandboxId physical sandbox ID
     * @return a future completed with the sandbox policy document
     * @since 0.1.19
     */
    public CompletableFuture<Map<String, Object>> getSandboxPolicy(String sandboxId) {
        return run(() -> admin.getSandboxPolicy(sandboxId));
    }

    /**
     * Updates the policy of one sandbox.
     *
     * @param sandboxId physical sandbox ID
     * @param policy policy fragment sent to the server
     * @param policyMode {@code override} or {@code append}
     * @return a future completed with the server response
     * @since 0.1.19
     */
    public CompletableFuture<Map<String, Object>> updateSandboxPolicy(
            String sandboxId, Map<String, Object> policy, String policyMode) {
        return run(() -> admin.updateSandboxPolicy(
                sandboxId,
                SandboxPolicyUpdateRequest.sandbox(
                        policy, policyMode == null ? "override" : policyMode)));
    }

    private static CompletableFuture<Map<String, Object>> run(PolicyCall call) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return call.call();
            } catch (IOException | InterruptedException exception) {
                throw new CompletionException(exception);
            }
        });
    }

    /**
     * One control-plane policy call that may fail with transport-level exceptions.
     *
     * @since 0.1.19
     */
    @FunctionalInterface
    private interface PolicyCall {
        /**
         * Executes the policy call.
         *
         * @return the server response
         * @throws IOException when the request cannot be sent
         * @throws InterruptedException when the calling thread is interrupted
         */
        Map<String, Object> call() throws IOException, InterruptedException;
    }
}

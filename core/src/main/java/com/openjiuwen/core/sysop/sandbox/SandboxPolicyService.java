/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox;

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.model.SandboxPolicyUpdateRequest;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxPolicyAdmin;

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

    public SandboxPolicyService(SandboxGatewayConfig config) {
        this.admin = new JiuwenBoxPolicyAdmin(config);
    }

    public CompletableFuture<Map<String, Object>> getDefaultPolicy() {
        return run(admin::getDefaultPolicy);
    }

    public CompletableFuture<Map<String, Object>> updateDefaultPolicy(
            Map<String, Object> policy,
            String policyMode,
            boolean updateDefault,
            boolean updateExisting) {
        return run(() -> admin.updateDefaultPolicy(
                SandboxPolicyUpdateRequest.batch(
                        policy,
                        policyMode == null ? "override" : policyMode,
                        updateDefault,
                        updateExisting)));
    }

    public CompletableFuture<Map<String, Object>> getSandboxPolicy(String sandboxId) {
        return run(() -> admin.getSandboxPolicy(sandboxId));
    }

    public CompletableFuture<Map<String, Object>> updateSandboxPolicy(
            String sandboxId, Map<String, Object> policy, String policyMode) {
        return run(() -> admin.updateSandboxPolicy(
                sandboxId,
                SandboxPolicyUpdateRequest.sandbox(
                        policy, policyMode == null ? "override" : policyMode)));
    }

    /**
     * Updates a sandbox policy after validating it against the reported runtime.
     *
     * @param sandboxId physical sandbox ID
     * @param policy policy document
     * @param policyMode {@code override} or {@code append}
     * @param runtime runtime reported by {@code SandboxInfo.runtime()}
     * @return a future completed with the server response
     * @since 0.1.19
     */
    public CompletableFuture<Map<String, Object>> updateSandboxPolicy(
            String sandboxId, Map<String, Object> policy, String policyMode, String runtime) {
        return run(() -> {
            precheckPolicyUpdate(runtime, policy);
            return admin.updateSandboxPolicy(
                    sandboxId,
                    SandboxPolicyUpdateRequest.sandbox(
                            policy, policyMode == null ? "override" : policyMode));
        });
    }

    private static void precheckPolicyUpdate(String runtime, Map<String, Object> policy) {
        if (policy == null || policy.isEmpty() || runtime == null || runtime.isBlank()) {
            return;
        }
        boolean hasProcessNetwork = policy.get("network") instanceof Map<?, ?>;
        boolean hasConchNetwork = policy.get("conch") instanceof Map<?, ?> conch
                && conch.get("network") instanceof Map<?, ?>;
        if ("conch".equalsIgnoreCase(runtime)) {
            if (hasProcessNetwork) {
                throw new IllegalArgumentException(
                        "conch sandbox requires policy.conch.network, not policy.network");
            }
            if (!hasConchNetwork) {
                throw new IllegalArgumentException(
                        "conch sandbox requires policy.conch.network");
            }
        } else if ("process".equalsIgnoreCase(runtime)) {
            if (hasConchNetwork) {
                throw new IllegalArgumentException(
                        "process sandbox requires policy.network, not policy.conch.network");
            }
            if (!hasProcessNetwork) {
                throw new IllegalArgumentException(
                        "process sandbox requires policy.network");
            }
        }
    }

    private static <T> CompletableFuture<T> run(CheckedSupplier<T> supplier) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return supplier.get();
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        });
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {
        T get() throws Exception;
    }
}

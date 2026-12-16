/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * Policy update payload for the JiuwenBox policy endpoints.
 *
 * @since 0.1.19
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SandboxPolicyUpdateRequest(
        Map<String, Object> policy,
        @JsonProperty("policy_mode") String policyMode,
        @JsonProperty("update_default_policy") Boolean isUpdateDefaultPolicy,
        @JsonProperty("update_existing_sandboxes") Boolean isUpdateExistingSandboxes) {

    /**
     * Builds a single-sandbox policy update.
     *
     * @param policy policy fragment sent to the server
     * @param policyMode {@code override} or {@code append}
     * @return the request without batch switches
     * @since 0.1.19
     */
    public static SandboxPolicyUpdateRequest sandbox(
            Map<String, Object> policy, String policyMode) {
        return new SandboxPolicyUpdateRequest(policy, policyMode, null, null);
    }

    /**
     * Builds a batch policy update.
     *
     * @param policy policy fragment sent to the server
     * @param policyMode {@code override} or {@code append}
     * @param isUpdateDefault whether the default policy is replaced
     * @param isUpdateExisting whether existing sandboxes are updated
     * @return the request with batch switches
     * @since 0.1.19
     */
    public static SandboxPolicyUpdateRequest batch(
            Map<String, Object> policy,
            String policyMode,
            boolean isUpdateDefault,
            boolean isUpdateExisting) {
        return new SandboxPolicyUpdateRequest(
                policy, policyMode, isUpdateDefault, isUpdateExisting);
    }
}

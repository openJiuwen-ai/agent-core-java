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
        @JsonProperty("update_default_policy") Boolean updateDefaultPolicy,
        @JsonProperty("update_existing_sandboxes") Boolean updateExistingSandboxes) {

    public static SandboxPolicyUpdateRequest sandbox(
            Map<String, Object> policy, String policyMode) {
        return new SandboxPolicyUpdateRequest(policy, policyMode, null, null);
    }

    public static SandboxPolicyUpdateRequest batch(
            Map<String, Object> policy,
            String policyMode,
            boolean updateDefault,
            boolean updateExisting) {
        return new SandboxPolicyUpdateRequest(
                policy, policyMode, updateDefault, updateExisting);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import com.openjiuwen.harness.superagent.trigger.TrustLevel;

import java.util.Set;

/**
 * Capability profile derived from a trust level.
 *
 * <p>Capabilities only ever shrink. An untrusted trigger yields a read-only
 * profile with no egress and no credential access.</p>
 *
 * @param canRead whether read-only tools are allowed
 * @param canWrite whether mutating tools are allowed
 * @param canEgress whether outbound network access is allowed
 * @param canUseCredentials whether credential handles may be resolved
 * @param networkAllow outbound destinations; empty means none
 * @since 0.1.17
 */
public record CapabilityProfile(
        boolean canRead,
        boolean canWrite,
        boolean canEgress,
        boolean canUseCredentials,
        Set<String> networkAllow) {

    public CapabilityProfile {
        networkAllow = networkAllow == null ? Set.of() : Set.copyOf(networkAllow);
    }

    /**
     * Read-only, no egress, no credentials.
     *
     * @return the read-only capability profile
     */
    public static CapabilityProfile readOnly() {
        return new CapabilityProfile(true, false, false, false, Set.of());
    }

    /**
     * Full capability for the owner.
     *
     * @return the full capability profile for the owner
     */
    public static CapabilityProfile owner() {
        return new CapabilityProfile(true, true, true, true, Set.of("*"));
    }

    /**
     * Internal capability: local writes, no egress and no credentials.
     *
     * @return the internal capability profile
     */
    public static CapabilityProfile internal() {
        return new CapabilityProfile(true, true, false, false, Set.of());
    }

    /**
     * Derive the profile for a trust level.
     *
     * @param trust trigger trust level
     * @return capability profile
     */
    public static CapabilityProfile forTrust(TrustLevel trust) {
        if (trust == null) {
            return readOnly();
        }
        return switch (trust) {
            case TRUSTED_OWNER -> owner();
            case TRUSTED_INTERNAL -> internal();
            case UNTRUSTED_EXTERNAL -> readOnly();
        };
    }
}

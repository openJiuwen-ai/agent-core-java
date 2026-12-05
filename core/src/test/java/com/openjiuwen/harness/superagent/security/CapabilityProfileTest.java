/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import com.openjiuwen.harness.superagent.trigger.TrustLevel;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CapabilityProfileTest {

    @Test
    void ownerProfileGrantsEveryCapability() {
        CapabilityProfile owner = CapabilityProfile.owner();

        assertThat(owner.canRead()).isTrue();
        assertThat(owner.canWrite()).isTrue();
        assertThat(owner.canEgress()).isTrue();
        assertThat(owner.canUseCredentials()).isTrue();
        assertThat(owner.networkAllow()).containsExactly("*");
    }

    @Test
    void internalProfileWritesLocallyWithoutEgressOrCredentials() {
        CapabilityProfile internal = CapabilityProfile.internal();

        assertThat(internal.canRead()).isTrue();
        assertThat(internal.canWrite()).isTrue();
        assertThat(internal.canEgress()).isFalse();
        assertThat(internal.canUseCredentials()).isFalse();
        assertThat(internal.networkAllow()).isEmpty();
    }

    @Test
    void readOnlyProfileDeniesMutationEgressAndCredentials() {
        CapabilityProfile readOnly = CapabilityProfile.readOnly();

        assertThat(readOnly.canRead()).isTrue();
        assertThat(readOnly.canWrite()).isFalse();
        assertThat(readOnly.canEgress()).isFalse();
        assertThat(readOnly.canUseCredentials()).isFalse();
        assertThat(readOnly.networkAllow()).isEmpty();
    }

    @Test
    void forTrustMapsEveryLevelToItsProfile() {
        assertThat(CapabilityProfile.forTrust(TrustLevel.TRUSTED_OWNER))
                .isEqualTo(CapabilityProfile.owner());
        assertThat(CapabilityProfile.forTrust(TrustLevel.TRUSTED_INTERNAL))
                .isEqualTo(CapabilityProfile.internal());
        assertThat(CapabilityProfile.forTrust(TrustLevel.UNTRUSTED_EXTERNAL))
                .isEqualTo(CapabilityProfile.readOnly());
    }

    @Test
    void missingTrustFallsBackToReadOnly() {
        assertThat(CapabilityProfile.forTrust(null)).isEqualTo(CapabilityProfile.readOnly());
    }

    @Test
    void untrustedProfileNeverAllowsEgressOrCredentialUse() {
        CapabilityProfile untrusted =
                CapabilityProfile.forTrust(TrustLevel.UNTRUSTED_EXTERNAL);

        assertThat(untrusted.canEgress()).isFalse();
        assertThat(untrusted.canUseCredentials()).isFalse();
        assertThat(untrusted.canWrite()).isFalse();
        assertThat(untrusted.networkAllow()).isEmpty();
    }

    @Test
    void networkAllowIsImmutableCopy() {
        Set<String> network = new HashSet<>(Set.of("api.example.com"));
        CapabilityProfile profile = new CapabilityProfile(true, false, true, false, network);

        network.add("evil.example.com");

        assertThat(profile.networkAllow()).containsExactly("api.example.com");
        assertThatThrownBy(() -> profile.networkAllow().add("other.example.com"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void missingNetworkAllowDefaultsToEmpty() {
        CapabilityProfile profile = new CapabilityProfile(true, false, false, false, null);

        assertThat(profile.networkAllow()).isEmpty();
    }
}

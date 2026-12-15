/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import com.openjiuwen.harness.superagent.trigger.TrustLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class TaintTest {

    @Test
    void missingLevelDefaultsToUntrusted() {
        assertThat(new Taint(null).level()).isEqualTo(TrustLevel.UNTRUSTED_EXTERNAL);
    }

    @Test
    void factoriesCarryTheirLevel() {
        assertThat(Taint.of(TrustLevel.TRUSTED_OWNER).level())
                .isEqualTo(TrustLevel.TRUSTED_OWNER);
        assertThat(Taint.untrusted().level()).isEqualTo(TrustLevel.UNTRUSTED_EXTERNAL);
    }

    @Test
    void combineKeepsTheWorseLevel() {
        Taint owner = Taint.of(TrustLevel.TRUSTED_OWNER);

        assertThat(owner.combine(TrustLevel.UNTRUSTED_EXTERNAL).level())
                .isEqualTo(TrustLevel.UNTRUSTED_EXTERNAL);
        assertThat(Taint.of(TrustLevel.TRUSTED_INTERNAL).combine(TrustLevel.TRUSTED_OWNER).level())
                .isEqualTo(TrustLevel.TRUSTED_INTERNAL);
        assertThat(Taint.untrusted().combine(TrustLevel.TRUSTED_OWNER).level())
                .isEqualTo(TrustLevel.UNTRUSTED_EXTERNAL);
    }

    @Test
    void combineWithMissingLevelKeepsCurrentTaint() {
        Taint taint = Taint.of(TrustLevel.TRUSTED_INTERNAL);

        assertThat(taint.combine(null)).isSameAs(taint);
    }

    @Test
    void combiningNeverUpgradesTrust() {
        Taint taint = Taint.untrusted().combine(TrustLevel.TRUSTED_OWNER);

        assertThat(taint.allowsWrite()).isFalse();
        assertThat(taint.allowsCredentials()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(TrustLevel.class)
    void allowsWriteCoversOwnerAndInternalOnly(TrustLevel level) {
        boolean expected = level == TrustLevel.TRUSTED_OWNER
                || level == TrustLevel.TRUSTED_INTERNAL;

        assertThat(Taint.of(level).allowsWrite()).isEqualTo(expected);
    }

    @ParameterizedTest
    @EnumSource(TrustLevel.class)
    void allowsCredentialsRequiresOwner(TrustLevel level) {
        assertThat(Taint.of(level).allowsCredentials())
                .isEqualTo(level == TrustLevel.TRUSTED_OWNER);
    }
}

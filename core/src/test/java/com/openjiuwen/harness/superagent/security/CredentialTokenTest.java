/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CredentialTokenTest {

    private static final Instant ISSUED_AT = Instant.parse("2026-11-20T09:00:00Z");
    private static final Instant EXPIRES_AT = ISSUED_AT.plus(Duration.ofMinutes(5));

    @Test
    void validTokenExposesFieldsAndHandle() {
        CredentialToken token = token("cred-1", ISSUED_AT, EXPIRES_AT);

        assertThat(token.credId()).isEqualTo("cred-1");
        assertThat(token.scope()).isEqualTo("repo-a");
        assertThat(token.audience()).isEqualTo("worker-1");
        assertThat(token.nonce()).isEqualTo("nonce-1");
        assertThat(token.issuedAt()).isEqualTo(ISSUED_AT);
        assertThat(token.expiresAt()).isEqualTo(EXPIRES_AT);
    }

    @Test
    void handleUsesCredentialScheme() {
        assertThat(token("db-prod", ISSUED_AT, EXPIRES_AT).handle())
                .isEqualTo("cred://db-prod");
    }

    @Test
    void tokenRejectsBlankIdentifiers() {
        assertThatThrownBy(() -> token(" ", ISSUED_AT, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("credId");
        assertThatThrownBy(() -> new CredentialToken("cred-1", "", "worker-1", "n",
                ISSUED_AT, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scope");
        assertThatThrownBy(() -> new CredentialToken("cred-1", "repo-a", "  ", "n",
                ISSUED_AT, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("audience");
    }

    @Test
    void tokenRequiresExpiryAfterIssue() {
        assertThatThrownBy(() -> token("cred-1", ISSUED_AT, ISSUED_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expiresAt");
        assertThatThrownBy(() -> token("cred-1", ISSUED_AT, ISSUED_AT.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expiresAt");
        assertThatThrownBy(() -> new CredentialToken("cred-1", "repo-a", "worker-1", "n",
                null, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expiresAt");
        assertThatThrownBy(() -> new CredentialToken("cred-1", "repo-a", "worker-1", "n",
                ISSUED_AT, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expiresAt");
    }

    @Test
    void validityEndsBeforeExpiryInstant() {
        CredentialToken token = token("cred-1", ISSUED_AT, EXPIRES_AT);

        assertThat(token.isValidAt(ISSUED_AT)).isTrue();
        assertThat(token.isValidAt(EXPIRES_AT.minusMillis(1))).isTrue();
        assertThat(token.isValidAt(EXPIRES_AT)).isFalse();
        assertThat(token.isValidAt(EXPIRES_AT.plusSeconds(1))).isFalse();
    }

    private static CredentialToken token(String credId, Instant issuedAt, Instant expiresAt) {
        return new CredentialToken(credId, "repo-a", "worker-1", "nonce-1", issuedAt, expiresAt);
    }
}

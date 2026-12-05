/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CredentialBrokerTest {

    private static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");
    private static final Duration MAX_TTL = Duration.ofMinutes(2);

    private MutableClock clock;
    private CredentialBroker.SecretResolver resolver;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(NOW);
        resolver = mock(CredentialBroker.SecretResolver.class);
    }

    @Test
    void issueUsesBrokerMaximumForMissingOrNonPositiveTtl() {
        CredentialBroker broker = broker(resolver);

        CredentialToken missing = broker.issue("cred-1", "repo", "worker", null);
        CredentialToken zero = broker.issue("cred-1", "repo", "worker", Duration.ZERO);
        CredentialToken negative =
                broker.issue("cred-1", "repo", "worker", Duration.ofSeconds(-5));

        assertThat(missing.issuedAt()).isEqualTo(NOW);
        assertThat(missing.expiresAt()).isEqualTo(NOW.plus(MAX_TTL));
        assertThat(zero.expiresAt()).isEqualTo(NOW.plus(MAX_TTL));
        assertThat(negative.expiresAt()).isEqualTo(NOW.plus(MAX_TTL));
    }

    @Test
    void issueCapsRequestedTtlAtBrokerMaximum() {
        CredentialBroker broker = broker(resolver);

        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(10));

        assertThat(token.expiresAt()).isEqualTo(NOW.plus(MAX_TTL));
    }

    @Test
    void issueKeepsShorterRequestedTtl() {
        CredentialBroker broker = broker(resolver);

        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofSeconds(30));

        assertThat(token.expiresAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void issueAssignsUniqueNoncesAndCountsActiveTokens() {
        CredentialBroker broker = broker(resolver);

        CredentialToken first = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(1));
        CredentialToken second = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(1));

        assertThat(first.nonce()).isNotBlank().isNotEqualTo(second.nonce());
        assertThat(broker.activeTokens()).isEqualTo(2);
    }

    @Test
    void resolveDelegatesToResolverAndConsumesToken() {
        when(resolver.resolve("cred-1", "repo", "worker")).thenReturn("s3cret".toCharArray());
        CredentialBroker broker = broker(resolver);
        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(1));

        assertThat(broker.resolve(token)).containsExactly('s', '3', 'c', 'r', 'e', 't');
        verify(resolver).resolve("cred-1", "repo", "worker");
        assertThatThrownBy(() -> broker.resolve(token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("CREDENTIAL_TOKEN_UNKNOWN");
    }

    @Test
    void expiredTokenIsRejected() {
        CredentialBroker broker = broker(resolver);
        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(1));

        clock.advance(Duration.ofMinutes(1));

        assertThatThrownBy(() -> broker.resolve(token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("CREDENTIAL_TOKEN_EXPIRED");
        assertThat(broker.activeTokens()).isZero();
    }

    @Test
    void revokedCredentialCannotBeResolved() {
        CredentialBroker broker = broker(resolver);
        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(1));

        broker.revoke("cred-1");

        assertThat(broker.activeTokens()).isZero();
        assertThatThrownBy(() -> broker.resolve(token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("CREDENTIAL_REVOKED");
    }

    @Test
    void forgedTokenIsRejected() {
        CredentialBroker broker = broker(resolver);
        CredentialToken forged = new CredentialToken("cred-1", "repo", "worker", "forged-nonce",
                NOW, NOW.plus(Duration.ofMinutes(1)));

        assertThatThrownBy(() -> broker.resolve(forged))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("CREDENTIAL_TOKEN_UNKNOWN");
    }

    @Test
    void resolutionWithoutBoundResolverFailsStably() {
        CredentialBroker broker = broker(null);
        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofMinutes(1));

        assertThatThrownBy(() -> broker.resolve(token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("CREDENTIAL_RESOLVER_NOT_CONFIGURED");
    }

    @Test
    void activeTokensDropsExpiredEntries() {
        CredentialBroker broker = broker(resolver);
        broker.issue("cred-1", "repo", "worker", Duration.ofSeconds(30));
        broker.issue("cred-2", "repo", "worker", Duration.ofMinutes(1));

        assertThat(broker.activeTokens()).isEqualTo(2);

        clock.advance(Duration.ofMinutes(1));

        assertThat(broker.activeTokens()).isEqualTo(1);
    }

    @Test
    void nullTokenIsRejected() {
        CredentialBroker broker = broker(resolver);

        assertThatThrownBy(() -> broker.resolve(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("token");
    }

    @Test
    void defaultBrokerCapsTtlAtFiveMinutes() {
        CredentialBroker broker = new CredentialBroker();

        CredentialToken token = broker.issue("cred-1", "repo", "worker", Duration.ofHours(1));

        assertThat(Duration.between(token.issuedAt(), token.expiresAt()))
                .isEqualTo(CredentialBroker.DEFAULT_MAX_TTL);
    }

    private CredentialBroker broker(CredentialBroker.SecretResolver secretResolver) {
        return new CredentialBroker(secretResolver, MAX_TTL, clock);
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

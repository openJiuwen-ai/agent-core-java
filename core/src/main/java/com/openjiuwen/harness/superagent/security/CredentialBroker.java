/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Issues and resolves leased credential tokens.
 *
 * <p>The broker never stores plaintext. Resolution is delegated to a host
 * resolver that lives on the execution side; without one, resolution fails with
 * a stable error instead of returning an empty secret.</p>
 *
 * @since 0.1.17
 */
public final class CredentialBroker {
    /** Default maximum token lifetime. */
    public static final Duration DEFAULT_MAX_TTL = Duration.ofMinutes(5);

    private final SecretResolver resolver;
    private final Duration maxTtl;
    private final Clock clock;
    private final Map<String, CredentialToken> issued = new ConcurrentHashMap<>();
    private final Map<String, Boolean> revoked = new ConcurrentHashMap<>();

    public CredentialBroker() {
        this(null, DEFAULT_MAX_TTL, Clock.systemUTC());
    }

    public CredentialBroker(SecretResolver resolver, Duration maxTtl, Clock clock) {
        this.resolver = resolver;
        this.maxTtl = maxTtl == null ? DEFAULT_MAX_TTL : maxTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Issue a short-lived token.
     *
     * @param credId credential identifier
     * @param scope allowed target
     * @param audience allowed consumer
     * @param ttl requested lifetime; capped at the broker maximum
     * @return token
     */
    public CredentialToken issue(String credId, String scope, String audience, Duration ttl) {
        Duration effective = ttl == null || ttl.isNegative() || ttl.isZero()
                ? maxTtl : (ttl.compareTo(maxTtl) > 0 ? maxTtl : ttl);
        Instant now = clock.instant();
        CredentialToken token = new CredentialToken(credId, scope, audience,
                UUID.randomUUID().toString(), now, now.plus(effective));
        issued.put(token.nonce(), token);
        return token;
    }

    /**
     * Resolve a token to a secret on the execution side.
     *
     * @param token issued token
     * @return secret characters; the caller must clear the array after use
     * @throws IllegalStateException when the token is invalid, revoked, or no resolver is bound
     */
    public char[] resolve(CredentialToken token) {
        Objects.requireNonNull(token, "token must not be null");
        if (!token.isValidAt(clock.instant())) {
            throw new IllegalStateException("CREDENTIAL_TOKEN_EXPIRED");
        }
        if (revoked.containsKey(token.credId())) {
            throw new IllegalStateException("CREDENTIAL_REVOKED");
        }
        CredentialToken known = issued.get(token.nonce());
        if (known == null) {
            throw new IllegalStateException("CREDENTIAL_TOKEN_UNKNOWN");
        }
        if (resolver == null) {
            throw new IllegalStateException("CREDENTIAL_RESOLVER_NOT_CONFIGURED");
        }
        // Single-use: consume the nonce before returning the secret.
        issued.remove(token.nonce());
        return resolver.resolve(known.credId(), known.scope(), known.audience());
    }

    /**
     * Revoke every token of one credential.
     *
     * @param credId credential identifier whose tokens are revoked
     */
    public void revoke(String credId) {
        if (credId != null) {
            revoked.put(credId, Boolean.TRUE);
            issued.values().removeIf(token -> token.credId().equals(credId));
        }
    }

    /**
     * Number of tokens still valid; intended for diagnostics.
     *
     * @return number of issued tokens not yet expired
     */
    public int activeTokens() {
        Instant now = clock.instant();
        int count = 0;
        for (CredentialToken token : issued.values()) {
            if (token.isValidAt(now)) {
                count++;
            }
        }
        return count;
    }

    /** Host-side resolver; returns the secret for one resolved handle. */
    public interface SecretResolver {
        /**
         * Resolve a credential handle to its secret characters.
         *
         * @param credId credential identifier
         * @param scope allowed target
         * @param audience allowed consumer
         * @return secret characters; the caller must clear the array after use
         */
        char[] resolve(String credId, String scope, String audience);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import java.time.Instant;

/**
 * Leased credential token.
 *
 * <p>The token names the credential but never carries the secret. Resolution
 * happens on the execution side, bound to one scope and one audience.</p>
 *
 * @param credId credential identifier behind {@code cred://credId}
 * @param scope allowed target, e.g. a repository or host
 * @param audience allowed consumer, e.g. a process or task
 * @param nonce single-use nonce
 * @param issuedAt issue time
 * @param expiresAt expiry time
 * @since 0.1.17
 */
public record CredentialToken(String credId, String scope, String audience, String nonce,
        Instant issuedAt, Instant expiresAt) {

    public CredentialToken {
        if (credId == null || credId.isBlank()) {
            throw new IllegalArgumentException("credId must not be blank");
        }
        if (scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("scope must not be blank");
        }
        if (audience == null || audience.isBlank()) {
            throw new IllegalArgumentException("audience must not be blank");
        }
        if (expiresAt == null || issuedAt == null || !expiresAt.isAfter(issuedAt)) {
            throw new IllegalArgumentException("expiresAt must be after issuedAt");
        }
    }

    /**
     * True when the token is usable at {@code now}.
     *
     * @param now instant to test the token against
     * @return {@code true} when {@code now} is before the expiry time
     */
    public boolean isValidAt(Instant now) {
        return now.isBefore(expiresAt);
    }

    /**
     * Handle form shown to the model.
     *
     * @return handle in the {@code cred://credId} form
     */
    public String handle() {
        return "cred://" + credId;
    }
}

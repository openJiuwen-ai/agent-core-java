/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Objects;

/**
 * Address of a scoped state or durable store entry.
 *
 * <p>This single record serves both {@code state.*} and {@code store.*} events because the routing
 * predicate is identical: a package id plus a key. {@code ref} and {@code scope} disambiguate nested
 * references and session scoping.</p>
 *
 * @param packageId owning package id
 * @param ref       optional reference path used by nested state containers
 * @param key       the entry key
 * @param scope     scope discriminator, for example {@code session} or {@code global}
 * @param sessionId session id when {@code scope} is session-bound, otherwise {@code null}
 */
public record StateAddress(
        String packageId,
        String ref,
        String key,
        String scope,
        String sessionId) {

    public StateAddress {
        Objects.requireNonNull(packageId, "packageId");
        Objects.requireNonNull(key, "key");
    }

    /**
     * Creates a global-scope address.
     *
     * @param packageId owning package id
     * @param key       the entry key
     */
    public StateAddress(String packageId, String key) {
        this(packageId, null, key, "global", null);
    }
}

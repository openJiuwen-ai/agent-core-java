/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.patterns;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.dto.StateAddress;

/**
 * Routes {@code state.*} and {@code store.*} events by package id and key.
 *
 * <p>A {@code null} field acts as a wildcard, so {@code new StateKeyPattern("com.example", null)}
 * scopes a handler to one package's entire key space.</p>
 *
 * @param packageId the owning package id to match, or {@code null} for any package
 * @param key       the state or store key to match, or {@code null} for any key
 */
public record StateKeyPattern(String packageId, String key) implements MatchPattern {

    @Override
    public boolean matches(Event<?, ?> event) {
        if (!(event.input() instanceof StateAddress address)) {
            return false;
        }
        boolean isPackageOk = packageId == null || packageId.equals(address.packageId());
        boolean isKeyOk = key == null || key.equals(address.key());
        return isPackageOk && isKeyOk;
    }
}

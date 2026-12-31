/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

import java.util.List;

/**
 * Trust tiers a plugin can be assigned.
 *
 * <p>The tier decides two things: which class loader policy applies, and what the plugin is allowed to
 * do at runtime. Tiers are declared in the descriptor, but the platform may downgrade — never upgrade —
 * a declared tier based on signature verification.</p>
 *
 * @since 2026-12-17
 */
public enum TrustLevel {
    /**
     * Platform code, shipped with the host.
     *
     * <p>Full permissions, parent-first class loading with no isolation. Reserved for code the platform
     * itself built and signed.</p>
     */
    PLATFORM("PLATFORM", true),

    /**
     * Vetted partner code, signature required.
     *
     * <p>Restricted permissions, whitelist-based parent-first loading. The plugin may ship its own
     * libraries but cannot shadow platform contracts.</p>
     */
    PARTNER("PARTNER", true),

    /**
     * Third-party code, no vetting.
     *
     * <p>Minimal permissions, child-first isolation so it cannot interfere with the platform or other
     * plugins. This is also the fallback for a descriptor that does not declare a tier.</p>
     */
    UNTRUSTED("UNTRUSTED", false);

    private final String label;
    private final boolean isSignatureRequired;

    TrustLevel(String label, boolean isSignatureRequired) {
        this.label = label;
        this.isSignatureRequired = isSignatureRequired;
    }

    /**
     * The token used in descriptors.
     *
     * @return the descriptor token
     */
    public String label() {
        return label;
    }

    /**
     * Whether an artifact must carry a valid signature to be installed at this tier.
     *
     * @return {@code true} for the vetted tiers
     */
    public boolean requiresSignature() {
        return isSignatureRequired;
    }

    /**
     * Whether this tier may access platform-internal services.
     *
     * @return {@code true} only for {@link #PLATFORM}
     */
    public boolean canAccessInternals() {
        return this == PLATFORM;
    }

    /**
     * Whether a plugin at this tier may load classes child-first.
     *
     * @return {@code true} for {@link #UNTRUSTED}, which is isolated by default
     */
    public boolean usesChildFirstIsolation() {
        return this == UNTRUSTED;
    }

    /**
     * Resolves a descriptor token.
     *
     * @param token the declared value
     * @return the matching tier, or {@link #UNTRUSTED} when unknown or {@code null}
     */
    public static TrustLevel from(String token) {
        if (token == null) {
            return UNTRUSTED;
        }
        for (TrustLevel level : values()) {
            if (level.label.equalsIgnoreCase(token.trim())) {
                return level;
            }
        }
        // Fail closed: an unrecognised tier must not be treated as trusted.
        return UNTRUSTED;
    }

    /**
     * Picks the weaker of two tiers.
     *
     * <p>Used when signature verification downgrades a declaration. Ordering follows declaration
     * order, so {@code min(PLATFORM, PARTNER)} is {@code PARTNER}.</p>
     *
     * @param left  one tier
     * @param right another tier
     * @return the less privileged tier
     */
    public static TrustLevel weaker(TrustLevel left, TrustLevel right) {
        List<TrustLevel> order = List.of(PLATFORM, PARTNER, UNTRUSTED);
        int leftIndex = order.indexOf(left);
        int rightIndex = order.indexOf(right);
        return leftIndex >= rightIndex ? left : right;
    }
}

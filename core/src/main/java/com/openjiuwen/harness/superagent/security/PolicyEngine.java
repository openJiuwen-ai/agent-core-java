/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Active action policies.
 *
 * <p>Every proactive action must resolve a policy here first; no policy means no
 * action. Policies expire automatically and can be revoked at any time.</p>
 *
 * @since 0.1.17
 */
public final class PolicyEngine {
    private final Clock clock;
    private final Map<String, Registered> policies = new ConcurrentHashMap<>();

    public PolicyEngine() {
        this(Clock.systemUTC());
    }

    public PolicyEngine(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Register a policy; expires at {@code now + ttl}.
     *
     * @param policy policy to register
     */
    public void register(ActionPolicy policy) {
        Instant expiresAt = clock.instant().plus(policy.ttl());
        policies.put(policy.policyId(), new Registered(policy, expiresAt));
    }

    /**
     * Find a policy covering a source and scope.
     *
     * @param sourceId trigger source
     * @param scopeId workspace or repository scope
     * @return the first matching active policy
     */
    public Optional<ActionPolicy> match(String sourceId, String scopeId) {
        Instant now = clock.instant();
        for (Registered registered : policies.values()) {
            if (!registered.expiresAt().isAfter(now)) {
                continue;
            }
            ActionPolicy policy = registered.policy();
            if (!policy.sources().isEmpty() && !policy.sources().contains(sourceId)) {
                continue;
            }
            if (!policy.scopes().isEmpty() && !policy.scopes().contains(scopeId)) {
                continue;
            }
            return Optional.of(policy);
        }
        return Optional.empty();
    }

    /**
     * Find a policy by its identifier.
     *
     * @param policyId policy identifier
     * @return the policy when present and not expired
     */
    public Optional<ActionPolicy> byId(String policyId) {
        Registered registered = policyId == null ? null : policies.get(policyId);
        if (registered == null || !registered.expiresAt().isAfter(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(registered.policy());
    }

    /**
     * All policies that have not expired.
     *
     * @return the currently active policies
     */
    public List<ActionPolicy> active() {
        Instant now = clock.instant();
        List<ActionPolicy> out = new ArrayList<>();
        for (Registered registered : policies.values()) {
            if (registered.expiresAt().isAfter(now)) {
                out.add(registered.policy());
            }
        }
        return out;
    }

    /**
     * Revoke a policy immediately.
     *
     * @param policyId policy identifier
     * @return {@code true} when a registered policy was removed
     */
    public boolean revoke(String policyId) {
        return policyId != null && policies.remove(policyId) != null;
    }

    private record Registered(ActionPolicy policy, Instant expiresAt) {
    }

    /**
     * Convenience: default policy TTL for callers that need one.
     *
     * @return the default policy time-to-live
     */
    public static Duration defaultTtl() {
        return Duration.ofDays(7);
    }
}

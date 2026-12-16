/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * Pre-registered permission for proactive action.
 *
 * <p>A policy answers "may the agent act on this source, within this scope, up
 * to this budget, until this time" — it never describes how to act.</p>
 *
 * @param policyId stable identifier recorded on every ACT decision
 * @param name human-readable name
 * @param sources trigger sources this policy covers
 * @param scopes workspaces or repositories this policy covers
 * @param condition natural-language condition evaluated by the semantic judge
 * @param allowedActions action scope granted by the policy
 * @param budget usage budget
 * @param ttl validity window; must be positive
 * @param approvedBy who approved the policy
 * @since 0.1.17
 */
public record ActionPolicy(
        String policyId,
        String name,
        Set<String> sources,
        Set<String> scopes,
        String condition,
        ProgressScope allowedActions,
        Budget budget,
        Duration ttl,
        String approvedBy) {

    public ActionPolicy {
        if (policyId == null || policyId.isBlank()) {
            throw new IllegalArgumentException("policyId must not be blank");
        }
        sources = sources == null ? Set.of() : Set.copyOf(sources);
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
        allowedActions = allowedActions == null ? ProgressScope.empty() : allowedActions;
        budget = budget == null ? Budget.unbounded() : budget;
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
    }

    /** Allowed action scope of a policy. */
    public record ProgressScope(List<String> allowedPaths, List<String> allowedCommands,
                                List<String> networkAllow) {
        public ProgressScope {
            allowedPaths = allowedPaths == null ? List.of() : List.copyOf(allowedPaths);
            allowedCommands = allowedCommands == null ? List.of() : List.copyOf(allowedCommands);
            networkAllow = networkAllow == null ? List.of() : List.copyOf(networkAllow);
        }

        /**
         * Create a scope that allows no paths, commands, or network access.
         *
         * @return empty progress scope
         */
        public static ProgressScope empty() {
            return new ProgressScope(List.of(), List.of(), List.of());
        }
    }

    /** Usage budget. */
    public record Budget(int maxRuns, Duration maxDuration) {
        /**
         * Create a budget that imposes no run or duration limit.
         *
         * @return unbounded usage budget
         */
        public static Budget unbounded() {
            return new Budget(0, Duration.ZERO);
        }
    }
}

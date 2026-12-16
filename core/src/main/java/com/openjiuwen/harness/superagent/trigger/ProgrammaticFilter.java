/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Deterministic fast path applied before any model call.
 *
 * <p>Rules run in a fixed order and short-circuit; every outcome names the rule
 * that decided it so the decision is explainable in logs and metrics.</p>
 *
 * @since 0.1.17
 */
public final class ProgrammaticFilter {
    private final Policy policy;
    private final DedupStore dedup;
    private final RateLimiter rateLimiter;
    private final Predicate<String> threadSubscribed;

    public ProgrammaticFilter(Policy policy, DedupStore dedup, RateLimiter rateLimiter,
                              Predicate<String> threadSubscribed) {
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.dedup = Objects.requireNonNull(dedup, "dedup must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.threadSubscribed = threadSubscribed == null ? ignored -> false : threadSubscribed;
    }

    /** Filter policy; empty sets mean "no restriction". */
    public record Policy(
            Set<String> ignoreSources,
            Set<String> alwaysSources,
            Set<String> allowedActors,
            boolean isMentionRequiredInGroups,
            int perSourcePerMinute,
            int perThreadPerMinute,
            String selfActorId,
            boolean isDedupEnabled) {

        public Policy {
            ignoreSources = ignoreSources == null ? Set.of() : Set.copyOf(ignoreSources);
            alwaysSources = alwaysSources == null ? Set.of() : Set.copyOf(alwaysSources);
            allowedActors = allowedActors == null ? Set.of() : Set.copyOf(allowedActors);
        }

        /**
         * Build the default policy: no source or actor restriction, mention not
         * required, dedup on, and the documented rate limits.
         *
         * @return the default policy
         */
        public static Policy defaults() {
            return new Policy(Set.of(), Set.of(), Set.of(), true, 30, 10, null, true);
        }
    }

    /** Fast-path outcome. */
    public enum Decision {
        /** Drop without further processing. */
        DROP,
        /** Forward to the master for a decision. */
        ROUTE,
        /** Deliver straight to the subscribed worker. */
        DELIVER
    }

    /** Decision plus the rule that produced it. */
    public record FilterResult(Decision decision, String rule) {
    }

    /**
     * Apply the fast path.
     *
     * @param trigger incoming trigger
     * @return decision and the deciding rule
     */
    public FilterResult apply(Trigger trigger) {
        Objects.requireNonNull(trigger, "trigger must not be null");

        if (isSelfEcho(trigger)) {
            return new FilterResult(Decision.DROP, "self-echo");
        }
        if (policy.isDedupEnabled() && !dedup.markIfNew(trigger.dedupKey())) {
            return new FilterResult(Decision.DROP, "dedup");
        }
        if (policy.ignoreSources().contains(trigger.sourceId())) {
            return new FilterResult(Decision.DROP, "source-ignore");
        }
        if (policy.alwaysSources().contains(trigger.sourceId())) {
            return new FilterResult(Decision.ROUTE, "source-always");
        }
        if (!policy.allowedActors().isEmpty() && !policy.allowedActors().contains(trigger.actor().id())) {
            return new FilterResult(Decision.DROP, "actor-not-allowed");
        }
        if (requiresMentionButMissing(trigger)) {
            return new FilterResult(Decision.DROP, "no-mention");
        }
        if (threadSubscribed.test(trigger.thread().key())) {
            return new FilterResult(Decision.DELIVER, "thread-subscribed");
        }
        if (!rateLimiter.allow("source:" + trigger.sourceId(), policy.perSourcePerMinute())) {
            return new FilterResult(Decision.DROP, "rate-source");
        }
        if (!rateLimiter.allow("thread:" + trigger.thread().key(), policy.perThreadPerMinute())) {
            return new FilterResult(Decision.DROP, "rate-thread");
        }
        return new FilterResult(Decision.ROUTE, "candidate");
    }

    private boolean isSelfEcho(Trigger trigger) {
        String selfId = policy.selfActorId();
        return selfId != null && !selfId.isBlank()
                && trigger.actor().isBot()
                && selfId.equals(trigger.actor().id());
    }

    private boolean requiresMentionButMissing(Trigger trigger) {
        if (!policy.isMentionRequiredInGroups() || !trigger.thread().isGroup()) {
            return false;
        }
        return !truthy(trigger.attributes().get("mention"))
                && !truthy(trigger.attributes().get("reply_to_bot"));
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return value instanceof String text && Boolean.parseBoolean(text.strip());
    }
}

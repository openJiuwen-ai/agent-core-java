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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyEngineTest {

    private static final Instant NOW = Instant.parse("2026-11-20T10:00:00Z");

    private MutableClock clock;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(NOW);
    }

    @Test
    void registeredPolicyMatchesMatchingSourceAndScope() {
        PolicyEngine engine = new PolicyEngine(clock);
        ActionPolicy policy = policy("p-1", Set.of("im.a"), Set.of("repo-1"),
                Duration.ofHours(1));
        engine.register(policy);

        assertThat(engine.match("im.a", "repo-1")).contains(policy);
        assertThat(engine.match("im.b", "repo-1")).isEmpty();
        assertThat(engine.match("im.a", "repo-2")).isEmpty();
    }

    @Test
    void emptyRestrictionsMatchEverySourceAndScope() {
        PolicyEngine engine = new PolicyEngine(clock);
        ActionPolicy policy = policy("p-1", Set.of(), Set.of(), Duration.ofHours(1));
        engine.register(policy);

        assertThat(engine.match("any.source", "any-scope")).contains(policy);
    }

    @Test
    void policyExpiresAtTtlBoundary() {
        PolicyEngine engine = new PolicyEngine(clock);
        engine.register(policy("p-1", Set.of(), Set.of(), Duration.ofMinutes(10)));

        assertThat(engine.match("s", "x")).isPresent();

        clock.advance(Duration.ofMinutes(10));

        assertThat(engine.match("s", "x")).isEmpty();
        assertThat(engine.byId("p-1")).isEmpty();
        assertThat(engine.active()).isEmpty();
    }

    @Test
    void revokeRemovesPolicyImmediately() {
        PolicyEngine engine = new PolicyEngine(clock);
        engine.register(policy("p-1", Set.of("im.a"), Set.of("repo-1"), Duration.ofHours(1)));

        assertThat(engine.revoke("p-1")).isTrue();

        assertThat(engine.byId("p-1")).isEmpty();
        assertThat(engine.match("im.a", "repo-1")).isEmpty();
        assertThat(engine.revoke("p-1")).isFalse();
    }

    @Test
    void revokeHandlesNullAndUnknownIds() {
        PolicyEngine engine = new PolicyEngine(clock);

        assertThat(engine.revoke(null)).isFalse();
        assertThat(engine.revoke("missing")).isFalse();
        assertThat(engine.byId(null)).isEmpty();
        assertThat(engine.byId("missing")).isEmpty();
    }

    @Test
    void activeListsOnlyUnexpiredPolicies() {
        PolicyEngine engine = new PolicyEngine(clock);
        ActionPolicy shortLived = policy("p-short", Set.of("im.short"), Set.of(),
                Duration.ofMinutes(1));
        ActionPolicy longLived = policy("p-long", Set.of("im.long"), Set.of(),
                Duration.ofHours(1));
        engine.register(shortLived);
        engine.register(longLived);

        assertThat(engine.active()).hasSize(2);

        clock.advance(Duration.ofMinutes(2));

        assertThat(engine.active()).containsExactly(longLived);
        assertThat(engine.byId("p-short")).isEmpty();
        assertThat(engine.match("im.short", "x")).isEmpty();
        assertThat(engine.match("im.long", "x")).contains(longLived);
    }

    @Test
    void reRegisteringSameIdReplacesPolicy() {
        PolicyEngine engine = new PolicyEngine(clock);
        engine.register(policy("p-1", "first", Set.of(), Set.of(), Duration.ofHours(1)));
        engine.register(policy("p-1", "second", Set.of(), Set.of(), Duration.ofHours(1)));

        assertThat(engine.byId("p-1")).map(ActionPolicy::name).contains("second");
        assertThat(engine.active()).hasSize(1);
    }

    @Test
    void defaultTtlIsPositive() {
        assertThat(PolicyEngine.defaultTtl())
                .isEqualTo(Duration.ofDays(7))
                .isPositive();
    }

    private static ActionPolicy policy(String id, Set<String> sources, Set<String> scopes,
            Duration ttl) {
        return policy(id, id, sources, scopes, ttl);
    }

    private static ActionPolicy policy(String id, String name, Set<String> sources,
            Set<String> scopes, Duration ttl) {
        return new ActionPolicy(id, name, sources, scopes, "condition", null, null, ttl, "owner");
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

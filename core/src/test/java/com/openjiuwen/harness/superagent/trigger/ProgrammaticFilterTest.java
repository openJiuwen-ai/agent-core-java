/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ProgrammaticFilterTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void duplicateTriggerIsDropped() {
        ProgrammaticFilter filter = filter(ProgrammaticFilter.Policy.defaults(), Set.of());

        assertThat(filter.apply(trigger("t-1", "im.a", false, Map.of("mention", true))).decision())
                .isEqualTo(ProgrammaticFilter.Decision.ROUTE);
        ProgrammaticFilter.FilterResult second = filter.apply(
                trigger("t-1", "im.a", false, Map.of("mention", true)));

        assertThat(second.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(second.rule()).isEqualTo("dedup");
    }

    @Test
    void selfEchoIsDroppedBeforeDedup() {
        ProgrammaticFilter.Policy policy = new ProgrammaticFilter.Policy(
                Set.of(), Set.of(), Set.of(), false, 30, 10, "bot-self", true);
        ProgrammaticFilter filter = filter(policy, Set.of());

        ProgrammaticFilter.FilterResult result = filter.apply(trigger("t-2", "im.a", true, Map.of()));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(result.rule()).isEqualTo("self-echo");
    }

    @Test
    void ignoredSourceIsDropped() {
        ProgrammaticFilter.Policy policy = new ProgrammaticFilter.Policy(
                Set.of("ci.noisy"), Set.of(), Set.of(), false, 30, 10, null, true);

        ProgrammaticFilter.FilterResult result = filter(policy, Set.of())
                .apply(trigger("t-3", "ci.noisy", false, Map.of()));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(result.rule()).isEqualTo("source-ignore");
    }

    @Test
    void alwaysSourceIsRoutedWithoutMention() {
        ProgrammaticFilter.Policy policy = new ProgrammaticFilter.Policy(
                Set.of(), Set.of("im.owner"), Set.of(), true, 30, 10, null, true);

        ProgrammaticFilter.FilterResult result = filter(policy, Set.of())
                .apply(trigger("t-4", "im.owner", false, Map.of()));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.ROUTE);
        assertThat(result.rule()).isEqualTo("source-always");
    }

    @Test
    void actorOutsideAllowlistIsDropped() {
        ProgrammaticFilter.Policy policy = new ProgrammaticFilter.Policy(
                Set.of(), Set.of(), Set.of("bob"), false, 30, 10, null, true);

        ProgrammaticFilter.FilterResult result = filter(policy, Set.of())
                .apply(trigger("t-5", "im.a", false, Map.of()));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(result.rule()).isEqualTo("actor-not-allowed");
    }

    @Test
    void groupMessageWithoutMentionIsDropped() {
        ProgrammaticFilter filter = filter(ProgrammaticFilter.Policy.defaults(), Set.of());

        ProgrammaticFilter.FilterResult result = filter.apply(trigger("t-6", "im.a", false, Map.of()));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(result.rule()).isEqualTo("no-mention");
    }

    @Test
    void groupMessageWithMentionIsRouted() {
        ProgrammaticFilter filter = filter(ProgrammaticFilter.Policy.defaults(), Set.of());

        ProgrammaticFilter.FilterResult result = filter.apply(
                trigger("t-7", "im.a", false, Map.of("mention", true)));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.ROUTE);
        assertThat(result.rule()).isEqualTo("candidate");
    }

    @Test
    void subscribedThreadIsDeliveredDirectly() {
        ProgrammaticFilter filter = filter(ProgrammaticFilter.Policy.defaults(), Set.of("im:thread-1"));

        ProgrammaticFilter.FilterResult result = filter.apply(
                trigger("t-8", "im.a", false, Map.of("mention", true)));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DELIVER);
        assertThat(result.rule()).isEqualTo("thread-subscribed");
    }

    @Test
    void perSourceRateLimitIsEnforced() {
        ProgrammaticFilter.Policy policy = new ProgrammaticFilter.Policy(
                Set.of(), Set.of(), Set.of(), false, 1, 10, null, true);
        ProgrammaticFilter filter = filter(policy, Set.of());

        assertThat(filter.apply(trigger("t-9", "im.a", false, Map.of())).decision())
                .isEqualTo(ProgrammaticFilter.Decision.ROUTE);
        ProgrammaticFilter.FilterResult second = filter.apply(trigger("t-10", "im.a", false, Map.of()));

        assertThat(second.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(second.rule()).isEqualTo("rate-source");
    }

    private static ProgrammaticFilter filter(ProgrammaticFilter.Policy policy, Set<String> subscribed) {
        DedupStore dedup = new DedupStore(Duration.ofMinutes(10), 1000, CLOCK);
        RateLimiter limiter = new RateLimiter(CLOCK);
        return new ProgrammaticFilter(policy, dedup, limiter, subscribed::contains);
    }

    private static Trigger trigger(String id, String source, boolean bot, Map<String, Object> attributes) {
        return new Trigger(id, source, TriggerKind.IM_MESSAGE, NOW,
                new Trigger.ThreadRef("im", "thread-1", true),
                new Trigger.Actor(bot ? "bot-self" : "alice", "Alice", bot),
                List.of(Trigger.ContentPart.text("hello")),
                attributes,
                new Trigger.Provenance(TrustLevel.TRUSTED_INTERNAL, "ws", List.of(), null),
                id);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TriggerIngressTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void deliverDecisionIsSentToWorkerSink() {
        List<Trigger> master = new ArrayList<>();
        List<Trigger> workers = new ArrayList<>();
        TriggerIngress ingress = new TriggerIngress(
                filter(openPolicy(false), Set.of("im:thread-1")), master::add, workers::add);

        ProgrammaticFilter.FilterResult result = ingress.accept(trigger("t-1", "im.a"));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DELIVER);
        assertThat(result.rule()).isEqualTo("thread-subscribed");
        assertThat(workers).hasSize(1);
        assertThat(master).isEmpty();
    }

    @Test
    void routeDecisionIsSentToMasterSink() {
        List<Trigger> master = new ArrayList<>();
        List<Trigger> workers = new ArrayList<>();
        TriggerIngress ingress = new TriggerIngress(
                filter(openPolicy(false), Set.of()), master::add, workers::add);

        ProgrammaticFilter.FilterResult result = ingress.accept(trigger("t-1", "im.a"));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.ROUTE);
        assertThat(result.rule()).isEqualTo("candidate");
        assertThat(master).hasSize(1);
        assertThat(workers).isEmpty();
    }

    @Test
    void dropDecisionIsNotForwarded() {
        List<Trigger> master = new ArrayList<>();
        List<Trigger> workers = new ArrayList<>();
        ProgrammaticFilter.Policy policy = new ProgrammaticFilter.Policy(
                Set.of("ci.noisy"), Set.of(), Set.of(), false, 0, 0, null, false);
        TriggerIngress ingress = new TriggerIngress(filter(policy, Set.of()), master::add, workers::add);

        ProgrammaticFilter.FilterResult result = ingress.accept(trigger("t-1", "ci.noisy"));

        assertThat(result.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(result.rule()).isEqualTo("source-ignore");
        assertThat(master).isEmpty();
        assertThat(workers).isEmpty();
    }

    @Test
    void duplicateTriggerIsForwardedOnlyOnce() {
        List<Trigger> master = new ArrayList<>();
        List<Trigger> workers = new ArrayList<>();
        TriggerIngress ingress = new TriggerIngress(
                filter(openPolicy(true), Set.of()), master::add, workers::add);

        ProgrammaticFilter.FilterResult first = ingress.accept(trigger("t-1", "im.a"));
        ProgrammaticFilter.FilterResult second = ingress.accept(trigger("t-1", "im.a"));

        assertThat(first.decision()).isEqualTo(ProgrammaticFilter.Decision.ROUTE);
        assertThat(second.decision()).isEqualTo(ProgrammaticFilter.Decision.DROP);
        assertThat(second.rule()).isEqualTo("dedup");
        assertThat(master).hasSize(1);
    }

    @Test
    void rejectsNullCollaborators() {
        ProgrammaticFilter filter = filter(openPolicy(false), Set.of());

        assertThatThrownBy(() -> new TriggerIngress(null, ignored -> { }, ignored -> { }))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("filter");
        assertThatThrownBy(() -> new TriggerIngress(filter, null, ignored -> { }))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("masterSink");
        assertThatThrownBy(() -> new TriggerIngress(filter, ignored -> { }, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("workerSink");
    }

    private static ProgrammaticFilter.Policy openPolicy(boolean isDedupEnabled) {
        return new ProgrammaticFilter.Policy(Set.of(), Set.of(), Set.of(), false, 0, 0, null, isDedupEnabled);
    }

    private static ProgrammaticFilter filter(ProgrammaticFilter.Policy policy, Set<String> subscribed) {
        DedupStore dedup = new DedupStore(Duration.ofMinutes(10), 1000, CLOCK);
        return new ProgrammaticFilter(policy, dedup, new RateLimiter(CLOCK), subscribed::contains);
    }

    private static Trigger trigger(String id, String sourceId) {
        return new Trigger(id, sourceId, TriggerKind.IM_MESSAGE, NOW,
                new Trigger.ThreadRef("im", "thread-1", true),
                new Trigger.Actor("alice", "Alice", false),
                List.of(Trigger.ContentPart.text("hello")),
                Map.of("mention", true),
                new Trigger.Provenance(TrustLevel.TRUSTED_INTERNAL, "ws", List.of(), null),
                id);
    }
}

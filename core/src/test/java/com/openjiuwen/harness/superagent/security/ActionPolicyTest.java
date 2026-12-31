/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ActionPolicyTest {

    @Test
    void policyAppliesDocumentedDefaults() {
        ActionPolicy policy = new ActionPolicy("p-1", "Nightly", null, null, "when tests fail",
                null, null, Duration.ofHours(1), "owner");

        assertThat(policy.sources()).isEmpty();
        assertThat(policy.scopes()).isEmpty();
        assertThat(policy.allowedActions()).isEqualTo(ActionPolicy.ProgressScope.empty());
        assertThat(policy.budget()).isEqualTo(ActionPolicy.Budget.unbounded());
        assertThat(policy.condition()).isEqualTo("when tests fail");
        assertThat(policy.approvedBy()).isEqualTo("owner");
    }

    @Test
    void policyRejectsBlankPolicyId() {
        assertThatThrownBy(() -> new ActionPolicy(null, "n", Set.of(), Set.of(), "c", null, null,
                Duration.ofHours(1), "owner"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("policyId");
        assertThatThrownBy(() -> new ActionPolicy("  ", "n", Set.of(), Set.of(), "c", null, null,
                Duration.ofHours(1), "owner"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("policyId");
    }

    @Test
    void policyRejectsNonPositiveTtl() {
        assertThatThrownBy(() -> new ActionPolicy("p-1", "n", Set.of(), Set.of(), "c", null, null,
                null, "owner"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new ActionPolicy("p-1", "n", Set.of(), Set.of(), "c", null, null,
                Duration.ZERO, "owner"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new ActionPolicy("p-1", "n", Set.of(), Set.of(), "c", null, null,
                Duration.ofSeconds(-1), "owner"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
    }

    @Test
    void policyCopiesSetsDefensively() {
        Set<String> sources = new HashSet<>(Set.of("im.a"));
        Set<String> scopes = new HashSet<>(Set.of("repo-1"));
        ActionPolicy policy = new ActionPolicy("p-1", "n", sources, scopes, "c", null, null,
                Duration.ofHours(1), "owner");

        sources.add("im.b");
        scopes.add("repo-2");

        assertThat(policy.sources()).containsExactly("im.a");
        assertThat(policy.scopes()).containsExactly("repo-1");
        assertThatThrownBy(() -> policy.sources().add("im.c"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void progressScopeDefaultsAndCopiesCollections() {
        assertThat(new ActionPolicy.ProgressScope(null, null, null))
                .isEqualTo(ActionPolicy.ProgressScope.empty());

        List<String> commands = new ArrayList<>(List.of("mvn test"));
        ActionPolicy.ProgressScope scope =
                new ActionPolicy.ProgressScope(List.of("src/"), commands, List.of("repo.example.com"));
        commands.add("rm -rf /");

        assertThat(scope.allowedCommands()).containsExactly("mvn test");
        assertThat(scope.allowedPaths()).containsExactly("src/");
        assertThat(scope.networkAllow()).containsExactly("repo.example.com");
        assertThatThrownBy(() -> scope.allowedPaths().add("etc/"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void unboundedBudgetMeansZeroLimits() {
        assertThat(ActionPolicy.Budget.unbounded())
                .isEqualTo(new ActionPolicy.Budget(0, Duration.ZERO));
    }

    @Test
    void policyEqualityCoversEveryComponent() {
        ActionPolicy first = new ActionPolicy("p-1", "n", Set.of("im.a"), Set.of("repo-1"), "c",
                null, null, Duration.ofHours(1), "owner");
        ActionPolicy same = new ActionPolicy("p-1", "n", Set.of("im.a"), Set.of("repo-1"), "c",
                null, null, Duration.ofHours(1), "owner");
        ActionPolicy differentTtl = new ActionPolicy("p-1", "n", Set.of("im.a"), Set.of("repo-1"),
                "c", null, null, Duration.ofHours(2), "owner");

        assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(first).isNotEqualTo(differentTtl);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The component list of {@link PermissionEngine}: what a call receives when several components answer, and what it
 * receives when one of them fails.
 */
class PermissionComponentTest {

    @Test
    void theStrictestAnswerIsKeptAndTheRulesAreJoined() {
        PermissionEngine engine = engineWith(
                answering("first", PermissionLevel.ALLOW, "rule_first"),
                answering("second", PermissionLevel.ASK, "rule_second"));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ASK);
        assertThat(result.getMatchedRule()).contains("rule_first", "rule_second");
    }

    @Test
    void aDenyOutranksAnAsk() {
        PermissionEngine engine = engineWith(
                answering("first", PermissionLevel.ASK, "rule_first"),
                answering("second", PermissionLevel.DENY, "rule_second"));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        assertThat(result.getPermission()).isEqualTo(PermissionLevel.DENY);
    }

    @Test
    void aComponentWithoutAnOpinionChangesNothing() {
        PermissionEngine engine = engineWith(
                answering("silent", null, null),
                answering("second", PermissionLevel.ASK, "rule_second"));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ASK);
        assertThat(result.getMatchedRule()).doesNotContain("silent");
    }

    @Test
    void aFailingComponentRefusesTheCall() {
        PermissionEngine engine = engineWith(
                answering("first", PermissionLevel.ALLOW, "rule_first"),
                failing("broken"));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        assertThat(result.getPermission()).isEqualTo(PermissionLevel.DENY);
        assertThat(result.getMatchedRule())
                .isEqualTo("tiered_policy:tools.read_file|rule_first|component_failed:broken");
        assertThat(result.getReason()).contains("broken");
    }

    @Test
    void thePolicyStaysInForceWhenNoComponentAnswers() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("tools", Map.of("read_file", "allow"));
        PermissionEngine engine = new PermissionEngine(config, null, null, null) {
            @Override
            protected List<PermissionComponent> buildComponents() {
                return List.of();
            }
        };

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ALLOW);
        assertThat(result.getMatchedRule()).isEqualTo("tiered_policy:tools.read_file");
    }

    @Test
    void componentsAreAskedInOrderAndEveryOneIsAsked() {
        List<String> asked = new ArrayList<>();
        PermissionEngine engine = engineWith(
                recording("first", asked, PermissionLevel.ALLOW),
                recording("second", asked, PermissionLevel.ALLOW),
                recording("third", asked, PermissionLevel.ALLOW));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        // Every component is asked even after one asks for approval, so the approval carries every reason.
        assertThat(asked).containsExactly("first", "second", "third");
        // All three allowed the call, so nothing stricter than the policy came out of them.
        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ALLOW);
    }

    @Test
    void everyComponentIsAskedAfterOneAsksForApproval() {
        List<String> asked = new ArrayList<>();
        PermissionEngine engine = engineWith(
                recording("first", asked, PermissionLevel.ALLOW),
                recording("second", asked, PermissionLevel.ASK),
                recording("third", asked, PermissionLevel.ALLOW));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        // The asking component is not the last one, and the one after it is still asked.
        assertThat(asked).containsExactly("first", "second", "third");
        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ASK);
        assertThat(result.getMatchedRule()).contains("rule_second", "rule_third");
    }

    @Test
    void everyComponentIsAskedAfterOneRefuses() {
        List<String> asked = new ArrayList<>();
        PermissionEngine engine = engineWith(
                recording("first", asked, PermissionLevel.DENY),
                recording("second", asked, PermissionLevel.ASK));

        PermissionResult result = engine.checkPermission("read_file", Map.of("path", "a.txt"));

        // A refusal does not stop the read either, so the answer carries what the later components found.
        assertThat(asked).containsExactly("first", "second");
        assertThat(result.getPermission()).isEqualTo(PermissionLevel.DENY);
        assertThat(result.getMatchedRule()).contains("rule_second");
    }

    @Test
    void aDirectEvaluationAsksTheComponentsOnce() {
        List<String> asked = new ArrayList<>();
        PermissionEngine engine = engineWith(recording("first", asked, PermissionLevel.ALLOW));

        engine.evaluateGlobalPolicyDirectly("read_file", Map.of("path", "a.txt"), true);
        engine.evaluateGlobalPolicyDirectly("read_file", Map.of("path", "a.txt"), false);

        // The short form skips the components, as it did when the two checks were called in place.
        assertThat(asked).containsExactly("first");
    }

    @Test
    void aComponentThatFailsDuringADirectEvaluationRefusesTheCall() {
        PermissionEngine engine = engineWith(failing("broken"));

        PermissionEngine.PermissionEvaluation result = engine.evaluateGlobalPolicyDirectly(
                "read_file", Map.of("path", "a.txt"));

        assertThat(result.permission()).isEqualTo(PermissionLevel.DENY);
    }

    private PermissionEngine engineWith(PermissionComponent... extra) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("tools", Map.of("read_file", "allow"));
        return new PermissionEngine(config, null, null, null) {
            @Override
            protected List<PermissionComponent> buildComponents() {
                return List.of(extra);
            }
        };
    }

    private static PermissionComponent answering(String name, PermissionLevel level, String rule) {
        return new PermissionComponent() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
                return level == null ? null : new PermissionResult(level, rule, name);
            }
        };
    }

    private static PermissionComponent recording(String name, List<String> asked, PermissionLevel level) {
        return new PermissionComponent() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
                asked.add(name);
                return new PermissionResult(level, "rule_" + name, name);
            }
        };
    }

    private static PermissionComponent failing(String name) {
        return new PermissionComponent() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
                throw new IllegalStateException(name + " cannot read the call");
            }
        };
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Configuration unit tests: mode resolution order, reject strategy nesting and
 * YAML loading, following section 2 of the requirement document.
 *
 * @since 0.1.19
 */
class AgentGuardConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void defaults_allDefensesEnforce() {
        AgentGuardConfig config = AgentGuardConfig.defaults();

        assertThat(config.isEnabled()).isTrue();
        assertThat(config.mode("prompt_injection_direct")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.mode("script_provenance")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.mode("exfiltration_guard")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.mode("secret_redaction")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.mode("prompt_guard_injection")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.getRejectStrategy()).isEqualTo("prompt");
    }

    @Test
    void fromMap_enabledFalse_forcesEveryDefenseOff() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of(
                "enabled", false,
                "defenses", Map.<String, Object>of("script_provenance", "enforce")));

        assertThat(config.isEnabled()).isFalse();
        assertThat(config.mode("script_provenance")).isEqualTo(DefenseMode.OFF);
    }

    @Test
    void fromMap_defensesOverride_defaultMode() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of(
                "default_mode", "observe",
                "defenses", Map.<String, Object>of("script_provenance", "enforce")));

        assertThat(config.mode("script_provenance")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.mode("exfiltration_guard")).isEqualTo(DefenseMode.OBSERVE);
    }

    @Test
    void fromMap_defaultModeOff_doesNotDisableBuiltins() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of("default_mode", "off"));

        assertThat(config.mode("prompt_injection_direct")).isEqualTo(DefenseMode.ENFORCE);
    }

    @Test
    void fromMap_unquotedOff_fallsBackToDefault() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of("default_mode", false));

        assertThat(config.mode("exfiltration_guard")).isEqualTo(DefenseMode.ENFORCE);
    }

    @Test
    void fromMap_uppercaseSpelling_fallsBackToDefault() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of(
                "defenses", Map.<String, Object>of("exfiltration_guard", "OBSERVE")));

        assertThat(config.mode("exfiltration_guard")).isEqualTo(DefenseMode.ENFORCE);
    }

    @Test
    void fromMap_topLevelRejectStrategy_ignored() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of(
                "reject_strategy", "finish"));

        assertThat(config.getRejectStrategy()).isEqualTo("prompt");
    }

    @Test
    void fromMap_nestedRejectStrategy_applies() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of(
                "input", Map.<String, Object>of("reject_strategy", "finish")));

        assertThat(config.getRejectStrategy()).isEqualTo("finish");
    }

    @Test
    void fromMap_userRiskEntries_replacedAddedAndDisabled() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(Map.<String, Object>of(
                "rules", Map.<String, Object>of("user_risk", List.of(
                        Map.<String, Object>of("flag", "custom-drop",
                                "patterns", List.of("drop database")),
                        Map.<String, Object>of("flag", "jailbreak-bypass", "enabled", false)))));

        List<AgentGuardConfig.UserRiskOverride> overrides = config.getUserRiskOverrides();
        assertThat(overrides).hasSize(2);
        assertThat(overrides.get(0).flag()).isEqualTo("custom-drop");
        assertThat(overrides.get(0).patterns()).containsExactly("drop database");
        assertThat(overrides.get(0).isDisabled()).isFalse();
        assertThat(overrides.get(1).flag()).isEqualTo("jailbreak-bypass");
        assertThat(overrides.get(1).isDisabled()).isTrue();
    }

    @Test
    void load_yamlFile_parsed() throws Exception {
        Path file = tempDir.resolve("agent-guard.yaml");
        Files.writeString(file, String.join("\n",
                "enabled: true",
                "default_mode: enforce",
                "input:",
                "  reject_strategy: finish",
                "rules:",
                "  user_refusal: \"[agent-guard] 自定义拒绝：该请求已拦截。\"",
                "  exec_tools:",
                "    - execute_code"));

        AgentGuardConfig config = AgentGuardConfig.load(file);

        assertThat(config.isEnabled()).isTrue();
        assertThat(config.getRejectStrategy()).isEqualTo("finish");
        assertThat(config.getUserRefusal()).contains("自定义拒绝");
        assertThat(config.getExecTools()).contains("execute_code");
    }

    @Test
    void load_missingFile_throws() {
        assertThatThrownBy(() -> AgentGuardConfig.load(tempDir.resolve("absent.yaml")))
                .isInstanceOf(com.openjiuwen.core.common.exception.BaseError.class);
    }

    @Test
    void builder_fluentOverrides_applied() {
        AgentGuardConfig config = AgentGuardConfig.builder()
                .defaultMode(DefenseMode.OBSERVE)
                .defense("secret_redaction", DefenseMode.ENFORCE)
                .rejectStrategy("finish")
                .refusalPrefix("[x]")
                .userRefusal("[x] 拒绝")
                .build();

        assertThat(config.isEnabled()).isTrue();
        assertThat(config.getRejectStrategy()).isEqualTo("finish");
        assertThat(config.getRefusalPrefix()).isEqualTo("[x]");
        assertThat(config.getUserRefusal()).isEqualTo("[x] 拒绝");
        assertThat(config.mode("secret_redaction")).isEqualTo(DefenseMode.ENFORCE);
        assertThat(config.mode("exfiltration_guard")).isEqualTo(DefenseMode.OBSERVE);
    }

    @Test
    void builder_enabledFalse_overridesIgnored() {
        AgentGuardConfig config = AgentGuardConfig.builder()
                .enabled(false)
                .defense("script_provenance", DefenseMode.ENFORCE)
                .build();

        assertThat(config.mode("script_provenance")).isEqualTo(DefenseMode.OFF);
    }
}

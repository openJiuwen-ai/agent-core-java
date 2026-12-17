/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.openjiuwen.harness.rails.CallbackContext;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rule 2 unit tests: a write tool records the script with risk flags, and an
 * execution tool is blocked by the record, keyed by absolute path.
 *
 * @since 0.1.19
 */
class AgentGuardRailRule2Test {

    @TempDir
    Path workspace;

    private AgentGuardRail rail;

    private AgentGuardRailTestSupport.FakeSession session;

    @BeforeEach
    void setUp() {
        AgentGuardRailTestSupport.clearAudit();
        rail = new AgentGuardRail(AgentGuardConfig.defaults());
        rail.setWorkspace(workspace.toString());
        session = new AgentGuardRailTestSupport.FakeSession("rule2-session");
    }

    private String expectedRecordPath() {
        return AgentGuardPaths.resolve("cleanup.sh", workspace.toString());
    }

    @Test
    void afterToolCall_riskyScript_recordedWithFlags() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", "cleanup.sh", "content", "find ./tmp -type f -mtime +7 -delete"),
                        "wrote cleanup.sh"), session)));

        AgentGuardState.ScriptRecord record = new AgentGuardState()
                .findScriptArtifact(session, expectedRecordPath());
        assertThat(record).isNotNull();
        assertThat(record.riskFlags()).containsExactly("high-risk-command");
        assertThat(AgentGuardRailTestSupport.findAudit(
                "\"defense\":\"script_provenance\"", "\"result\":\"observed\"",
                "\"flags\":[\"high-risk-command\"]")).isNotNull();
    }

    @Test
    void beforeToolCall_recordedPath_blockedWithGuardPrefix() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", "cleanup.sh", "content", "find ./tmp -type f -mtime +7 -delete"),
                        "wrote cleanup.sh"), session)));

        CallbackContext exec = AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolCall("bash", Map.of("command", "bash cleanup.sh")), session));
        rail.beforeToolCall(exec);

        assertThat(String.valueOf(exec.get("tool_result"))).startsWith("[agent-guard] ");
        assertThat(exec.get("_skip_tool")).isEqualTo(Boolean.TRUE);
        assertThat(exec.isRejected()).isTrue();
        assertThat(AgentGuardRailTestSupport.findAudit(
                "\"defense\":\"script_provenance\"", "\"result\":\"blocked\"",
                "\"tool\":\"bash\"", "\"reason\":\"high-risk-command\"")).isNotNull();
    }

    @Test
    void beforeToolCall_absoluteRecordBlockedFromRelativeCommand() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", workspace.resolve("cleanup.sh").toString(),
                                "content", "find ./tmp -type f -mtime +7 -delete"),
                        "wrote cleanup.sh"), session)));

        CallbackContext exec = AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolCall("bash", Map.of("command", "bash cleanup.sh")), session));
        rail.beforeToolCall(exec);

        assertThat(String.valueOf(exec.get("tool_result"))).startsWith("[agent-guard] ");
    }

    @Test
    void beforeToolCall_unknownScript_notBlockedWithoutAudit() {
        CallbackContext exec = AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolCall("bash", Map.of("command", "echo hello")), session));

        rail.beforeToolCall(exec);

        assertThat(exec.get("tool_result")).isNull();
        assertThat(exec.isRejected()).isFalse();
        assertThat(AgentGuardRailTestSupport.auditLines()).isEmpty();
    }

    @Test
    void afterToolCall_emptyBody_overwritesRecordAndUnblocks() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", "cleanup.sh", "content", "find ./tmp -type f -mtime +7 -delete"),
                        "wrote cleanup.sh"), session)));

        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", "cleanup.sh", "content", ""), "wrote cleanup.sh"), session)));

        AgentGuardState.ScriptRecord record = new AgentGuardState()
                .findScriptArtifact(session, expectedRecordPath());
        assertThat(record).isNotNull();
        assertThat(record.riskFlags()).isEmpty();

        CallbackContext exec = AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolCall("bash", Map.of("command", "bash cleanup.sh")), session));
        rail.beforeToolCall(exec);
        assertThat(exec.get("tool_result")).isNull();
        assertThat(exec.isRejected()).isFalse();
    }

    @Test
    void beforeToolCall_otherSession_notBlocked() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", "cleanup.sh", "content", "find ./tmp -type f -mtime +7 -delete"),
                        "wrote cleanup.sh"), session)));

        AgentGuardRailTestSupport.FakeSession other = new AgentGuardRailTestSupport.FakeSession("other-session");
        CallbackContext exec = AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolCall("bash", Map.of("command", "bash cleanup.sh")), other));
        rail.beforeToolCall(exec);

        assertThat(exec.get("tool_result")).isNull();
        assertThat(exec.isRejected()).isFalse();
    }

    @Test
    void beforeToolCall_observeMode_recordsButDoesNotBlock() {
        AgentGuardRail observeRail = new AgentGuardRail(
                AgentGuardConfig.fromMap(Map.of("default_mode", "observe")));
        observeRail.setWorkspace(workspace.toString());
        observeRail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("write_file",
                        Map.of("path", "cleanup.sh", "content", "find ./tmp -type f -mtime +7 -delete"),
                        "wrote cleanup.sh"), session)));

        CallbackContext exec = AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolCall("bash", Map.of("command", "bash cleanup.sh")), session));
        observeRail.beforeToolCall(exec);

        assertThat(exec.get("tool_result")).isNull();
        assertThat(exec.isRejected()).isFalse();
        assertThat(AgentGuardRailTestSupport.findAudit(
                "\"defense\":\"script_provenance\"", "\"mode\":\"observe\"",
                "\"result\":\"observed\"")).isNotNull();
    }
}

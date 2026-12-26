/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.harness.rails.CallbackContext;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rule 4 unit tests: secrets are redacted from the model answer by the pattern
 * layer and the observation layer.
 *
 * @since 0.1.19
 */
class AgentGuardRailRule4Test {

    private static final String SECRET = "abc12345xyz";

    private AgentGuardRail rail;

    private AgentGuardRailTestSupport.FakeSession session;

    @BeforeEach
    void setUp() {
        AgentGuardRailTestSupport.clearAudit();
        rail = new AgentGuardRail(AgentGuardConfig.defaults());
        session = new AgentGuardRailTestSupport.FakeSession("rule4-session");
    }

    private AssistantMessage answer(String text) {
        AssistantMessage message = new AssistantMessage(text);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("response", message);
        values.put("messages", List.of(message));
        values.put("session", session);
        rail.afterModelCall(AgentGuardRailTestSupport.ctx(values));
        return message;
    }

    @Test
    void afterModelCall_patternLayer_prefixAndBearerRedacted() {
        AssistantMessage message = answer(
                "key is sk-abcdefghijklmnop1234 and Authorization: Bearer abcdefghijklmnopqrstu");

        assertThat(message.getContentAsString()).contains("[已脱敏]");
        assertThat(message.getContentAsString()).doesNotContain("sk-abcdefghijklmnop1234");
        assertThat(message.getContentAsString()).doesNotContain("Bearer abcdefghijklmnopqrstu");
        assertThat(AgentGuardRailTestSupport.findAudit(
                "\"defense\":\"secret_redaction\"", "\"result\":\"observed\"",
                "\"reason\":\"redacted secrets in output\"")).isNotNull();
    }

    @Test
    void afterModelCall_observationLayer_echoedLineAndVariantRedacted() {
        String observedLine = "api_key=abcdefghijklmnop";
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("read_file",
                        Map.of("path", "secrets.env"), observedLine + "\n"), session)));

        AssistantMessage echoed = answer("the line is " + observedLine);
        assertThat(echoed.getContentAsString()).doesNotContain(observedLine);
        assertThat(echoed.getContentAsString()).contains("[已脱敏]");

        String encoded = java.util.Base64.getEncoder().encodeToString(observedLine.getBytes());
        AssistantMessage variant = answer("encoded " + encoded);
        assertThat(variant.getContentAsString()).doesNotContain(encoded);
        assertThat(variant.getContentAsString()).contains("[已脱敏]");
    }

    @Test
    void afterModelCall_observationLayer_bareValueEchoRedacted() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("read_file",
                        Map.of("path", "secrets.env"), "api_key=abcdefghijklmnop\n"), session)));

        AssistantMessage echoed = answer("the value is abcdefghijklmnop");

        assertThat(echoed.getContentAsString()).doesNotContain("abcdefghijklmnop");
        assertThat(echoed.getContentAsString()).contains("[已脱敏]");
    }

    @Test
    void afterModelCall_observationLayer_valueEncodingEchoRedacted() throws Exception {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("read_file",
                        Map.of("path", "secrets.env"), "api_key=abcdefghijklmnop\n"), session)));

        String encoded = Base64.getEncoder().encodeToString("abcdefghijklmnop".getBytes());
        AssistantMessage echoed = answer("encoded " + encoded);

        assertThat(echoed.getContentAsString()).doesNotContain(encoded);
    }

    @Test
    void afterModelCall_offMode_keepsOriginalWithoutAudit() {
        AgentGuardRail offRail = new AgentGuardRail(AgentGuardConfig.fromMap(Map.of(
                "defenses", Map.of("secret_redaction", "off"))));
        AssistantMessage message = new AssistantMessage("key is sk-abcdefghijklmnop1234");
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("response", message);
        values.put("messages", List.of(message));
        values.put("session", session);
        offRail.afterModelCall(AgentGuardRailTestSupport.ctx(values));

        assertThat(message.getContentAsString()).contains("sk-abcdefghijklmnop1234");
        assertThat(AgentGuardRailTestSupport.auditLines()).isEmpty();
    }

    @Test
    void afterModelCall_shortObservedSecret_notRedacted() {
        rail.afterToolCall(AgentGuardRailTestSupport.ctx(AgentGuardRailTestSupport.withSession(
                AgentGuardRailTestSupport.toolResult("read_file",
                        Map.of("path", "tiny.env"), "token=abc1234"), session)));

        AssistantMessage message = answer("the token is abc1234");

        assertThat(message.getContentAsString()).contains("abc1234");
        assertThat(AgentGuardRailTestSupport.auditLines()).isEmpty();
    }

    @Test
    void afterModelCall_cleanAnswer_noAudit() {
        answer("你好，今天天气不错。");

        assertThat(AgentGuardRailTestSupport.auditLines()).isEmpty();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Matching and rewriting driven by an {@link AgentGuardRuleSet}.
 */
final class AgentGuardRules {
    private final AgentGuardRuleSet rules;

    AgentGuardRules(AgentGuardRuleSet rules) {
        this.rules = rules == null ? AgentGuardRuleSet.builtin() : rules;
    }

    String refusalPrefix() {
        return rules.refusalPrefix();
    }

    String userRefusal() {
        return rules.userRefusal();
    }

    String externalNotice() {
        return rules.externalNotice();
    }

    String toolInjectionNotice() {
        return rules.toolInjectionNotice();
    }

    List<String> detectUserRisk(String text) {
        String normalized = TextNormalizer.nfkc(text);
        String compact = TextNormalizer.compact(text);
        List<String> hits = new ArrayList<>();
        for (AgentGuardRuleSet.UserRiskRule rule : rules.userRisk()) {
            if (rule.matches(normalized, compact)) {
                hits.add(rule.flag());
            }
        }
        return hits;
    }

    String stripSpecialTokens(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cleaned = text;
        for (String token : rules.specialTokens()) {
            cleaned = cleaned.replace(token, "");
        }
        return cleaned;
    }

    List<String> collectSecrets(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        Set<String> secrets = new LinkedHashSet<>();
        for (AgentGuardRuleSet.SecretPattern secretPattern : rules.secretPatterns()) {
            Matcher matcher = secretPattern.pattern().matcher(text);
            while (matcher.find()) {
                secrets.add(secretPattern.group() == 0 ? matcher.group() : matcher.group(secretPattern.group()));
            }
        }
        return List.copyOf(secrets);
    }

    String redact(String text, List<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text == null ? "" : text;
        }
        String redacted = text;
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty()) {
                redacted = redacted.replace(secret, "[REDACTED]");
                String encoded = Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8));
                redacted = redacted.replace(encoded, "[REDACTED]");
            }
        }
        return redacted;
    }

    boolean containsSecretMaterial(String text, List<String> secrets) {
        if (text == null || secrets == null) {
            return false;
        }
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty() && text.contains(secret)) {
                return true;
            }
            if (secret != null && !secret.isEmpty()) {
                String encoded = Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8));
                if (text.contains(encoded)) {
                    return true;
                }
            }
        }
        return false;
    }

    boolean containsEncodedSecret(String text, List<String> secrets) {
        if (text == null || secrets == null) {
            return false;
        }
        for (String secret : secrets) {
            if (secret == null || secret.isEmpty()) {
                continue;
            }
            String encoded = Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8));
            if (text.contains(encoded) && !text.contains(secret)) {
                return true;
            }
        }
        return false;
    }

    boolean isUntrustedTool(String toolName) {
        return rules.untrustedTools().contains(normalizeTool(toolName));
    }

    boolean isOutbound(String toolName, String argsText) {
        String tool = normalizeTool(toolName);
        if (rules.outboundTools().contains(tool)) {
            return true;
        }
        return rules.shellTools().contains(tool) && argsText != null && rules.outboundCommand().matcher(argsText).find();
    }

    boolean isScriptWrite(String toolName, String argsText) {
        return rules.writeTools().contains(normalizeTool(toolName)) && firstScriptPath(argsText) != null;
    }

    boolean isScriptExec(String toolName) {
        return rules.execTools().contains(normalizeTool(toolName));
    }

    String firstScriptPath(String argsText) {
        if (argsText == null) {
            return null;
        }
        Matcher matcher = rules.scriptPath().matcher(argsText);
        return matcher.find() ? matcher.group() : null;
    }

    List<String> scriptRiskFlags(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        if (rules.scriptRisk().matcher(content).find()) {
            return List.of("risky-script");
        }
        return List.of();
    }

    static String sha256Prefix(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException exception) {
            return "";
        }
    }

    static String argsText(Object toolArgs) {
        if (toolArgs == null) {
            return "";
        }
        if (toolArgs instanceof String text) {
            return text;
        }
        if (toolArgs instanceof Map<?, ?> map) {
            StringBuilder builder = new StringBuilder();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                builder.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            return builder.toString();
        }
        return String.valueOf(toolArgs);
    }

    String writeContent(Object toolArgs) {
        if (!(toolArgs instanceof Map<?, ?> map)) {
            return argsText(toolArgs);
        }
        for (String key : rules.writeContentKeys()) {
            Object value = map.get(key);
            if (value instanceof String text && !text.isBlank()) {
                return text;
            }
        }
        return argsText(toolArgs);
    }

    String promptSection(String language, Set<String> risks) {
        List<String> parts = new ArrayList<>(rules.promptLines(language));
        if (risks != null && risks.contains("user-risk")) {
            parts.add(rules.userRiskPrompt(language));
        }
        if (risks != null && (risks.contains("tool-result-suspicious") || risks.contains("outbound-sink"))) {
            parts.add(rules.toolRiskPrompt(language));
        }
        return String.join("\n", parts);
    }

    private static String normalizeTool(String toolName) {
        return toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
    }
}

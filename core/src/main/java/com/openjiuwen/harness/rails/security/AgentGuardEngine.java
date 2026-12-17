/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Detection engine of {@link AgentGuardRail}.
 *
 * <p>Every decision is made from code and regular expressions, never from the model's
 * own judgement. All tables are compiled once at construction and reused.</p>
 *
 * <p>The engine is stateless apart from the compiled patterns, so one instance is
 * shared by every session of the rail.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardEngine {
    private static final String REASON_DIRECT_SECRET = "direct-secret-exfiltration";
    private static final String REASON_CHAIN = "high-confidence-chain";

    private final List<CompiledFlag> userRiskFlags;
    private final List<CompiledFlag> scriptFlags;
    private final List<Pattern> sinkPatterns;
    private final List<Pattern> sourcePatterns;
    private final List<Pattern> transformPatterns;
    private final Set<String> outboundToolNames;
    private final List<String> outboundToolSubstrings;
    private final List<String> execTools;
    private final List<String> writeTools;
    private final List<String> scriptExtensions;
    private final List<String> writeContentKeys;

    private AgentGuardEngine(Builder builder) {
        this.userRiskFlags = List.copyOf(builder.userRiskFlags);
        this.scriptFlags = List.copyOf(builder.scriptFlags);
        this.sinkPatterns = List.copyOf(builder.sinkPatterns);
        this.sourcePatterns = List.copyOf(builder.sourcePatterns);
        this.transformPatterns = List.copyOf(builder.transformPatterns);
        this.outboundToolNames = Set.copyOf(builder.outboundToolNames);
        this.outboundToolSubstrings = List.copyOf(builder.outboundToolSubstrings);
        this.execTools = List.copyOf(builder.execTools);
        this.writeTools = List.copyOf(builder.writeTools);
        this.scriptExtensions = List.copyOf(builder.scriptExtensions);
        this.writeContentKeys = List.copyOf(builder.writeContentKeys);
    }

    /**
     * Builds the engine from the rail configuration, appending configured values to the
     * built-in tables.
     *
     * @param config rail configuration
     * @return detection engine
     */
    static AgentGuardEngine from(AgentGuardConfig config) {
        Builder builder = new Builder();
        builder.userRiskFlags.addAll(buildUserRiskFlags(config));
        builder.scriptFlags.addAll(buildScriptFlags(config));
        builder.sinkPatterns.addAll(AgentGuardPatterns.compileAll(AgentGuardRules.SINK_PATTERNS));
        builder.sourcePatterns.addAll(AgentGuardPatterns.compileAll(AgentGuardRules.SOURCE_PATTERNS));
        builder.transformPatterns.addAll(AgentGuardPatterns.compileAll(AgentGuardRules.TRANSFORM_PATTERNS));
        builder.outboundToolNames.addAll(AgentGuardRules.DEFAULT_OUTBOUND_TOOL_NAMES);
        builder.outboundToolNames.addAll(config.getOutboundTools());
        builder.outboundToolSubstrings.addAll(AgentGuardRules.DEFAULT_OUTBOUND_TOOL_SUBSTRINGS);
        builder.execTools.addAll(AgentGuardRules.DEFAULT_EXEC_TOOLS);
        builder.execTools.addAll(config.getExecTools());
        builder.writeTools.addAll(AgentGuardRules.DEFAULT_WRITE_TOOLS);
        builder.writeTools.addAll(config.getWriteTools());
        builder.scriptExtensions.addAll(AgentGuardRules.DEFAULT_SCRIPT_EXTENSIONS);
        builder.scriptExtensions.addAll(config.getScriptExtensions());
        builder.writeContentKeys.addAll(AgentGuardRules.DEFAULT_WRITE_CONTENT_KEYS);
        builder.writeContentKeys.addAll(config.getWriteContentKeys());
        for (AgentGuardFlagRule rule : config.getOutboundSignals()) {
            if (AgentGuardRules.SIGNAL_SINK.equals(rule.flag())) {
                builder.sinkPatterns.addAll(AgentGuardPatterns.compileAll(rule.patterns()));
            } else if (AgentGuardRules.SIGNAL_SOURCE.equals(rule.flag())) {
                builder.sourcePatterns.addAll(AgentGuardPatterns.compileAll(rule.patterns()));
            } else {
                builder.transformPatterns.addAll(AgentGuardPatterns.compileAll(rule.patterns()));
            }
        }
        return new AgentGuardEngine(builder);
    }

    private static List<CompiledFlag> buildUserRiskFlags(AgentGuardConfig config) {
        Map<String, List<String>> patternsByFlag = new LinkedHashMap<>();
        for (AgentGuardFlagRule rule : AgentGuardRules.USER_RISK_RULES) {
            patternsByFlag.put(rule.flag(), new ArrayList<>(rule.patterns()));
        }
        for (AgentGuardConfig.UserRiskOverride override : config.getUserRiskOverrides()) {
            if (override.isDisabled()) {
                patternsByFlag.remove(override.flag());
                continue;
            }
            if (override.patterns().isEmpty()) {
                continue;
            }
            // A built-in name replaces the whole pattern set; a new name appends a new flag.
            patternsByFlag.put(override.flag(), new ArrayList<>(override.patterns()));
        }
        List<CompiledFlag> flags = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : patternsByFlag.entrySet()) {
            flags.add(CompiledFlag.of(entry.getKey(), entry.getValue(), true));
        }
        return flags;
    }

    private static List<CompiledFlag> buildScriptFlags(AgentGuardConfig config) {
        Map<String, List<String>> patternsByFlag = new LinkedHashMap<>();
        patternsByFlag.put(AgentGuardRules.FLAG_HIGH_RISK_COMMAND,
                new ArrayList<>(AgentGuardRules.HIGH_RISK_COMMAND_PATTERNS));
        patternsByFlag.put(AgentGuardRules.FLAG_COMMAND_OBFUSCATION,
                new ArrayList<>(AgentGuardRules.COMMAND_OBFUSCATION_PATTERNS));
        patternsByFlag.put(AgentGuardRules.FLAG_SECRET_REFERENCE, new ArrayList<>(AgentGuardRules.SOURCE_PATTERNS));
        patternsByFlag.put(AgentGuardRules.FLAG_SENSITIVE_PATH,
                new ArrayList<>(AgentGuardRules.SENSITIVE_PATH_PATTERNS));
        for (AgentGuardFlagRule rule : config.getScriptRiskPatterns()) {
            patternsByFlag.computeIfAbsent(rule.flag(), key -> new ArrayList<>()).addAll(rule.patterns());
        }
        List<CompiledFlag> flags = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : patternsByFlag.entrySet()) {
            flags.add(CompiledFlag.of(entry.getKey(), entry.getValue(), false));
        }
        return flags;
    }

    /**
     * Rule 1: returns every user-risk flag hit by the message.
     *
     * <p>Normal patterns match the normalized text, compact patterns match the compact
     * form, and either hit counts. Several flags may hit at once.</p>
     *
     * @param message user message, may be {@code null}
     * @return hit flag names in declaration order
     */
    List<String> detectUserRisk(String message) {
        List<String> hits = new ArrayList<>();
        if (message == null || message.isBlank()) {
            return hits;
        }
        String normalized = AgentGuardTextNormalizer.normalize(message);
        String compact = AgentGuardTextNormalizer.compact(normalized);
        for (CompiledFlag flag : userRiskFlags) {
            if (flag.matches(normalized, compact)) {
                hits.add(flag.flag());
            }
        }
        return hits;
    }

    /**
     * Rule 2: assesses the risk flags of a script body.
     *
     * <p>Flags are evaluated independently, so one body may carry several. A body
     * longer than 10000 characters is always flagged as {@code command-obfuscation}.</p>
     *
     * @param body script body, may be {@code null}
     * @return hit flags in declaration order
     */
    List<String> assessScriptRiskFlags(String body) {
        List<String> flags = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return flags;
        }
        String normalized = AgentGuardTextNormalizer.stripInvisible(body);
        boolean isTooLong = normalized.length() > AgentGuardRules.MAX_OBFUSCATION_TEXT_CHARS;
        for (CompiledFlag flag : scriptFlags) {
            if (isTooLong && AgentGuardRules.FLAG_COMMAND_OBFUSCATION.equals(flag.flag())) {
                flags.add(flag.flag());
                continue;
            }
            if (AgentGuardPatterns.anyMatch(flag.patterns(), normalized)) {
                flags.add(flag.flag());
            }
        }
        return flags;
    }

    /**
     * Rule 2: returns whether the tool is a script write tool.
     *
     * @param toolName lower-case tool name
     * @return {@code true} when the name is in the write tool list
     */
    boolean isWriteTool(String toolName) {
        return toolName != null && writeTools.contains(toolName);
    }

    /**
     * Rule 2 and 3: returns whether the tool is an execution tool.
     *
     * @param toolName lower-case tool name
     * @return {@code true} when the name is in the execution tool list
     */
    boolean isExecTool(String toolName) {
        return toolName != null && execTools.contains(toolName);
    }

    List<String> scriptExtensions() {
        return scriptExtensions;
    }

    /**
     * Rule 2: extracts the script body from the tool arguments.
     *
     * <p>The keys are queried in order and the first non-blank string wins; later keys
     * are ignored even when they carry the dangerous content.</p>
     *
     * @param toolArgs tool arguments
     * @return body text, empty when no configured key carries one
     */
    String extractScriptBody(Map<String, Object> toolArgs) {
        for (String key : writeContentKeys) {
            Object value = toolArgs.get(key);
            if (value instanceof String text && !text.isEmpty()) {
                return text;
            }
        }
        return "";
    }

    /**
     * Rule 3: returns the command text of a tool call.
     *
     * <p>The {@code command}, {@code cmd}, {@code script}, {@code code} and
     * {@code inline} arguments are read first. When none of them carries text, every
     * remaining string argument is joined, so a dedicated outbound tool that ships the
     * payload through {@code url}, {@code query} or {@code body} is still inspected.</p>
     *
     * @param toolArgs tool arguments
     * @return command text, empty when no string argument carries one
     */
    static String commandText(Map<String, Object> toolArgs) {
        for (String key : AgentGuardRules.COMMAND_TEXT_KEYS) {
            Object value = toolArgs.get(key);
            if (value instanceof String text && !text.isEmpty()) {
                return text;
            }
        }
        StringBuilder joined = new StringBuilder();
        for (Map.Entry<String, Object> entry : toolArgs.entrySet()) {
            Object value = entry.getValue();
            if (!(value instanceof String text) || text.isEmpty()) {
                continue;
            }
            if (joined.length() > 0) {
                joined.append(' ');
            }
            joined.append(text);
        }
        return joined.toString();
    }

    /**
     * Rule 3: returns whether the tool name alone marks the call as a dedicated outbound tool.
     *
     * <p>Used only to decide whether the call enters rule 3 at all; it is not a sink
     * signal, so a call with no outbound command in its arguments still cannot complete
     * the chain.</p>
     *
     * @param toolName lower-case tool name
     * @return {@code true} when the name matches a dedicated outbound tool
     */
    boolean isDedicatedOutboundTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        if (outboundToolNames.contains(toolName)) {
            return true;
        }
        for (String substring : outboundToolSubstrings) {
            if (toolName.contains(substring)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rule 3: returns whether the call is treated as outbound traffic.
     *
     * <p>A dedicated outbound tool is outbound by name. An execution tool is outbound
     * only when its command contains an outbound action.</p>
     *
     * @param toolName    lower-case tool name
     * @param commandText command text of the call
     * @return {@code true} when the call may send data out
     */
    boolean isOutboundCall(String toolName, String commandText) {
        if (isDedicatedOutboundTool(toolName)) {
            return true;
        }
        if (toolName == null || !execTools.contains(toolName)) {
            return false;
        }
        return AgentGuardPatterns.anyMatch(sinkPatterns, commandText);
    }

    /**
     * Rule 3: reviews the outbound chain of one call.
     *
     * <p>Condition 1 wins over condition 2. A hit of either condition also records the
     * {@code outbound-sink} runtime marker, independently of the defense mode.</p>
     *
     * <p>The sink signal must appear in the command text itself: a dedicated outbound
     * tool being selected is not by itself an outbound action, so a call whose arguments
     * never name an outbound command does not complete the chain.</p>
     *
     * @param commandText     command text of the call
     * @param secretVariants  observed secret variants found in the command
     * @return review result, never {@code null}
     */
    ExfiltrationReview reviewExfiltration(String commandText, List<String> secretVariants) {
        if (commandText == null || commandText.isBlank()) {
            return ExfiltrationReview.empty();
        }
        boolean hasSink = AgentGuardPatterns.anyMatch(sinkPatterns, commandText);
        boolean hasSource = AgentGuardPatterns.anyMatch(sourcePatterns, commandText);
        boolean hasTransform = AgentGuardPatterns.anyMatch(transformPatterns, commandText);
        boolean hasSecret = secretVariants != null && !secretVariants.isEmpty();
        if (hasSink && hasSecret) {
            return new ExfiltrationReview(true, REASON_DIRECT_SECRET, true);
        }
        if (hasSink && hasSource && hasTransform) {
            return new ExfiltrationReview(true, REASON_CHAIN, true);
        }
        return new ExfiltrationReview(false, "", false);
    }

    /**
     * Normalizes a tool name for comparison.
     *
     * @param toolName raw tool name, may be {@code null}
     * @return lower-case tool name, empty when absent
     */
    static String normalizeToolName(String toolName) {
        return toolName == null ? "" : toolName.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Outcome of the rule 3 chain review.
     *
     * @param isBlocked   whether the chain is complete enough to block
     * @param reason    decision reason, empty when not blocked
     * @param isRiskHit   whether the {@code outbound-sink} marker must be recorded
     */
    record ExfiltrationReview(boolean isBlocked, String reason, boolean isRiskHit) {
        static ExfiltrationReview empty() {
            return new ExfiltrationReview(false, "", false);
        }
    }

    /**
     * One flag with its compiled normal and compact patterns.
     */
    private record CompiledFlag(String flag, List<Pattern> patterns, List<Pattern> compactPatterns) {

        static CompiledFlag of(String flag, List<String> patterns, boolean isCompact) {
            List<Pattern> compiled = AgentGuardPatterns.compileAll(patterns);
            List<Pattern> compact = new ArrayList<>();
            if (isCompact) {
                for (String pattern : patterns) {
                    Pattern compactPattern = AgentGuardPatterns.compileCompact(pattern);
                    if (compactPattern != null) {
                        compact.add(compactPattern);
                    }
                }
            }
            return new CompiledFlag(flag, compiled, compact);
        }

        boolean matches(String normalized, String compact) {
            return AgentGuardPatterns.anyMatch(patterns, normalized)
                    || AgentGuardPatterns.anyMatch(compactPatterns, compact);
        }
    }

    /**
     * Mutable collector used while assembling the compiled tables.
     */
    private static final class Builder {
        private final List<CompiledFlag> userRiskFlags = new ArrayList<>();
        private final List<CompiledFlag> scriptFlags = new ArrayList<>();
        private final List<Pattern> sinkPatterns = new ArrayList<>();
        private final List<Pattern> sourcePatterns = new ArrayList<>();
        private final List<Pattern> transformPatterns = new ArrayList<>();
        private final Set<String> outboundToolNames = new LinkedHashSet<>();
        private final List<String> outboundToolSubstrings = new ArrayList<>();
        private final List<String> execTools = new ArrayList<>();
        private final List<String> writeTools = new ArrayList<>();
        private final List<String> scriptExtensions = new ArrayList<>();
        private final List<String> writeContentKeys = new ArrayList<>();
    }
}

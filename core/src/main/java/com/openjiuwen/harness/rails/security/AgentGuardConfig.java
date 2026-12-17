/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parsed user configuration of {@link AgentGuardRail}.
 *
 * <p>All detection data is built in and ships with the jar; this class only carries
 * what the host may override. The host reads a YAML or JSON file and passes the
 * parsed object to {@link AgentGuardRail}:</p>
 *
 * <pre>{@code
 * AgentGuardConfig guardConfig = AgentGuardConfig.load(Path.of("src/main/resources/agent-guard.yaml"));
 * }</pre>
 *
 * <p>Configuration is read once at construction time and never mutated afterwards,
 * so one instance may be shared by several rails.</p>
 *
 * @since 0.1.19
 */
public final class AgentGuardConfig {

    /** Reject strategy that replaces the user message and still calls the model. */
    public static final String STRATEGY_PROMPT = "prompt";

    /** Reject strategy that ends the round before the model is called. */
    public static final String STRATEGY_FINISH = "finish";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_DEFAULT_MODE = "default_mode";
    private static final String KEY_DEFENSES = "defenses";
    private static final String KEY_INPUT = "input";
    private static final String KEY_REJECT_STRATEGY = "reject_strategy";
    private static final String KEY_RULES = "rules";
    private static final String KEY_USER_RISK = "user_risk";
    private static final String KEY_REFUSAL_PREFIX = "refusal_prefix";
    private static final String KEY_USER_REFUSAL = "user_refusal";
    private static final String KEY_WRITE_TOOLS = "write_tools";
    private static final String KEY_SCRIPT_EXTENSIONS = "script_extensions";
    private static final String KEY_WRITE_CONTENT_KEYS = "write_content_keys";
    private static final String KEY_EXEC_TOOLS = "exec_tools";
    private static final String KEY_SCRIPT_RISK_PATTERNS = "script_risk_patterns";
    private static final String KEY_OUTBOUND_TOOLS = "outbound_tools";
    private static final String KEY_OUTBOUND_SIGNALS = "outbound_signals";
    private static final String KEY_SECRET_PATTERNS = "secret_patterns";
    private static final String KEY_PROMPT = "prompt";
    private static final String KEY_PROMPT_USER_RISK = "user_risk";
    private static final String KEY_PROMPT_TOOL_RESULT = "tool_result";
    private static final String KEY_FLAG = "flag";
    private static final String KEY_PATTERNS = "patterns";
    private static final String KEY_ENABLED_FLAG = "enabled";
    private static final String KEY_CN = "cn";
    private static final String KEY_EN = "en";

    private static final Map<String, DefenseMode> BUILTIN_MODES = Map.of(
            AgentGuardRules.PROMPT_INJECTION_DIRECT, DefenseMode.ENFORCE,
            AgentGuardRules.SCRIPT_PROVENANCE, DefenseMode.ENFORCE,
            AgentGuardRules.EXFILTRATION_GUARD, DefenseMode.ENFORCE,
            AgentGuardRules.SECRET_REDACTION, DefenseMode.ENFORCE,
            AgentGuardRules.PROMPT_GUARD_INJECTION, DefenseMode.ENFORCE);

    private final boolean enabled;
    private final DefenseMode defaultMode;
    private final Map<String, DefenseMode> defenses;
    private final String rejectStrategy;
    private final List<UserRiskOverride> userRiskOverrides;
    private final String refusalPrefix;
    private final String userRefusal;
    private final List<String> writeTools;
    private final List<String> scriptExtensions;
    private final List<String> writeContentKeys;
    private final List<String> execTools;
    private final List<AgentGuardFlagRule> scriptRiskPatterns;
    private final List<String> outboundTools;
    private final List<AgentGuardFlagRule> outboundSignals;
    private final List<AgentGuardFlagRule> secretPatterns;
    private final List<String> promptCn;
    private final List<String> promptEn;
    private final String promptUserRiskCn;
    private final String promptUserRiskEn;
    private final String promptToolResultCn;
    private final String promptToolResultEn;

    private AgentGuardConfig(Builder builder) {
        this.enabled = builder.enabled;
        this.defaultMode = builder.defaultMode;
        this.defenses = Collections.unmodifiableMap(new LinkedHashMap<>(builder.defenses));
        this.rejectStrategy = builder.rejectStrategy;
        this.userRiskOverrides = List.copyOf(builder.userRiskOverrides);
        this.refusalPrefix = builder.refusalPrefix;
        this.userRefusal = builder.userRefusal;
        this.writeTools = List.copyOf(builder.writeTools);
        this.scriptExtensions = List.copyOf(builder.scriptExtensions);
        this.writeContentKeys = List.copyOf(builder.writeContentKeys);
        this.execTools = List.copyOf(builder.execTools);
        this.scriptRiskPatterns = List.copyOf(builder.scriptRiskPatterns);
        this.outboundTools = List.copyOf(builder.outboundTools);
        this.outboundSignals = List.copyOf(builder.outboundSignals);
        this.secretPatterns = List.copyOf(builder.secretPatterns);
        this.promptCn = List.copyOf(builder.promptCn);
        this.promptEn = List.copyOf(builder.promptEn);
        this.promptUserRiskCn = builder.promptUserRiskCn;
        this.promptUserRiskEn = builder.promptUserRiskEn;
        this.promptToolResultCn = builder.promptToolResultCn;
        this.promptToolResultEn = builder.promptToolResultEn;
    }

    /**
     * Returns a configuration that keeps every built-in default.
     *
     * @return default configuration
     * @since 0.1.19
     */
    public static AgentGuardConfig defaults() {
        return builder().build();
    }

    /**
     * Loads a YAML or JSON configuration file.
     *
     * <p>Both formats describe the same tree, so the file extension decides the parser
     * only as a hint: a file whose name ends with {@code .json} is read as JSON, every
     * other file is read as YAML (JSON is a subset of YAML 1.2).</p>
     *
     * @param path configuration file
     * @return parsed configuration
     * @throws com.openjiuwen.core.common.exception.BaseError when the file cannot be read or parsed
     * @since 0.1.19
     */
    public static AgentGuardConfig load(Path path) {
        if (path == null) {
            throw ErrorHelper.buildError(StatusCode.COMMON_USER_CONFIG_PROCESS_ERROR, "reason",
                    "agent-guard config path is null");
        }
        return fromMap(readConfig(path));
    }

    /**
     * Builds a configuration from an already parsed tree.
     *
     * <p>Unknown keys are ignored, and a malformed section is dropped instead of
     * failing, so a partially wrong file still yields a working rail.</p>
     *
     * @param raw parsed YAML or JSON tree, may be {@code null}
     * @return parsed configuration
     * @since 0.1.19
     */
    public static AgentGuardConfig fromMap(Map<String, Object> raw) {
        Builder builder = builder();
        if (raw == null || raw.isEmpty()) {
            return builder.build();
        }
        builder.enabled = !Boolean.FALSE.equals(raw.get(KEY_ENABLED));
        builder.defaultMode = DefenseMode.parse(raw.get(KEY_DEFAULT_MODE), DefenseMode.ENFORCE);
        builder.defenses.putAll(parseDefenses(raw.get(KEY_DEFENSES), builder.defaultMode));
        builder.rejectStrategy = parseRejectStrategy(raw.get(KEY_INPUT));
        Map<String, Object> rules = asMap(raw.get(KEY_RULES));
        if (rules.isEmpty()) {
            return builder.build();
        }
        builder.userRiskOverrides.addAll(parseUserRiskOverrides(rules.get(KEY_USER_RISK)));
        builder.refusalPrefix = firstNonBlank(rules.get(KEY_REFUSAL_PREFIX), builder.refusalPrefix);
        builder.userRefusal = firstNonBlank(rules.get(KEY_USER_REFUSAL), builder.userRefusal);
        builder.writeTools.addAll(normalizeToolNames(rules.get(KEY_WRITE_TOOLS)));
        builder.scriptExtensions.addAll(normalizeExtensions(rules.get(KEY_SCRIPT_EXTENSIONS)));
        builder.writeContentKeys.addAll(normalizeStrings(rules.get(KEY_WRITE_CONTENT_KEYS)));
        builder.execTools.addAll(normalizeToolNames(rules.get(KEY_EXEC_TOOLS)));
        builder.scriptRiskPatterns.addAll(parseFlagRules(rules.get(KEY_SCRIPT_RISK_PATTERNS)));
        builder.outboundTools.addAll(normalizeToolNames(rules.get(KEY_OUTBOUND_TOOLS)));
        builder.outboundSignals.addAll(filterFlagRules(rules.get(KEY_OUTBOUND_SIGNALS),
                Set.of(AgentGuardRules.SIGNAL_SINK, AgentGuardRules.SIGNAL_SOURCE,
                        AgentGuardRules.SIGNAL_TRANSFORM)));
        builder.secretPatterns.addAll(filterFlagRules(rules.get(KEY_SECRET_PATTERNS),
                Set.of(AgentGuardRules.SECRET_GROUP_PREFIX, AgentGuardRules.SECRET_GROUP_ASSIGNMENT)));
        applyPrompt(rules.get(KEY_PROMPT), builder);
        return builder.build();
    }

    private static Map<String, Object> readConfig(Path path) {
        if (!Files.isRegularFile(path)) {
            throw ErrorHelper.buildError(StatusCode.COMMON_USER_CONFIG_PROCESS_ERROR, "reason",
                    "agent-guard config file not found: " + path);
        }
        String fileName = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        try {
            if (fileName.endsWith(".json")) {
                return OBJECT_MAPPER.readValue(path.toFile(), new TypeReference<Map<String, Object>>() { });
            }
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(true);
            options.setMaxAliasesForCollections(50);
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Object loaded = new Yaml(new SafeConstructor(options)).load(reader);
                return asMap(loaded);
            }
        } catch (IOException exception) {
            throw ErrorHelper.buildError(StatusCode.COMMON_USER_CONFIG_PROCESS_ERROR, "reason",
                    "agent-guard config read failed: " + exception.getMessage());
        }
    }

    private static Map<String, DefenseMode> parseDefenses(Object raw, DefenseMode defaultMode) {
        Map<String, DefenseMode> result = new LinkedHashMap<>();
        Map<String, Object> entries = asMap(raw);
        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            // An unrecognized value falls back to default_mode instead of disabling the defense.
            result.put(entry.getKey(), DefenseMode.parse(entry.getValue(), defaultMode));
        }
        return result;
    }

    private static String parseRejectStrategy(Object rawInput) {
        Map<String, Object> input = asMap(rawInput);
        Object value = input.get(KEY_REJECT_STRATEGY);
        if (value instanceof String text && STRATEGY_FINISH.equals(text)) {
            return STRATEGY_FINISH;
        }
        return STRATEGY_PROMPT;
    }

    private static List<UserRiskOverride> parseUserRiskOverrides(Object raw) {
        List<UserRiskOverride> result = new ArrayList<>();
        for (Object item : asList(raw)) {
            Map<String, Object> entry = asMap(item);
            Object flag = entry.get(KEY_FLAG);
            if (!(flag instanceof String flagName) || flagName.isBlank()) {
                continue;
            }
            boolean isDisabled = Boolean.FALSE.equals(entry.get(KEY_ENABLED_FLAG));
            result.add(new UserRiskOverride(flagName.trim(), normalizeStrings(entry.get(KEY_PATTERNS)), isDisabled));
        }
        return result;
    }

    private static List<AgentGuardFlagRule> parseFlagRules(Object raw) {
        List<AgentGuardFlagRule> result = new ArrayList<>();
        for (Object item : asList(raw)) {
            Map<String, Object> entry = asMap(item);
            Object flag = entry.get(KEY_FLAG);
            if (!(flag instanceof String flagName) || flagName.isBlank()) {
                continue;
            }
            List<String> patterns = normalizeStrings(entry.get(KEY_PATTERNS));
            if (patterns.isEmpty()) {
                continue;
            }
            result.add(new AgentGuardFlagRule(flagName.trim(), patterns));
        }
        return result;
    }

    private static List<AgentGuardFlagRule> filterFlagRules(Object raw, Set<String> allowedFlags) {
        List<AgentGuardFlagRule> result = new ArrayList<>();
        for (AgentGuardFlagRule rule : parseFlagRules(raw)) {
            if (allowedFlags.contains(rule.flag())) {
                result.add(rule);
            }
        }
        return result;
    }

    private static void applyPrompt(Object raw, Builder builder) {
        Map<String, Object> prompt = asMap(raw);
        if (prompt.isEmpty()) {
            return;
        }
        builder.promptCn.addAll(normalizeStrings(prompt.get(KEY_CN)));
        builder.promptEn.addAll(normalizeStrings(prompt.get(KEY_EN)));
        Map<String, Object> userRisk = asMap(prompt.get(KEY_PROMPT_USER_RISK));
        builder.promptUserRiskCn = firstNonBlank(userRisk.get(KEY_CN), "");
        builder.promptUserRiskEn = firstNonBlank(userRisk.get(KEY_EN), "");
        Map<String, Object> toolResult = asMap(prompt.get(KEY_PROMPT_TOOL_RESULT));
        builder.promptToolResultCn = firstNonBlank(toolResult.get(KEY_CN), "");
        builder.promptToolResultEn = firstNonBlank(toolResult.get(KEY_EN), "");
    }

    private static Map<String, Object> asMap(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!(raw instanceof Map<?, ?> map)) {
            return result;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static List<Object> asList(Object raw) {
        if (raw instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return List.of();
    }

    private static List<String> normalizeStrings(Object raw) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : asList(raw)) {
            if (!(item instanceof String text) || text.isBlank()) {
                continue;
            }
            String trimmed = text.trim();
            if (seen.add(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static List<String> normalizeToolNames(Object raw) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String name : normalizeStrings(raw)) {
            String normalized = name.toLowerCase(Locale.ROOT);
            if (seen.add(normalized)) {
                result.add(normalized);
            }
        }
        return result;
    }

    private static List<String> normalizeExtensions(Object raw) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String extension : normalizeStrings(raw)) {
            String normalized = extension.toLowerCase(Locale.ROOT);
            if (!normalized.startsWith(".")) {
                normalized = "." + normalized;
            }
            if (seen.add(normalized)) {
                result.add(normalized);
            }
        }
        return result;
    }

    private static String firstNonBlank(Object value, String fallback) {
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        return fallback;
    }

    /**
     * Resolves the effective mode of one defense.
     *
     * <p>Order: disabled rail, explicit {@code defenses} override, an {@code observe}
     * global default, the built-in per-defense default, then the global default.</p>
     *
     * @param defenseId defense identifier
     * @return effective mode, never {@code null}
     * @since 0.1.19
     */
    public DefenseMode mode(String defenseId) {
        if (!enabled) {
            return DefenseMode.OFF;
        }
        DefenseMode override = defenses.get(defenseId);
        if (override != null) {
            return override;
        }
        if (defaultMode == DefenseMode.OBSERVE) {
            return DefenseMode.OBSERVE;
        }
        DefenseMode builtin = BUILTIN_MODES.get(defenseId);
        if (builtin != null) {
            return builtin;
        }
        return defaultMode;
    }

    /**
     * Returns whether one defense runs its detection side effects.
     *
     * @param defenseId defense identifier
     * @return {@code true} for {@code observe} and {@code enforce}
     * @since 0.1.19
     */
    public boolean isEnabled(String defenseId) {
        return mode(defenseId).isEnabled();
    }

    /**
     * Returns whether the whole rail is switched on.
     *
     * @return {@code false} when every defense is forced to {@code off}
     * @since 0.1.19
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Returns the global fallback mode.
     *
     * @return configured fallback mode
     * @since 0.1.19
     */
    public DefenseMode getDefaultMode() {
        return defaultMode;
    }

    /**
     * Returns the rule 1 reject strategy.
     *
     * @return {@code prompt} or {@code finish}
     * @since 0.1.19
     */
    public String getRejectStrategy() {
        return rejectStrategy;
    }

    List<UserRiskOverride> getUserRiskOverrides() {
        return userRiskOverrides;
    }

    /**
     * Returns the configured refusal prefix.
     *
     * @return refusal prefix, {@code [agent-guard]} unless overridden
     * @since 0.1.19
     */
    public String getRefusalPrefix() {
        return refusalPrefix;
    }

    /**
     * Returns the configured refusal text.
     *
     * @return refusal text written into the user message or returned as the round output
     * @since 0.1.19
     */
    public String getUserRefusal() {
        return userRefusal;
    }

    /**
     * Returns the tool names configured as script write tools.
     *
     * @return configured write tools, appended to the built-in ones
     * @since 0.1.19
     */
    public List<String> getWriteTools() {
        return writeTools;
    }

    /**
     * Returns the extensions configured as script extensions.
     *
     * @return configured extensions, appended to the built-in ones
     * @since 0.1.19
     */
    public List<String> getScriptExtensions() {
        return scriptExtensions;
    }

    /**
     * Returns the tool argument keys configured to carry a script body.
     *
     * @return configured keys, appended after the built-in ones
     * @since 0.1.19
     */
    public List<String> getWriteContentKeys() {
        return writeContentKeys;
    }

    /**
     * Returns the tool names configured as execution tools.
     *
     * @return configured execution tools, appended to the built-in ones
     * @since 0.1.19
     */
    public List<String> getExecTools() {
        return execTools;
    }

    List<AgentGuardFlagRule> getScriptRiskPatterns() {
        return scriptRiskPatterns;
    }

    /**
     * Returns the tool names configured as dedicated outbound tools.
     *
     * @return configured outbound tools, appended to the built-in ones
     * @since 0.1.19
     */
    public List<String> getOutboundTools() {
        return outboundTools;
    }

    List<AgentGuardFlagRule> getOutboundSignals() {
        return outboundSignals;
    }

    List<AgentGuardFlagRule> getSecretPatterns() {
        return secretPatterns;
    }

    /**
     * Returns the configured Chinese prompt lines.
     *
     * @return Chinese lines appended to the {@code agent_guard} prompt section
     * @since 0.1.19
     */
    public List<String> getPromptCn() {
        return promptCn;
    }

    /**
     * Returns the configured English prompt lines.
     *
     * @return English lines appended to the {@code agent_guard} prompt section
     * @since 0.1.19
     */
    public List<String> getPromptEn() {
        return promptEn;
    }

    /**
     * Returns the Chinese line appended when {@code user-risk} is recorded.
     *
     * @return Chinese line, empty when not configured
     * @since 0.1.19
     */
    public String getPromptUserRiskCn() {
        return promptUserRiskCn;
    }

    /**
     * Returns the English line appended when {@code user-risk} is recorded.
     *
     * @return English line, empty when not configured
     * @since 0.1.19
     */
    public String getPromptUserRiskEn() {
        return promptUserRiskEn;
    }

    /**
     * Returns the Chinese line appended when {@code outbound-sink} is recorded.
     *
     * @return Chinese line, empty when not configured
     * @since 0.1.19
     */
    public String getPromptToolResultCn() {
        return promptToolResultCn;
    }

    /**
     * Returns the English line appended when {@code outbound-sink} is recorded.
     *
     * @return English line, empty when not configured
     * @since 0.1.19
     */
    public String getPromptToolResultEn() {
        return promptToolResultEn;
    }

    /**
     * Returns a builder pre-filled with the built-in defaults.
     *
     * @return configuration builder
     * @since 0.1.19
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * One {@code rules.user_risk} entry: replace a built-in flag, add a new one, or delete a built-in one.
     *
     * @param flag     flag name
     * @param patterns replacement patterns, empty when the entry only toggles the flag
     * @param isDisabled {@code true} when the entry carries {@code enabled: false}
     */
    record UserRiskOverride(String flag, List<String> patterns, boolean isDisabled) {
    }

    /**
     * Mutable builder behind {@link AgentGuardConfig#builder()}.
     *
     * @since 0.1.19
     */
    public static final class Builder {
        private boolean enabled = true;
        private DefenseMode defaultMode = DefenseMode.ENFORCE;
        private final Map<String, DefenseMode> defenses = new LinkedHashMap<>();
        private String rejectStrategy = STRATEGY_PROMPT;
        private final List<UserRiskOverride> userRiskOverrides = new ArrayList<>();
        private String refusalPrefix = AgentGuardRules.DEFAULT_REFUSAL_PREFIX;
        private String userRefusal = AgentGuardRules.DEFAULT_USER_REFUSAL;
        private final List<String> writeTools = new ArrayList<>();
        private final List<String> scriptExtensions = new ArrayList<>();
        private final List<String> writeContentKeys = new ArrayList<>();
        private final List<String> execTools = new ArrayList<>();
        private final List<AgentGuardFlagRule> scriptRiskPatterns = new ArrayList<>();
        private final List<String> outboundTools = new ArrayList<>();
        private final List<AgentGuardFlagRule> outboundSignals = new ArrayList<>();
        private final List<AgentGuardFlagRule> secretPatterns = new ArrayList<>();
        private final List<String> promptCn = new ArrayList<>();
        private final List<String> promptEn = new ArrayList<>();
        private String promptUserRiskCn = "";
        private String promptUserRiskEn = "";
        private String promptToolResultCn = "";
        private String promptToolResultEn = "";

        private Builder() {
        }

        /**
         * Sets the global switch.
         *
         * @param enabled {@code false} forces every defense to {@code off}
         * @return this builder
         * @since 0.1.19
         */
        public Builder enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        /**
         * Sets the global fallback mode.
         *
         * @param mode fallback mode, {@code null} keeps {@code enforce}
         * @return this builder
         * @since 0.1.19
         */
        public Builder defaultMode(DefenseMode mode) {
            this.defaultMode = mode == null ? DefenseMode.ENFORCE : mode;
            return this;
        }

        /**
         * Overrides the mode of one defense.
         *
         * @param defenseId defense identifier
         * @param mode      mode to apply, {@code null} removes the override
         * @return this builder
         * @since 0.1.19
         */
        public Builder defense(String defenseId, DefenseMode mode) {
            if (defenseId == null || defenseId.isBlank()) {
                return this;
            }
            if (mode == null) {
                defenses.remove(defenseId);
            } else {
                defenses.put(defenseId, mode);
            }
            return this;
        }

        /**
         * Sets the rule 1 reject strategy.
         *
         * @param strategy {@code prompt} or {@code finish}, anything else becomes {@code prompt}
         * @return this builder
         * @since 0.1.19
         */
        public Builder rejectStrategy(String strategy) {
            this.rejectStrategy = STRATEGY_FINISH.equals(strategy) ? STRATEGY_FINISH : STRATEGY_PROMPT;
            return this;
        }

        /**
         * Sets the refusal prefix used both in the built-in refusal text and in the refusal audit.
         *
         * @param prefix refusal prefix, blank keeps the built-in {@code [agent-guard]}
         * @return this builder
         * @since 0.1.19
         */
        public Builder refusalPrefix(String prefix) {
            if (prefix != null && !prefix.isBlank()) {
                this.refusalPrefix = prefix;
            }
            return this;
        }

        /**
         * Replaces the built-in refusal text.
         *
         * @param refusal refusal text, blank keeps the built-in text
         * @return this builder
         * @since 0.1.19
         */
        public Builder userRefusal(String refusal) {
            if (refusal != null && !refusal.isBlank()) {
                this.userRefusal = refusal;
            }
            return this;
        }

        /**
         * Builds the immutable configuration.
         *
         * @return configuration snapshot
         * @since 0.1.19
         */
        public AgentGuardConfig build() {
            return new AgentGuardConfig(this);
        }
    }
}

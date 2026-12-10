/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for {@link AgentGuardRail}.
 *
 * <p>The rail is not registered by default. A constructed rail with no overrides
 * runs in {@link DefenseMode#OBSERVE} so attaching it audits without blocking.
 * {@link #load(Path)} and {@link #withRules(AgentGuardRuleSet)} import detection
 * rules onto the builtin set. Only the items present in the user document
 * change; everything else stays on the base rules.</p>
 */
public final class AgentGuardConfig {
    /** Default audit file size before one backup is kept. */
    public static final long DEFAULT_AUDIT_MAX_BYTES = 10L * 1024L * 1024L;

    private final boolean enabled;
    private final DefenseMode defaultMode;
    private final Map<String, DefenseMode> defenses;
    private final Path stateDir;
    private final String inputRejectStrategy;
    private final long auditMaxBytes;
    private final AgentGuardRuleSet rules;

    private AgentGuardConfig(boolean enabled, DefenseMode defaultMode, Map<String, DefenseMode> defenses,
                             Path stateDir, String inputRejectStrategy, long auditMaxBytes,
                             AgentGuardRuleSet rules) {
        this.enabled = enabled;
        this.defaultMode = defaultMode == null ? DefenseMode.OBSERVE : defaultMode;
        this.defenses = defenses == null ? Map.of() : Map.copyOf(defenses);
        this.stateDir = stateDir;
        this.inputRejectStrategy = "finish".equals(inputRejectStrategy) ? "finish" : "prompt";
        this.auditMaxBytes = auditMaxBytes > 0 ? auditMaxBytes : DEFAULT_AUDIT_MAX_BYTES;
        this.rules = rules == null ? AgentGuardRuleSet.builtin() : rules;
    }

    public static AgentGuardConfig observe() {
        return new AgentGuardConfig(true, DefenseMode.OBSERVE, Map.of(), null, "prompt",
                DEFAULT_AUDIT_MAX_BYTES, null);
    }

    /**
     * Load a YAML or JSON document. Operational fields overlay {@link #observe()}.
     * A {@code rules} mapping changes only the items it contains and leaves the
     * rest of {@link AgentGuardRuleSet#builtin()} in place.
     *
     * @param path config file
     * @return imported config
     */
    public static AgentGuardConfig load(Path path) {
        return fromMap(AgentGuardRuleSet.readDocument(path));
    }

    /**
     * Build a config from the same mapping {@link #load(Path)} reads.
     *
     * @param raw config mapping; {@code null} is {@link #observe()}
     * @return imported config
     */
    public static AgentGuardConfig fromMap(Map<String, Object> raw) {
        AgentGuardConfig config = observe();
        if (raw == null || raw.isEmpty()) {
            return config;
        }
        if (raw.containsKey("enabled")) {
            config = config.withEnabled(bool(raw.get("enabled"), config.isEnabled()));
        }
        if (raw.containsKey("default_mode")) {
            config = config.withDefaultMode(DefenseMode.parse(raw.get("default_mode"), DefenseMode.OBSERVE));
        }
        if (raw.get("defenses") instanceof Map<?, ?> defenses) {
            for (Map.Entry<?, ?> entry : defenses.entrySet()) {
                if (entry.getKey() != null) {
                    config = config.withDefense(String.valueOf(entry.getKey()),
                            DefenseMode.parse(entry.getValue(), config.defaultMode));
                }
            }
        }
        if (raw.get("state_dir") instanceof String stateDir && !stateDir.isBlank()) {
            config = config.withStateDir(Path.of(stateDir));
        }
        if (raw.containsKey("audit_max_bytes")) {
            config = config.withAuditMaxBytes(longValue(raw.get("audit_max_bytes"), config.auditMaxBytes));
        }
        String strategy = rejectStrategy(raw);
        if (strategy != null) {
            config = config.withInputRejectStrategy(strategy);
        }
        if (raw.get("rules") instanceof Map<?, ?> rules) {
            Map<String, Object> mapped = new LinkedHashMap<>();
            rules.forEach((key, value) -> {
                if (key != null) {
                    mapped.put(String.valueOf(key), value);
                }
            });
            config = config.withRules(config.rules.overlay(mapped));
        }
        return config;
    }

    public static AgentGuardConfig enforce() {
        return observe().withDefaultMode(DefenseMode.ENFORCE);
    }

    public AgentGuardConfig withEnabled(boolean enabled) {
        return copy(enabled, defaultMode, defenses, stateDir, inputRejectStrategy, auditMaxBytes, rules);
    }

    public AgentGuardConfig withDefaultMode(DefenseMode mode) {
        return copy(enabled, mode, defenses, stateDir, inputRejectStrategy, auditMaxBytes, rules);
    }

    public AgentGuardConfig withDefense(String defenseId, DefenseMode mode) {
        Map<String, DefenseMode> next = new LinkedHashMap<>(defenses);
        if (defenseId != null && mode != null) {
            next.put(defenseId, mode);
        }
        return copy(enabled, defaultMode, next, stateDir, inputRejectStrategy, auditMaxBytes, rules);
    }

    public AgentGuardConfig withStateDir(Path stateDir) {
        return copy(enabled, defaultMode, defenses, stateDir, inputRejectStrategy, auditMaxBytes, rules);
    }

    /**
     * {@code prompt} rewrites the user message. {@code finish} ends the turn.
     *
     * @param strategy {@code prompt} or {@code finish}
     * @return copied config
     */
    public AgentGuardConfig withInputRejectStrategy(String strategy) {
        return copy(enabled, defaultMode, defenses, stateDir, strategy, auditMaxBytes, rules);
    }

    public AgentGuardConfig withAuditMaxBytes(long auditMaxBytes) {
        return copy(enabled, defaultMode, defenses, stateDir, inputRejectStrategy, auditMaxBytes, rules);
    }

    /**
     * Replace the detection rules. {@code null} restores {@link AgentGuardRuleSet#builtin()}.
     *
     * @param rules imported rules
     * @return copied config
     */
    public AgentGuardConfig withRules(AgentGuardRuleSet rules) {
        return copy(enabled, defaultMode, defenses, stateDir, inputRejectStrategy, auditMaxBytes, rules);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public DefenseMode mode(String defenseId) {
        if (!enabled) {
            return DefenseMode.OFF;
        }
        DefenseMode override = defenses.get(defenseId);
        return override != null ? override : defaultMode;
    }

    public Path getStateDir() {
        return stateDir;
    }

    public boolean finishOnUserReject() {
        return "finish".equals(inputRejectStrategy);
    }

    public long getAuditMaxBytes() {
        return auditMaxBytes;
    }

    public Map<String, DefenseMode> getDefenses() {
        return Collections.unmodifiableMap(defenses);
    }

    public AgentGuardRuleSet getRules() {
        return rules;
    }

    private static AgentGuardConfig copy(boolean enabled, DefenseMode defaultMode, Map<String, DefenseMode> defenses,
                                         Path stateDir, String inputRejectStrategy, long auditMaxBytes,
                                         AgentGuardRuleSet rules) {
        return new AgentGuardConfig(enabled, defaultMode, defenses, stateDir, inputRejectStrategy, auditMaxBytes,
                rules);
    }

    private static boolean bool(Object raw, boolean fallback) {
        if (raw instanceof Boolean value) {
            return value;
        }
        if (raw instanceof String text) {
            return Boolean.parseBoolean(text);
        }
        return fallback;
    }

    private static long longValue(Object raw, long fallback) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException exception) {
                return fallback;
            }
        }
        return fallback;
    }

    private static String rejectStrategy(Map<String, Object> raw) {
        if (raw.get("input") instanceof Map<?, ?> input && input.get("reject_strategy") instanceof String strategy) {
            return strategy;
        }
        if (raw.get("input_reject_strategy") instanceof String strategy) {
            return strategy;
        }
        return null;
    }
}

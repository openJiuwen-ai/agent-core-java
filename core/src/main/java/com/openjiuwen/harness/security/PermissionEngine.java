/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Mirrors Python's {@code PermissionEngine} in
 * {@code openjiuwen/harness/security/core.py}.
 */
public class PermissionEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(PermissionEngine.class);
    private static final String TIERED_POLICY_FALLBACK = "tiered_policy:fallback(no_config)";

    /**
     * Java adaptation of Python's tuple return.
     */
    public record PermissionEvaluation(PermissionLevel permission, String matchedRule) {
    }

    private Map<String, Object> config;
    private boolean enabled;
    private BooleanSupplier permissionChecksActive;
    private Object llm;
    private String modelName;
    private final Path workspaceRoot;
    private final List<String> trustedDirs;
    private ExternalDirectoryChecker externalChecker;
    private FileGuardChecker fileGuard;
    private List<PermissionComponent> components = List.of();

    public PermissionEngine() {
        this((Map<String, Object>) null, null, null, null);
    }

    public PermissionEngine(Map<String, Object> config) {
        this(config, null, null, null);
    }

    public PermissionEngine(PermissionsSection config) {
        this(config, null, null, null);
    }

    public PermissionEngine(
            Map<String, Object> config,
            Object llm,
            String modelName,
            Path workspaceRoot
    ) {
        this(config, llm, modelName, workspaceRoot, null);
    }

    /**
     * Build an engine with explicit trusted directories for the file-guard pipeline.
     *
     * <p>The file-guard checker is compiled once at construction time via
     * {@link FileGuardChecker#build}; when the layer is disabled or absent the
     * reference is {@code null} and Pipeline B is skipped.
     *
     * @param config        permissions config map
     * @param llm           llm
     * @param modelName     model name
     * @param workspaceRoot runtime workspace root (may be {@code null})
     * @param trustedDirs   trusted directories projected to allow-prefix rules
     */
    public PermissionEngine(
            Map<String, Object> config,
            Object llm,
            String modelName,
            Path workspaceRoot,
            List<String> trustedDirs
    ) {
        this.config = normalizeConfig(config);
        this.enabled = boolOrDefault(this.config.get("enabled"), true);
        this.llm = llm;
        this.modelName = modelName;
        this.workspaceRoot = workspaceRoot;
        this.trustedDirs = trustedDirs == null ? List.of() : List.copyOf(trustedDirs);
        rebuildCheckers();
    }

    public PermissionEngine(
            PermissionsSection config,
            Object llm,
            String modelName,
            Path workspaceRoot
    ) {
        this(toConfigMap(config), llm, modelName, workspaceRoot);
    }

    /**
     * Replaces the permissions config of this engine and builds its checks again.
     *
     * @param config the new permissions config, as the engine holds it
     */
    public void updateConfig(Map<String, Object> config) {
        this.config = normalizeConfig(config);
        this.enabled = boolOrDefault(this.config.get("enabled"), true);
        rebuildCheckers();
    }

    /**
     * Builds the checks again from the current config. The checks are built once per config, not per call, because
     * the file guard compiles its rules.
     */
    private void rebuildCheckers() {
        this.externalChecker = new ExternalDirectoryChecker(this.config, this.workspaceRoot);
        this.fileGuard = FileGuardChecker.build(this.config, this.workspaceRoot, this.trustedDirs);
        this.components = buildComponents();
    }

    /**
     * Lists the components the engine asks, in the order they are asked. The external-directory check and the file
     * guard are the first two; a subclass adds the guards of its host after them.
     *
     * <p>The method is called from the constructor of this class, and again whenever the config changes. A
     * subclass that overrides it must therefore not read a field of its own: when the constructor of this class
     * runs, the fields of the subclass hold their default values, and a guard built from them would be built
     * from {@code null} and {@code 0}. A subclass reads what it needs from the arguments of its constructor, or
     * from the config the engine holds, which is set before this method is called.
     *
     * @return the components, in the order they are asked
     */
    protected List<PermissionComponent> buildComponents() {
        List<PermissionComponent> list = new ArrayList<>();
        list.add(new ExternalDirectoryComponent());
        if (fileGuard != null) {
            list.add(new FileGuardComponent());
        }
        return List.copyOf(list);
    }

    public void updateConfig(PermissionsSection config) {
        updateConfig(toConfigMap(config));
    }

    public void updateLlm(Object llm, String modelName) {
        this.llm = llm;
        this.modelName = modelName;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Object getLlm() {
        return llm;
    }

    public String getModelName() {
        return modelName;
    }

    public Map<String, Object> getConfig() {
        return new LinkedHashMap<>(config);
    }

    /**
     * getTrustedDirs.
     *
     * @return the trusted directories projected to file-guard allow-prefix rules
     */
    public List<String> getTrustedDirs() {
        return trustedDirs;
    }

    /**
     * getFileGuard.
     *
     * @return the compiled file-guard checker, or {@code null} when the layer is disabled
     */
    public FileGuardChecker getFileGuard() {
        return fileGuard;
    }

    /**
     * Asks every component in order and merges what they answered. A component that throws is answered for: the
     * merge holds a refusal that names it, so a check that did not finish does not let the call through.
     *
     * @param asked the components to ask, in order
     * @param toolName the name of the tool
     * @param toolArgs the arguments of the call
     * @return what the components answered, merged
     */
    private static MergedResult askComponents(
            List<PermissionComponent> asked,
            String toolName,
            Map<String, Object> toolArgs
    ) {
        MergedResult merged = new MergedResult();
        for (PermissionComponent component : asked) {
            PermissionResult answer;
            try {
                answer = component.evaluate(toolName, toolArgs);
            } catch (RuntimeException error) {
                LOGGER.warn("permission.component.failed component={}", component.name(), error);
                answer = new PermissionResult(PermissionLevel.DENY, "component_failed:" + component.name(),
                        "Permission component " + component.name() + " failed");
            }
            merged.add(component.name(), answer);
        }
        return merged;
    }

    /**
     * What the components answered to one call, merged as they arrive. The strictest level is kept, the rules are
     * joined with {@code |} in the order they arrived, and the paths of every answer are kept.
     */
    private static final class MergedResult {
        private PermissionLevel level;
        private String rules;
        private List<String> externalPaths;
        private int answered;

        private void add(String componentName, PermissionResult result) {
            if (result == null) {
                return;
            }
            answered++;
            level = level == null ? result.getPermission() : TieredPolicy.strictest(level, result.getPermission());
            String rule = result.getMatchedRule() != null ? result.getMatchedRule() : componentName;
            rules = rules == null ? rule : rules + "|" + rule;
            if (result.getExternalPaths() != null && !result.getExternalPaths().isEmpty()) {
                externalPaths = externalPaths == null
                        ? result.getExternalPaths()
                        : mergePaths(externalPaths, result.getExternalPaths());
            }
        }

        private PermissionLevel strictestWith(PermissionLevel other) {
            if (level == null) {
                return other;
            }
            return other == null ? level : TieredPolicy.strictest(other, level);
        }

        private String appendedTo(String other) {
            return level == null ? other : other == null ? rules : other + "|" + rules;
        }
    }

    /** The external-directory check, asked as a component. Its rule name is kept when the check gives none. */
    private final class ExternalDirectoryComponent implements PermissionComponent {
        @Override
        public String name() {
            return "external_directory";
        }

        @Override
        public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
            return externalChecker.checkExternalPaths(toolName, toolArgs);
        }
    }

    /** The file guard, asked as a component. Its rule name is kept when the guard gives none. */
    private final class FileGuardComponent implements PermissionComponent {
        @Override
        public String name() {
            return "file_guard";
        }

        @Override
        public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
            return fileGuard.evaluate(toolName, toolArgs);
        }
    }

    public void setPermissionChecksActive(BooleanSupplier permissionChecksActive) {
        this.permissionChecksActive = permissionChecksActive;
    }

    public PermissionEvaluation checkToolPermissionDirectly(String toolName, Map<String, Object> toolArgs) {
        return evaluateGlobalPolicyDirectly(toolName, toolArgs);
    }

    public PermissionEvaluation evaluateGlobalPolicyDirectly(String toolName, Map<String, Object> toolArgs) {
        return evaluateGlobalPolicyDirectly(toolName, toolArgs, true);
    }

    public PermissionEvaluation evaluateGlobalPolicyDirectly(
            String toolName,
            Map<String, Object> toolArgs,
            boolean includeExternalDirectory
    ) {
        Map<String, Object> resolvedArgs = normalizeToolArgs(toolArgs);
        TieredPolicy.PermissionDecision decision = TieredPolicy.evaluateTieredPolicy(config, toolName, resolvedArgs);
        PermissionLevel permission = decision.permission();
        String matchedRule = decision.matchedRule();
        if (Objects.equals(TIERED_POLICY_FALLBACK, matchedRule)) {
            permission = null;
            matchedRule = null;
        } else if (matchedRule != null && !TieredPolicy.matchedRuleUsesApprovalOverride(matchedRule)) {
            permission = TieredPolicy.maybeEscalateShellOperators(toolName, resolvedArgs, permission);
        }

        if (includeExternalDirectory) {
            MergedResult merged = askComponents(components, toolName, resolvedArgs);
            permission = merged.strictestWith(permission);
            matchedRule = merged.appendedTo(matchedRule);
        }
        return new PermissionEvaluation(permission, matchedRule);
    }

    public PermissionResult checkPermission(String toolName, Map<String, Object> toolArgs) {
        Map<String, Object> resolvedArgs = normalizeToolArgs(toolArgs);
        LOGGER.info("permission.check.start tool={} enabled={}", toolName, enabled);

        if (!enabled) {
            LOGGER.info("permission.check.skip reason=system_disabled decision=allow");
            return new PermissionResult(
                    PermissionLevel.ALLOW,
                    null,
                    "Permission system is disabled"
            );
        }

        if (permissionChecksActive != null && !permissionChecksActive.getAsBoolean()) {
            LOGGER.info("permission.check.skip reason=permission_checks_inactive decision=allow");
            return new PermissionResult(
                    PermissionLevel.ALLOW,
                    null,
                    "Tool permission checks are inactive for this context"
            );
        }

        PermissionEvaluation policyResult = evaluateGlobalPolicyDirectly(toolName, resolvedArgs, false);
        PermissionLevel permission = policyResult.permission();
        String matchedRule = policyResult.matchedRule();
        if (permission == null) {
            permission = PermissionLevel.ASK;
            matchedRule = "default";
        }
        LOGGER.info(
                "permission.policy.result tool={} permission={} matched_rule={}",
                toolName,
                permission.value(),
                matchedRule
        );

        List<String> externalPaths = null;
        MergedResult merged = askComponents(components, toolName, resolvedArgs);
        permission = merged.strictestWith(permission);
        matchedRule = merged.appendedTo(matchedRule);
        if (merged.externalPaths != null && !merged.externalPaths.isEmpty()) {
            externalPaths = merged.externalPaths;
        }
        LOGGER.info(
                "permission.components.result tool={} asked={} answered={} permission={} matched_rule={} "
                        + "external_paths={}",
                toolName,
                components.size(),
                merged.answered,
                permission.value(),
                matchedRule,
                externalPaths == null ? List.of() : externalPaths
        );

        PermissionResult result = new PermissionResult(
                permission,
                matchedRule,
                getReason(permission, toolName, matchedRule),
                externalPaths
        );
        LOGGER.info(
                "permission.check.final tool={} permission={} matched_rule={} external_paths={}",
                toolName,
                permission.value(),
                matchedRule,
                externalPaths == null ? List.of() : externalPaths
        );
        return result;
    }

    private static Map<String, Object> normalizeConfig(Map<String, Object> config) {
        return config == null ? new LinkedHashMap<>() : new LinkedHashMap<>(config);
    }

    private static List<String> mergePaths(List<String> first, List<String> second) {
        List<String> merged = new ArrayList<>(first);
        for (String path : second) {
            if (!merged.contains(path)) {
                merged.add(path);
            }
        }
        return merged;
    }

    private static Map<String, Object> normalizeToolArgs(Map<String, Object> toolArgs) {
        return toolArgs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(toolArgs);
    }

    private static boolean boolOrDefault(Object value, boolean defaultValue) {
        return value instanceof Boolean flag ? flag : defaultValue;
    }

    private static String getReason(PermissionLevel permission, String toolName, String matchedRule) {
        if (permission == PermissionLevel.ALLOW) {
            return "Allowed by rule: " + matchedRule;
        }
        if (permission == PermissionLevel.DENY) {
            return "Denied by rule: " + matchedRule;
        }
        return "Approval required for " + toolName + " (rule: " + matchedRule + ")";
    }

    private static Map<String, Object> toConfigMap(PermissionsSection config) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (config == null) {
            return result;
        }
        if (config.getEnabled() != null) {
            result.put("enabled", config.getEnabled());
        }
        if (config.getSchema() != null) {
            result.put("schema", config.getSchema());
        }
        if (config.getDefaults() != null) {
            result.put("defaults", new LinkedHashMap<>(config.getDefaults()));
        }
        if (config.getTools() != null) {
            result.put("tools", new LinkedHashMap<>(config.getTools()));
        }
        if (config.getRules() != null) {
            List<Map<String, Object>> rules = new ArrayList<>();
            for (Map<String, Object> rule : config.getRules()) {
                rules.add(rule == null ? null : new LinkedHashMap<>(rule));
            }
            result.put("rules", rules);
        }
        if (config.getApprovalOverrides() != null) {
            List<Map<String, Object>> overrides = new ArrayList<>();
            for (ApprovalOverrideEntry entry : config.getApprovalOverrides()) {
                if (entry == null) {
                    overrides.add(null);
                    continue;
                }
                Map<String, Object> override = new LinkedHashMap<>();
                override.put("id", entry.getId());
                override.put("tools", entry.getTools() == null ? List.of() : new ArrayList<>(entry.getTools()));
                override.put("match_type", entry.getMatchType());
                override.put("pattern", entry.getPattern());
                override.put("action", entry.getAction());
                overrides.add(override);
            }
            result.put("approval_overrides", overrides);
        }
        if (config.getExternalDirectory() != null) {
            result.put("external_directory", new LinkedHashMap<>(config.getExternalDirectory()));
        }
        result.putAll(config.getExtensions());
        return result;
    }
}

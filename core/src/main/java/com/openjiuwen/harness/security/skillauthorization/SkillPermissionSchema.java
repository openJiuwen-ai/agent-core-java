/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Validation, normalization and hashing of {@code skill_permissions.json}, plus the feature flag and the approval
 * answer protocol.
 *
 * <p>The declaration has one fixed shape. At the top level only {@code risk} and {@code permissions} are allowed.
 * Under {@code permissions} the overlay is {@code tools}, {@code rules} and {@code file_guard}; {@code enabled} is
 * accepted for compatibility and takes part in no decision. Under {@code file_guard} only {@code global} is
 * allowed, because a skill may not redefine the workspace or bind tools.</p>
 *
 * <p>Shell-like tools can never be allowed as a whole by a skill: {@link #SHELL_PERMISSION_TOOLS} must be allow
 * listed per command through {@code rules[*].action = allow}. The list lives here so that core does not depend on
 * a product's credential-injection rail.</p>
 *
 * <p>Mirrors {@code schema.py} in {@code openjiuwen/harness/security/skill_authorization}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillPermissionSchema {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillPermissionSchema.class);

    /**
     * Tools a skill may not allow as a whole.
     */
    public static final Set<String> SHELL_PERMISSION_TOOLS = Set.of("bash", "shell", "mcp_exec_command",
            "create_terminal", "exec_command");

    /**
     * File name of the permission declaration inside a skill directory.
     */
    public static final String SKILL_PERMISSION_FILENAME = "skill_permissions.json";

    /**
     * Environment variable that enables skill authorization when the permission config does not say.
     */
    public static final String SKILL_AUTHORIZATION_ENABLED_ENV = "SKILL_AUTHORIZATION_ENABLED";

    /**
     * Key under which {@code InterruptRequest.payload_schema} carries the structured approval card.
     */
    public static final String SKILL_APPROVAL_CARD_EXTENSION_KEY = "x-skill-approval-card";

    /**
     * JSON schema of a skill approval answer; {@code reject} is accepted in addition to the card's own actions.
     */
    public static final Map<String, Object> SKILL_APPROVAL_PAYLOAD_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of("action", Map.of(
                    "type", "string",
                    "enum", List.of("approve_once", "approve_session", "continue_without_overlay", "reject"))),
            "required", List.of("action"));

    private static final Set<String> LEVEL_VALUES = Set.of("allow", "ask", "deny");
    private static final Set<String> RISK_LEVEL_VALUES = Set.of("low", "medium", "high");
    private static final Set<String> ALLOWED_TOP_KEYS = Set.of("risk", "permissions");
    private static final Set<String> ALLOWED_PERMISSIONS_KEYS = Set.of("enabled", "tools", "rules", "file_guard");
    private static final Set<String> FORBIDDEN_TOP_KEYS = Set.of("enabled", "defaults", "approval_overrides",
            "owner_scopes", "command_intent", "tools", "rules", "file_guard");
    private static final Set<String> FORBIDDEN_FILE_GUARD_KEYS = Set.of("workspace", "tool_bindings");
    private static final Set<String> ALLOWED_RULE_KEYS = Set.of("id", "pattern", "action", "scope", "description");
    private static final Set<String> RULE_ACTIONS = Set.of("allow", "deny");
    private static final Set<String> RULE_SCOPES = Set.of("exact", "head", "regex", "wildcard");
    private static final Set<String> FILE_GUARD_AXES = Set.of("read", "write", "exec");
    private static final Set<String> TRUTHY_ENV_VALUES = Set.of("1", "true", "yes", "on");
    private static final Set<String> FALSY_ENV_VALUES = Set.of("0", "false", "no", "off");

    /**
     * The deprecation note is logged once; validation runs on every manifest load.
     */
    private static final AtomicBoolean ENABLED_FIELD_DEPRECATION_LOGGED = new AtomicBoolean();

    private SkillPermissionSchema() {
    }

    /**
     * Risk declared by a skill and whether the declaration is usable.
     */
    public record Risk(String level, String status) {
    }

    /**
     * Validates the content of {@code skill_permissions.json}.
     *
     * @param data parsed content of the file
     * @throws SkillPermissionValidationError when the content is invalid; it lists every reason
     */
    public static void validateSkillPermission(Object data) {
        if (!(data instanceof Map<?, ?> raw)) {
            throw new SkillPermissionValidationError(List.of(
                    "skill_permissions.json 顶层必须是 JSON 对象,实际为 " + SkillJson.pythonTypeName(data)));
        }
        Map<String, Object> document = stringKeys(raw);
        List<String> errors = new ArrayList<>();

        Set<String> unknownTopKeys = new TreeSet<>(document.keySet());
        unknownTopKeys.removeAll(ALLOWED_TOP_KEYS);
        for (String key : SkillJson.sorted(unknownTopKeys)) {
            if (FORBIDDEN_TOP_KEYS.contains(key)) {
                errors.add(key + " 禁止在 skill_permissions.json 中声明");
            } else {
                errors.add("存在不允许的顶层键: " + SkillJson.pythonRepr(key) + "(仅允许 permissions/risk)");
            }
        }

        Object permissionsRaw = raw.get("permissions");
        if (!(permissionsRaw instanceof Map<?, ?> permissions)) {
            errors.add("permissions 必须是对象");
        } else {
            Set<String> unknown = new TreeSet<>();
            for (Object key : permissions.keySet()) {
                String name = String.valueOf(key);
                if (!ALLOWED_PERMISSIONS_KEYS.contains(name)) {
                    unknown.add(name);
                }
            }
            if (!unknown.isEmpty()) {
                errors.add("permissions 存在不允许的键: " + String.join(", ", unknown));
            }
            if (permissions.containsKey("enabled") && permissions.get("enabled") != null) {
                logEnabledFieldDeprecatedOnce();
            }
        }

        Map<String, Object> payload = extractPermissionsPayload(raw);
        if (payload.containsKey("tools")) {
            validateTools(payload.get("tools"), errors);
        }
        if (payload.containsKey("rules")) {
            validateRules(payload.get("rules"), errors);
        }
        if (payload.containsKey("file_guard")) {
            validateFileGuard(payload.get("file_guard"), errors);
        }

        if (!errors.isEmpty()) {
            throw new SkillPermissionValidationError(errors);
        }
    }

    /**
     * Produces the normalized overlay of an already validated declaration: levels in lower case, no stray
     * whitespace, no empty optional keys. The output feeds composition, display and deterministic hashing.
     *
     * @param data parsed content of the file
     * @return the normalized overlay
     */
    public static Map<String, Object> normalizeSkillPermission(Object data) {
        Map<String, Object> payload = extractPermissionsPayload(data instanceof Map<?, ?> map ? map : Map.of());
        Map<String, Object> normalized = new LinkedHashMap<>();

        Object toolsRaw = payload.get("tools");
        if (toolsRaw instanceof Map<?, ?> tools && !tools.isEmpty()) {
            Map<String, Object> toolsOut = new LinkedHashMap<>();
            tools.forEach((name, level) -> toolsOut.put(String.valueOf(name).strip(),
                    String.valueOf(level).strip().toLowerCase(Locale.ROOT)));
            normalized.put("tools", toolsOut);
        }

        Object rulesRaw = payload.get("rules");
        if (rulesRaw instanceof List<?> rules && !rules.isEmpty()) {
            List<Map<String, Object>> rulesOut = new ArrayList<>();
            for (Object item : rules) {
                Map<?, ?> rule = item instanceof Map<?, ?> source ? source : Map.of();
                Map<String, Object> ruleOut = new LinkedHashMap<>();
                ruleOut.put("pattern", String.valueOf(rule.get("pattern")).strip());
                ruleOut.put("action", String.valueOf(rule.get("action")).strip().toLowerCase(Locale.ROOT));
                putIfNotBlank(ruleOut, rule.get("id"), "id", false);
                putIfNotBlank(ruleOut, rule.get("scope"), "scope", true);
                putIfNotBlank(ruleOut, rule.get("description"), "description", false);
                rulesOut.add(ruleOut);
            }
            if (!rulesOut.isEmpty()) {
                normalized.put("rules", rulesOut);
            }
        }

        Object fileGuardRaw = payload.get("file_guard");
        if (fileGuardRaw instanceof Map<?, ?> fileGuard
                && fileGuard.get("global") instanceof Map<?, ?> global && !global.isEmpty()) {
            Map<String, Object> globalOut = new LinkedHashMap<>();
            global.forEach((path, entry) -> {
                Map<String, Object> axes = new LinkedHashMap<>();
                if (entry instanceof Map<?, ?> axisMap) {
                    axisMap.forEach((axis, level) -> axes.put(String.valueOf(axis),
                            String.valueOf(level).strip().toLowerCase(Locale.ROOT)));
                }
                globalOut.put(String.valueOf(path).strip(), axes);
            });
            normalized.put("file_guard", Map.of("global", globalOut));
        }

        Risk risk = normalizeSkillRisk(data);
        if ("valid".equals(risk.status()) && risk.level() != null) {
            normalized.put("risk", Map.of("level", risk.level()));
        }
        return normalized;
    }

    /**
     * Reads the risk a skill declares. The risk is validated separately from the permissions: an invalid risk only
     * withdraws the skill's eligibility for automatic approval and discards no other part of the overlay.
     *
     * @param data parsed content of the file
     * @return the risk level and {@code valid}, {@code invalid} or {@code missing}
     */
    public static Risk normalizeSkillRisk(Object data) {
        if (!(data instanceof Map<?, ?> document) || !document.containsKey("risk")) {
            return new Risk(null, "missing");
        }
        Object risk = document.get("risk");
        if (!(risk instanceof Map<?, ?> riskMap) || riskMap.size() != 1 || !riskMap.containsKey("level")) {
            return new Risk(null, "invalid");
        }
        if (!(riskMap.get("level") instanceof String rawLevel)) {
            return new Risk(null, "invalid");
        }
        String level = rawLevel.strip().toLowerCase(Locale.ROOT);
        if (!RISK_LEVEL_VALUES.contains(level)) {
            return new Risk(null, "invalid");
        }
        return new Risk(level, "valid");
    }

    /**
     * Serializes the normalized declaration deterministically: keys sorted, no whitespace, non-ASCII escaped.
     *
     * @param data parsed content of the file
     * @return the canonical JSON text
     */
    public static String canonicalSkillPermissionJson(Object data) {
        return SkillJson.canonicalJson(normalizeSkillPermission(data));
    }

    /**
     * Computes the SHA-256 digest of the canonical form of a declaration. The declaration is validated first.
     *
     * @param data parsed content of the file
     * @return the digest as lower-case hex
     * @throws SkillPermissionValidationError when the content is invalid
     */
    public static String computePermissionsHash(Object data) {
        validateSkillPermission(data);
        return SkillJson.sha256Hex(SkillJson.utf8(canonicalSkillPermissionJson(data)));
    }

    /**
     * Computes the SHA-256 digest of a {@code SKILL.md} body, rechecked before a grant activates.
     *
     * @param content body in UTF-8
     * @return the digest as lower-case hex
     */
    public static String computeSkillMdHash(byte[] content) {
        return SkillJson.sha256Hex(content);
    }

    /**
     * Computes the SHA-256 digest of a {@code SKILL.md} body, rechecked before a grant activates.
     *
     * @param content body text
     * @return the digest as lower-case hex
     */
    public static String computeSkillMdHash(String content) {
        return computeSkillMdHash(content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Reads the skill authorization switch. An explicit {@code permissions.skill_authorization.enabled} wins; the
     * environment variable is only the legacy fallback, and an unreadable value fails closed.
     *
     * @param permissionsConfig the {@code permissions} section of the effective config
     * @return whether skill authorization is enabled
     */
    public static boolean isSkillAuthorizationEnabled(Object permissionsConfig) {
        if (permissionsConfig instanceof Map<?, ?> config) {
            Object section = config.get("skill_authorization");
            if (section instanceof Map<?, ?> sectionMap && sectionMap.containsKey("enabled")) {
                return SkillJson.pythonTruth(sectionMap.get("enabled"));
            }
        }
        String rawOverride = System.getenv(SKILL_AUTHORIZATION_ENABLED_ENV);
        if (rawOverride != null && !rawOverride.strip().isEmpty()) {
            String normalized = rawOverride.strip().toLowerCase(Locale.ROOT);
            if (TRUTHY_ENV_VALUES.contains(normalized)) {
                return true;
            }
            if (FALSY_ENV_VALUES.contains(normalized)) {
                return false;
            }
            LOGGER.warn("[skill_authorization] invalid {}={}; fail closed", SKILL_AUTHORIZATION_ENABLED_ENV,
                    SkillJson.pythonRepr(rawOverride));
            return false;
        }
        return false;
    }

    private static void logEnabledFieldDeprecatedOnce() {
        if (ENABLED_FIELD_DEPRECATION_LOGGED.compareAndSet(false, true)) {
            LOGGER.info("[skill_authorization] permissions.enabled is deprecated and ignored; "
                    + "it does not affect authorization");
        }
    }

    /**
     * Copies the overlay keys out of {@code permissions}; a {@code permissions} that is not an object yields nothing.
     *
     * @param data parsed permission declaration
     * @return the extracted permission overlay
     */
    private static Map<String, Object> extractPermissionsPayload(Map<?, ?> data) {
        Object permissionsRaw = data.get("permissions");
        if (!(permissionsRaw instanceof Map<?, ?> permissions)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        for (String key : List.of("tools", "rules", "file_guard")) {
            if (permissions.containsKey(key)) {
                payload.put(key, permissions.get(key));
            }
        }
        if (data.containsKey("risk")) {
            payload.put("risk", data.get("risk"));
        }
        return payload;
    }

    private static void validateTools(Object tools, List<String> errors) {
        if (!(tools instanceof Map<?, ?> toolMap)) {
            errors.add("tools 必须是对象(tool_name -> allow|ask|deny),实际为 " + SkillJson.pythonTypeName(tools));
            return;
        }
        for (Map.Entry<?, ?> entry : toolMap.entrySet()) {
            String toolName = entry.getKey() instanceof String name ? name : null;
            if (toolName == null || toolName.strip().isEmpty()) {
                errors.add("tools 存在非法工具名: " + SkillJson.pythonRepr(entry.getKey()));
                continue;
            }
            Object levelRaw = entry.getValue();
            if (!(levelRaw instanceof String level) || !LEVEL_VALUES.contains(level.strip().toLowerCase(Locale.ROOT))) {
                errors.add("tools." + toolName + " 值域必须为 allow|ask|deny,实际为 " + SkillJson.pythonRepr(levelRaw));
                continue;
            }
            if (SHELL_PERMISSION_TOOLS.contains(toolName) && "allow".equals(level.strip().toLowerCase(Locale.ROOT))) {
                errors.add("tools." + toolName + " 禁止 shell 类工具整工具 allow;请改用 rules[*].action=allow 按命令模式申请");
            }
        }
    }

    private static void validateRules(Object rules, List<String> errors) {
        if (!(rules instanceof List<?> ruleList)) {
            errors.add("rules 必须是数组,实际为 " + SkillJson.pythonTypeName(rules));
            return;
        }
        for (int index = 0; index < ruleList.size(); index++) {
            Object item = ruleList.get(index);
            if (!(item instanceof Map<?, ?> rule)) {
                errors.add("rules[" + index + "] 必须是对象,实际为 " + SkillJson.pythonTypeName(item));
                continue;
            }
            Set<String> unknown = new TreeSet<>();
            for (Object key : rule.keySet()) {
                String name = String.valueOf(key);
                if (!ALLOWED_RULE_KEYS.contains(name)) {
                    unknown.add(name);
                }
            }
            if (!unknown.isEmpty()) {
                errors.add("rules[" + index + "] 存在不允许的键: " + String.join(", ", unknown));
            }
            Object pattern = rule.get("pattern");
            if (!(pattern instanceof String patternText) || patternText.strip().isEmpty()) {
                errors.add("rules[" + index + "].pattern 必须是非空字符串");
            }
            Object action = rule.get("action");
            if (!(action instanceof String actionText)
                    || !RULE_ACTIONS.contains(actionText.strip().toLowerCase(Locale.ROOT))) {
                errors.add("rules[" + index + "].action 必须为 allow|deny,实际为 " + SkillJson.pythonRepr(action));
            }
            Object scope = rule.get("scope");
            if (scope != null && (!(scope instanceof String scopeText)
                    || !RULE_SCOPES.contains(scopeText.strip().toLowerCase(Locale.ROOT)))) {
                errors.add("rules[" + index + "].scope 必须为 exact|head|regex|wildcard,实际为 "
                        + SkillJson.pythonRepr(scope));
            }
            for (String key : List.of("id", "description")) {
                Object value = rule.get(key);
                if (value != null && !(value instanceof String)) {
                    errors.add("rules[" + index + "]." + key + " 必须是字符串,实际为 "
                            + SkillJson.pythonTypeName(value));
                }
            }
        }
    }

    private static void validateFileGuard(Object fileGuard, List<String> errors) {
        if (!(fileGuard instanceof Map<?, ?> guardMap)) {
            errors.add("file_guard 必须是对象,实际为 " + SkillJson.pythonTypeName(fileGuard));
            return;
        }
        for (Object key : guardMap.keySet()) {
            String name = String.valueOf(key);
            if (FORBIDDEN_FILE_GUARD_KEYS.contains(name)) {
                errors.add("file_guard." + name + " 禁止在 skill_permissions.json 中声明");
            } else if (!"global".equals(name)) {
                errors.add("file_guard 存在不允许的键: " + SkillJson.pythonRepr(key) + "(仅允许 global)");
            } else {
                continue;
            }
        }
        if (!(guardMap.get("global") instanceof Map<?, ?> global)) {
            return;
        }
        for (Map.Entry<?, ?> entry : global.entrySet()) {
            Object rawPath = entry.getKey();
            if (!(rawPath instanceof String path) || path.strip().isEmpty()) {
                errors.add("file_guard.global 存在非法路径键: " + SkillJson.pythonRepr(rawPath));
                continue;
            }
            if (!(entry.getValue() instanceof Map<?, ?> axisMap)) {
                errors.add("file_guard.global[" + SkillJson.pythonRepr(rawPath) + "] 必须是对象,实际为 "
                        + SkillJson.pythonTypeName(entry.getValue()));
                continue;
            }
            for (Map.Entry<?, ?> axis : axisMap.entrySet()) {
                String axisName = String.valueOf(axis.getKey());
                if (!FILE_GUARD_AXES.contains(axisName)) {
                    errors.add("file_guard.global[" + SkillJson.pythonRepr(rawPath) + "] 存在非法轴: "
                            + SkillJson.pythonRepr(axis.getKey()) + "(仅允许 read|write|exec)");
                    continue;
                }
                Object levelRaw = axis.getValue();
                if (!(levelRaw instanceof String level)
                        || !LEVEL_VALUES.contains(level.strip().toLowerCase(Locale.ROOT))) {
                    errors.add("file_guard.global[" + SkillJson.pythonRepr(rawPath) + "]." + axisName
                            + " 值域必须为 allow|ask|deny,实际为 " + SkillJson.pythonRepr(levelRaw));
                }
            }
        }
    }

    private static void putIfNotBlank(Map<String, Object> target, Object value, String key, boolean isLowerCase) {
        if (value instanceof String text && !text.strip().isEmpty()) {
            String normalized = text.strip();
            target.put(key, isLowerCase ? normalized.toLowerCase(Locale.ROOT) : normalized);
        }
    }

    private static Map<String, Object> stringKeys(Map<?, ?> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(String.valueOf(key), value));
        return target;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import com.openjiuwen.harness.security.GlobMatcher;
import com.openjiuwen.harness.security.TieredPolicy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Composes an approved skill overlay onto the permissions in force, and evaluates one file-guard axis the way the
 * permission engine does.
 *
 * <p>The composition keeps three safety rules:</p>
 *
 * <ul>
 *   <li>{@code deny} only grows: any declaration may restrict, none may lift a deny.</li>
 *   <li>{@code allow} and {@code ask} cannot break through a deny of the base configuration or of the same or an
 *   ancestor path in the same overlay.</li>
 *   <li>A new file-guard entry inherits the deny axes of its ancestors, because the engine decides on the single
 *   longest prefix match and a missing axis would silently fall back to a less strict default.</li>
 * </ul>
 *
 * <p>The overlay declares {@code file_guard.global} as a {@code path -> axes} map. The engine consumes
 * {@code file_guard.paths} entries, so the composition projects every declaration into a prefix entry.</p>
 *
 * <p>Mirrors {@code composer.py} in {@code openjiuwen/harness/security/skill_authorization}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillPermissionComposer {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillPermissionComposer.class);

    /**
     * Base levels a skill declaration may raise to {@code allow}; {@code guard} has no baseline meaning.
     */
    private static final Set<String> RAISABLE_TOOL_LEVELS = Set.of("ask", "guard");
    private static final Set<String> TOOL_LEVELS = Set.of("allow", "ask", "deny");
    private static final Set<String> FILE_GUARD_AXES = Set.of("read", "write", "exec");
    private static final Set<String> RULE_ACTIONS = Set.of("allow", "deny");
    private static final Set<String> RULE_SCOPES = Set.of("exact", "head", "regex", "wildcard");
    private static final Pattern ENV_BRACE = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern ENV_PLAIN = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)");

    private SkillPermissionComposer() {
    }

    /**
     * Effective identity of a command rule; {@code id} and {@code description} are display metadata and are ignored.
     */
    public record CommandRuleFingerprint(String pattern, String action, String scope) {
    }

    private record PathAxis(String path, String axis) {
    }

    private record FileGuardContext(List<Object> paths, List<?> basePaths, Set<PathAxis> overlayDenies) {
    }

    /**
     * Composes a skill overlay onto the permissions in force. Both inputs are read as immutable; the result is a
     * new configuration. Any failure, invalid input included, returns a copy of {@code baseEffective}, so the skill
     * then runs under the base permissions (fail closed).
     *
     * @param baseEffective permissions in force, without any skill overlay
     * @param skillOverlay normalized overlay of an approved skill, or {@code null}
     * @return the composed permissions, or a copy of the base when the overlay is empty or cannot be composed
     */
    public static Map<String, Object> composeSkillPermissions(Map<String, Object> baseEffective,
            Map<String, Object> skillOverlay) {
        Map<String, Object> base = baseEffective == null ? new LinkedHashMap<>() : baseEffective;
        if (skillOverlay == null || skillOverlay.isEmpty()) {
            return SkillJson.deepCopy(base);
        }
        try {
            Map<String, Object> merged = SkillJson.deepCopy(base);
            Object overlayTools = skillOverlay.get("tools");
            if (overlayTools instanceof Map<?, ?> tools && !tools.isEmpty()) {
                composeTools(merged, base, tools);
            }
            Object overlayRules = skillOverlay.get("rules");
            if (overlayRules instanceof List<?> rules && !rules.isEmpty()) {
                composeRules(merged, rules);
            }
            if (skillOverlay.get("file_guard") instanceof Map<?, ?> fileGuard
                    && fileGuard.get("global") instanceof Map<?, ?> global && !global.isEmpty()) {
                composeFileGuardGlobal(merged, base, global);
            }
            return merged;
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            LOGGER.warn("[skill_authorization] compose.failed fallback=base_effective", error);
            return SkillJson.deepCopy(base);
        }
    }

    /**
     * Returns the effective identity of a command rule. When the rule declares no scope, the scope is derived the
     * way the tiered policy derives it, so {@code echo *} and an explicit {@code scope=wildcard} are the same rule
     * while a real difference in scope is kept.
     *
     * @param rule rule to identify
     * @return the fingerprint, or an empty optional when the rule is malformed
     */
    public static Optional<CommandRuleFingerprint> commandRuleFingerprint(Object rule) {
        if (!(rule instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        Object patternRaw = map.get("pattern");
        String action = normalizeLevel(map.get("action"));
        if (!(patternRaw instanceof String pattern) || pattern.strip().isEmpty() || action.isEmpty()
                || !RULE_ACTIONS.contains(action)) {
            return Optional.empty();
        }
        String normalizedPattern = pattern.strip();
        Object scopeRaw = map.get("scope");
        String rawScope = (scopeRaw == null || !SkillJson.pythonTruth(scopeRaw) ? "" : String.valueOf(scopeRaw))
                .strip().toLowerCase(Locale.ROOT);
        String scope;
        if (RULE_SCOPES.contains(rawScope)) {
            scope = rawScope;
        } else if (normalizedPattern.toLowerCase(Locale.ROOT).startsWith("re:")) {
            scope = "regex";
        } else if (normalizedPattern.endsWith(" *")) {
            scope = "wildcard";
        } else {
            scope = "exact";
        }
        // A persisted "always allow" writes a single command head as scope=head, and the tiered policy also falls
        // back to command-head matching for a wildcard of the same shape; head and wildcard are therefore equal
        // for `echo *`, and one fingerprint avoids asking twice for the same rule.
        String headPattern = normalizedPattern.endsWith(" *")
                ? normalizedPattern.substring(0, normalizedPattern.length() - 2).strip() : "";
        if (Set.of("head", "wildcard").contains(scope) && !headPattern.isEmpty()
                && headPattern.codePoints().noneMatch(Character::isWhitespace)) {
            scope = "head";
        }
        return Optional.of(new CommandRuleFingerprint(normalizedPattern, action, scope));
    }

    /**
     * Computes the level a path has on one file-guard axis under the engine's own rules: the longest matching
     * prefix entry, every matching glob entry, the strictest of them, and the {@code defaults} when nothing matches.
     * An axis an entry does not configure counts as {@code ask}.
     *
     * <p>The approval card uses this so that the levels it shows before and after are the levels the engine
     * decides on.</p>
     *
     * @param paths {@code file_guard.paths} entries
     * @param rawPath path to evaluate
     * @param axis {@code read}, {@code write} or {@code exec}
     * @param defaults {@code file_guard.defaults}, or {@code null}
     * @param workspaceRoot root a relative path is resolved against, or {@code null}
     * @return the level, or an empty optional when the axis is unknown or the path cannot be normalized
     */
    public static Optional<String> effectiveFileGuardAxisLevel(Object paths, Object rawPath, String axis,
            Object defaults, Object workspaceRoot) {
        if (!FILE_GUARD_AXES.contains(axis) || !(paths instanceof List<?> entries)) {
            return Optional.empty();
        }
        Optional<String> pathPosix = resolveDisplayPath(rawPath, workspaceRoot);
        if (pathPosix.isEmpty()) {
            return Optional.empty();
        }
        String resolvedPath = pathPosix.get();
        String bestPrefixLevel = null;
        int bestPrefixLength = -1;
        List<String> globLevels = new ArrayList<>();
        for (Object entry : entries) {
            String entryPath = nativeEntryPath(entry);
            if (entryPath.isEmpty()) {
                continue;
            }
            String axisLevel = nativeEntryAxis(entry, axis);
            String level = axisLevel.isEmpty() ? "ask" : axisLevel;
            if ("glob".equals(nativeEntryMatch(entry))) {
                if (GlobMatcher.match(entryPath, resolvedPath)) {
                    globLevels.add(level);
                }
                continue;
            }
            String prefix = entryPath.replaceAll("/+$", "");
            if (resolvedPath.equals(prefix) || resolvedPath.startsWith(prefix + "/")) {
                if (prefix.length() > bestPrefixLength) {
                    bestPrefixLength = prefix.length();
                    bestPrefixLevel = level;
                }
            }
        }
        List<String> candidates = new ArrayList<>();
        if (bestPrefixLevel != null) {
            candidates.add(bestPrefixLevel);
        }
        candidates.addAll(globLevels);
        if (!candidates.isEmpty()) {
            return Optional.of(candidates.stream()
                    .min((left, right) -> Integer.compare(strictness(left), strictness(right))).orElseThrow());
        }
        if (defaults instanceof Map<?, ?> defaultsMap) {
            String defaultLevel = normalizeLevel(defaultsMap.get(axis));
            return Optional.of(defaultLevel.isEmpty() ? "ask" : defaultLevel);
        }
        return Optional.of("ask");
    }

    /**
     * Returns whether the overlay holds any permission declaration at all.
     *
     * @param overlay permission overlay declaration
     * @return whether the overlay holds any permission declaration at all
     */
    public static boolean overlayHasEffect(Object overlay) {
        if (!(overlay instanceof Map<?, ?> map)) {
            return false;
        }
        if (map.get("tools") instanceof Map<?, ?> tools && !tools.isEmpty()) {
            return true;
        }
        if (map.get("rules") instanceof List<?> rules && !rules.isEmpty()) {
            return true;
        }
        return map.get("file_guard") instanceof Map<?, ?> fileGuard
                && fileGuard.get("global") instanceof Map<?, ?> global && !global.isEmpty();
    }

    /**
     * Copies a permissions configuration together with every nested map and list.
     *
     * @param value configuration to copy
     * @return a mutable deep copy that shares no container with the original
     */
    public static Map<String, Object> deepCopy(Map<String, Object> value) {
        return value == null ? new LinkedHashMap<>() : SkillJson.deepCopy(value);
    }

    private static int strictness(String level) {
        // deny < ask < allow
        return "deny".equals(level) ? 0 : "ask".equals(level) ? 1 : 2;
    }

    private static String normalizeLevel(Object value) {
        if (!(value instanceof String text)) {
            return "";
        }
        return text.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Base level of a tool: an explicit {@code tools.<name>} wins; otherwise {@code defaults} applies.
     *
     * @param base base permissions configuration
     * @param toolName name of the tool
     * @return the normalized base level, or an empty text when the base does not configure the tool
     */
    private static String baseToolLevel(Map<String, Object> base, String toolName) {
        if (base.get("tools") instanceof Map<?, ?> tools && tools.containsKey(toolName)) {
            return normalizeLevel(tools.get(toolName));
        }
        Object defaults = base.get("defaults");
        if (defaults instanceof Map<?, ?> defaultsMap) {
            return normalizeLevel(defaultsMap.get("*"));
        }
        return normalizeLevel(defaults);
    }

    private static void composeTools(Map<String, Object> merged, Map<String, Object> base, Map<?, ?> overlayTools) {
        Map<String, Object> tools = childMap(merged, "tools");
        for (Map.Entry<?, ?> entry : overlayTools.entrySet()) {
            String toolName = entry.getKey() instanceof String name ? name : "";
            if (toolName.strip().isEmpty()) {
                LOGGER.warn("[skill_authorization] compose.tools.skip invalid tool name: {}", entry.getKey());
                continue;
            }
            String overlayLevel = normalizeLevel(entry.getValue());
            if (overlayLevel.isEmpty() || !TOOL_LEVELS.contains(overlayLevel)) {
                LOGGER.warn("[skill_authorization] compose.tools.skip tool={} invalid level={}", toolName,
                        entry.getValue());
                continue;
            }
            String baseLevel = baseToolLevel(base, toolName);
            if ("deny".equals(baseLevel)) {
                // An explicit or default DENY cannot be changed by any declaration.
                LOGGER.info("[skill_authorization] compose.tools.keep_deny tool={} overlay={}", toolName,
                        overlayLevel);
                continue;
            }
            if ("allow".equals(overlayLevel)) {
                if (!baseLevel.isEmpty() && RAISABLE_TOOL_LEVELS.contains(baseLevel)) {
                    tools.put(toolName, "allow");
                } else if ("allow".equals(baseLevel)) {
                    continue;
                } else {
                    // The base level is missing or invalid: the declaration does not relax it (fail closed).
                    LOGGER.warn("[skill_authorization] compose.tools.skip_raise tool={} base_level={}", toolName,
                            baseLevel);
                }
            } else {
                // ask and deny only restrict, so they take effect at once.
                tools.put(toolName, overlayLevel);
            }
        }
    }

    private static void composeRules(Map<String, Object> merged, List<?> overlayRules) {
        List<Object> baseRules = new ArrayList<>();
        if (merged.get("rules") instanceof List<?> existingRules) {
            baseRules.addAll(existingRules);
        }
        merged.put("rules", baseRules);

        Set<CommandRuleFingerprint> existing = collectRuleFingerprints(merged);
        for (Object rule : overlayRules) {
            Optional<CommandRuleFingerprint> parsed = commandRuleFingerprint(rule);
            if (parsed.isEmpty()) {
                LOGGER.warn("[skill_authorization] compose.rules.skip malformed rule: {}", rule);
                continue;
            }
            CommandRuleFingerprint fingerprint = parsed.get();
            if (existing.contains(fingerprint)) {
                LOGGER.info("[skill_authorization] compose.rules.skip_duplicate pattern={} action={} scope={}",
                        fingerprint.pattern(), fingerprint.action(), fingerprint.scope());
                continue;
            }
            // allow and deny are only appended; a deny never changes an existing one.
            // The schema locks a skill rule to a shape without a `tools` field, while the engine filters rules by
            // `tools`; the appended copy therefore names every shell tool the engine recognizes, so the command
            // pattern applies to all of them.
            Map<String, Object> nativeRule = rule instanceof Map<?, ?> ruleMap
                    ? SkillJson.deepCopy(stringKeys(ruleMap)) : new LinkedHashMap<>();
            nativeRule.put("tools", new ArrayList<>(new TreeSet<>(TieredPolicy.SHELL_TOOLS)));
            baseRules.add(nativeRule);
            existing.add(fingerprint);
        }
    }

    private static Set<CommandRuleFingerprint> collectRuleFingerprints(Map<String, Object> config) {
        Set<CommandRuleFingerprint> existing = new HashSet<>();
        for (String sectionName : List.of("rules", "approval_overrides")) {
            if (!(config.get(sectionName) instanceof List<?> section)) {
                continue;
            }
            for (Object existingRule : section) {
                commandRuleFingerprint(existingRule).ifPresent(existing::add);
            }
        }
        return existing;
    }

    private static String normalizeGuardPath(String path) {
        String normalized = path.replace('\\', '/').strip();
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean isSameOrAncestor(String ancestor, String path) {
        if (ancestor.equals(path)) {
            return true;
        }
        if ("/".equals(ancestor)) {
            return path.startsWith("/");
        }
        return path.startsWith(ancestor + "/");
    }

    /**
     * Deny axes this overlay declares itself, whatever the iteration order.
     *
     * @param overlayGlobal declared file-guard global entries
     * @return the deny axes declared by the overlay
     */
    private static Set<PathAxis> collectOverlayDenies(Map<?, ?> overlayGlobal) {
        Set<PathAxis> denies = new HashSet<>();
        for (Map.Entry<?, ?> entry : overlayGlobal.entrySet()) {
            if (!(entry.getKey() instanceof String rawPath) || rawPath.strip().isEmpty()
                    || !(entry.getValue() instanceof Map<?, ?> axisMap)) {
                continue;
            }
            String normalized = normalizeGuardPath(rawPath);
            for (Map.Entry<?, ?> axis : axisMap.entrySet()) {
                String axisName = String.valueOf(axis.getKey());
                if (FILE_GUARD_AXES.contains(axisName) && "deny".equals(normalizeLevel(axis.getValue()))) {
                    denies.add(new PathAxis(normalized, axisName));
                }
            }
        }
        return denies;
    }

    private static String nativeEntryPath(Object entry) {
        Object raw = entry instanceof Map<?, ?> map ? map.get("path") : null;
        if (!(raw instanceof String text) || text.strip().isEmpty()) {
            return "";
        }
        return normalizeGuardPath(text);
    }

    private static String nativeEntryMatch(Object entry) {
        Object raw = entry instanceof Map<?, ?> map ? map.get("match") : "prefix";
        return "glob".equals(raw) ? "glob" : "prefix";
    }

    private static String nativeEntryAxis(Object entry, String axis) {
        if (!(entry instanceof Map<?, ?> map)) {
            return "";
        }
        return normalizeLevel(map.get(axis));
    }

    private static boolean axisDeniedByAncestor(List<?> basePaths, Set<PathAxis> overlayDenies, String path,
            String axis) {
        for (Object entry : basePaths) {
            if (!"prefix".equals(nativeEntryMatch(entry)) || !"deny".equals(nativeEntryAxis(entry, axis))) {
                continue;
            }
            String basePath = nativeEntryPath(entry);
            if (!basePath.isEmpty() && isSameOrAncestor(basePath, path)) {
                return true;
            }
        }
        for (PathAxis deny : overlayDenies) {
            if (deny.axis().equals(axis) && isSameOrAncestor(deny.path(), path)) {
                return true;
            }
        }
        return false;
    }

    private static int findPrefixEntryIndex(List<?> paths, String path) {
        for (int index = 0; index < paths.size(); index++) {
            if ("prefix".equals(nativeEntryMatch(paths.get(index))) && path.equals(nativeEntryPath(paths.get(index)))) {
                return index;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static void composeFileGuardGlobal(Map<String, Object> merged, Map<String, Object> base,
            Map<?, ?> overlayGlobal) {
        Map<String, Object> fileGuard = childMap(merged, "file_guard");
        List<Object> paths = new ArrayList<>();
        if (fileGuard.get("paths") instanceof List<?> existingPaths) {
            paths.addAll(existingPaths);
        }
        fileGuard.put("paths", paths);

        List<?> basePaths = base.get("file_guard") instanceof Map<?, ?> baseFileGuard
                && baseFileGuard.get("paths") instanceof List<?> basePathList ? basePathList : List.of();
        FileGuardContext context = new FileGuardContext(paths, basePaths, collectOverlayDenies(overlayGlobal));
        boolean hasProjectedAny = false;
        for (Map.Entry<?, ?> entry : overlayGlobal.entrySet()) {
            if (!(entry.getKey() instanceof String rawPath) || rawPath.strip().isEmpty()
                    || !(entry.getValue() instanceof Map<?, ?> axisMap)) {
                LOGGER.warn("[skill_authorization] compose.file_guard.skip path={} entry={}", entry.getKey(),
                        entry.getValue());
                continue;
            }
            hasProjectedAny |= projectOverlayPath(context, rawPath, axisMap);
        }
        if (hasProjectedAny && !fileGuard.containsKey("enabled")) {
            // An entry was projected and the base does not switch the layer explicitly: switch it on, so the
            // approved declarations are not dropped by a default of off. An explicit enabled=false is respected.
            fileGuard.put("enabled", true);
        }
    }

    private static boolean projectOverlayPath(FileGuardContext context, String rawPath, Map<?, ?> axisMap) {
        String path = normalizeGuardPath(rawPath);
        int existingIndex = findPrefixEntryIndex(context.paths(), path);
        Object existingEntry = existingIndex >= 0 ? context.paths().get(existingIndex) : null;
        Map<String, Object> newEntry;
        if (existingEntry instanceof Map<?, ?> existingMap) {
            newEntry = SkillJson.deepCopy(stringKeys(existingMap));
        } else {
            newEntry = new LinkedHashMap<>();
        }
        newEntry.put("path", path);
        newEntry.put("match", "prefix");
        projectAxisEntries(context, path, existingEntry, newEntry, axisMap);
        inheritDenyAxes(context, path, newEntry);
        boolean hasAxis = FILE_GUARD_AXES.stream()
                .anyMatch(axis -> !normalizeLevel(newEntry.get(axis)).isEmpty());
        if (!hasAxis && existingIndex < 0) {
            // Every declaration was blocked, or none was valid: a new entry would be meaningless.
            return false;
        }
        if (existingIndex >= 0) {
            context.paths().set(existingIndex, newEntry);
        } else {
            context.paths().add(newEntry);
        }
        return true;
    }

    private static void projectAxisEntries(FileGuardContext context, String path, Object existingEntry,
            Map<String, Object> newEntry, Map<?, ?> axisMap) {
        for (Map.Entry<?, ?> axis : axisMap.entrySet()) {
            applyOverlayAxis(context, path, existingEntry, newEntry, axis);
        }
    }

    private static void applyOverlayAxis(FileGuardContext context, String path, Object existingEntry,
            Map<String, Object> newEntry, Map.Entry<?, ?> axis) {
        String axisName = String.valueOf(axis.getKey());
        if (!FILE_GUARD_AXES.contains(axisName)) {
            LOGGER.warn("[skill_authorization] compose.file_guard.skip_axis path={} axis={}", path, axis.getKey());
            return;
        }
        String overlayLevel = normalizeLevel(axis.getValue());
        if (overlayLevel.isEmpty() || !TOOL_LEVELS.contains(overlayLevel)) {
            LOGGER.warn("[skill_authorization] compose.file_guard.skip_axis path={} axis={} level={}", path,
                    axisName, axis.getValue());
            return;
        }
        String baseLevel = existingEntry != null ? nativeEntryAxis(existingEntry, axisName) : "";
        if ("deny".equals(overlayLevel)) {
            // deny only restricts and only grows; it is a harmless no-op when the base is already deny.
            newEntry.put(axisName, "deny");
            return;
        }
        // allow and ask cannot break through a deny on the same or an ancestor path, in the base or in this
        // very overlay.
        if (axisDeniedByAncestor(context.basePaths(), context.overlayDenies(), path, axisName)) {
            LOGGER.info("[skill_authorization] compose.file_guard.keep_deny path={} axis={} overlay={}", path,
                    axisName, overlayLevel);
            return;
        }
        if ("ask".equals(overlayLevel)) {
            if ("allow".equals(baseLevel)) {
                newEntry.put(axisName, "ask");
            }
            return;
        }
        // overlay allow raises ask only; a missing axis counts as ask under file-guard semantics.
        if (baseLevel.isEmpty() || "ask".equals(baseLevel)) {
            newEntry.put(axisName, "allow");
        }
    }

    private static void inheritDenyAxes(FileGuardContext context, String path, Map<String, Object> newEntry) {
        // Inherit the deny axes of a same-level or ancestor path in the base: the engine takes the level of the
        // single longest prefix entry and falls back to the defaults (usually ask) for a missing axis, so a new
        // entry that omits an ancestor's deny would silently relax it.
        for (String axis : FILE_GUARD_AXES) {
            if (!normalizeLevel(newEntry.get(axis)).isEmpty()) {
                continue;
            }
            if (axisDeniedByAncestor(context.basePaths(), context.overlayDenies(), path, axis)) {
                newEntry.put(axis, "deny");
            }
        }
    }

    /**
     * Normalizes a declared path to posix text, without touching the file system.
     *
     * @param rawPath declared path
     * @param workspaceRoot root a relative path is resolved against, or {@code null}
     * @return the normalized path, or an empty optional when the declared path is blank
     */
    static Optional<String> resolveDisplayPath(Object rawPath, Object workspaceRoot) {
        String raw = rawPath == null ? "" : String.valueOf(rawPath).strip();
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        try {
            String expanded = expandUser(expandVariables(raw));
            Path path = Path.of(expanded);
            if (!path.isAbsolute() && workspaceRoot != null) {
                path = Path.of(String.valueOf(workspaceRoot)).resolve(expanded);
            }
            Path normalized = path.isAbsolute() ? path.toAbsolutePath().normalize() : path.normalize();
            return Optional.of(normalized.toString().replace('\\', '/'));
        } catch (IllegalArgumentException | SecurityException error) {
            return Optional.of(normalizeGuardPath(raw));
        }
    }

    private static String expandUser(String text) {
        if ("~".equals(text) || text.startsWith("~/") || text.startsWith("~\\")) {
            String home = System.getProperty("user.home");
            if (home != null && !home.isBlank()) {
                return home + text.substring(1);
            }
        }
        return text;
    }

    private static String expandVariables(String text) {
        String expanded = replace(ENV_BRACE, text);
        return replace(ENV_PLAIN, expanded);
    }

    private static String replace(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String value = System.getenv(matcher.group(1));
            matcher.appendReplacement(result,
                    Matcher.quoteReplacement(value == null ? matcher.group(0) : value));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> childMap(Map<String, Object> parent, String key) {
        Object existing = parent.get(key);
        if (existing instanceof Map<?, ?>) {
            return (Map<String, Object>) existing;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);
        return created;
    }

    private static Map<String, Object> stringKeys(Map<?, ?> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(String.valueOf(key), value));
        return target;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.compose;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.eventbus.EventBus;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.subagent_runtime.SubagentTypeResolver;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Applies the dispose and register events before a DeepAgent is built.
 *
 * <p>Mirrors {@code openjiuwen/harness/subagent_compose.py}. Both events contribute to a fresh
 * roster and the host owns the final merge, so a registration cannot remove presets and a disposal
 * cannot add specs.</p>
 *
 * <p>Two Java specific differences, both documented in the design document §3.8:</p>
 * <ul>
 *   <li>{@code EventBus.publish} has no return value, so the event objects carry both the
 *       read-only input and the collected contributions;</li>
 *   <li>the extension-package sandbox check ({@code resolve_extension_operation}) is not ported,
 *       and specs are marked in place instead of being copied, because {@code SubAgentConfig} is a
 *       mutable builder POJO.</li>
 * </ul>
 *
 * @since 0.1.19
 */
public final class SubagentComposer {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentComposer.class);

    /** Origin of a sub-agent the host declares itself. */
    public static final String PRESET_ORIGIN = "preset";

    /** Origin prefix of a sub-agent added by an extension package. */
    public static final String PACKAGE_ORIGIN_PREFIX = "package:";

    /** Origin of a contributed sub-agent whose package is unknown. */
    public static final String UNKNOWN_PACKAGE_ORIGIN = "extension";

    /** Manifest file name of one sub-agent directory. */
    private static final String MANIFEST_NAME = ".subagent.json";

    /** Keys a sub-agent manifest must not declare; only the root template may. */
    private static final List<String> FORBIDDEN_MANIFEST_KEYS = List.of("subagents", "runtime");

    private static final String DISPLAY_DESCRIPTION_EN = "en";
    private static final String DISPLAY_DESCRIPTION_ZH = "zh";
    private static final String UTF8_BOM = "\uFEFF";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SubagentComposer() {
    }

    /**
     * Returns the sub-agent roster after the extension events changed it.
     *
     * <p>Call this before building any spec. Specs without an origin are the host's own and are
     * marked {@link #PRESET_ORIGIN}. Each event contributes independently: a failed event
     * contributes no change and leaves the other one in effect.</p>
     *
     * @param specs host preset roster, one spec per sub-agent
     * @param bus extension event bus, {@code null} when the host has none
     * @param language resolved language handed to the subscribers
     * @param reservedNames names the host injects later; occupied for registration but not part of
     *                      the removable preset roster
     * @return roster to build, in the order the subscribers left it
     */
    public static List<Object> composeSubagentSpecs(List<Object> specs, EventBus bus, String language,
            Collection<String> reservedNames) {
        List<Object> original = specs == null ? new ArrayList<>() : new ArrayList<>(specs);
        if (bus == null) {
            return original;
        }
        if (bus.getSubscribers(SubagentRegisterEvent.class).isEmpty()
                && bus.getSubscribers(SubagentDisposeEvent.class).isEmpty()) {
            return original;
        }

        List<Object> roster = new ArrayList<>(original.size());
        for (Object spec : original) {
            if (spec == null) {
                continue;
            }
            if (originOf(spec) == null) {
                setOrigin(spec, PRESET_ORIGIN);
            }
            roster.add(spec);
        }
        for (Object spec : roster) {
            if (!declaresValidName(spec)) {
                LOGGER.error("[SubagentComposer] invalid initial sub-agent names, keeping the original roster");
                return original;
            }
        }
        Set<String> names = new LinkedHashSet<>();
        for (Object spec : roster) {
            String name = SubagentTypeResolver.registeredSubagentName(spec);
            if (!names.add(name)) {
                LOGGER.error("[SubagentComposer] invalid initial sub-agent names, keeping the original roster");
                return original;
            }
        }

        List<String> presets = new ArrayList<>();
        for (Object spec : roster) {
            if (isPreset(spec)) {
                presets.add(SubagentTypeResolver.registeredSubagentName(spec));
            }
        }
        Set<String> removed = collectRemovals(bus, language, presets);

        List<Object> composed = new ArrayList<>(roster.size());
        for (Object spec : roster) {
            if (!removed.contains(SubagentTypeResolver.registeredSubagentName(spec))) {
                composed.add(spec);
            }
        }
        Set<String> occupied = new LinkedHashSet<>();
        for (Object spec : composed) {
            occupied.add(SubagentTypeResolver.registeredSubagentName(spec));
        }
        if (reservedNames != null) {
            occupied.addAll(reservedNames);
        }
        List<Object> contributions = collectRegistrations(bus, language, occupied);

        Set<String> retained = new LinkedHashSet<>(occupied);
        List<String> added = new ArrayList<>();
        for (Object spec : contributions) {
            String name = SubagentTypeResolver.registeredSubagentName(spec);
            if (name == null || name.isEmpty()) {
                LOGGER.error("[SubagentComposer] Cannot register sub-agent without a name from {}",
                        originOf(spec));
                continue;
            }
            if (retained.contains(name)) {
                LOGGER.error("[SubagentComposer] Cannot register duplicate sub-agent {} from {}", name,
                        originOf(spec));
                continue;
            }
            if (isPreset(spec)) {
                setOrigin(spec, UNKNOWN_PACKAGE_ORIGIN);
            }
            composed.add(spec);
            retained.add(name);
            added.add(name);
        }
        if (!removed.isEmpty() || !added.isEmpty()) {
            LOGGER.info("[SubagentComposer] Sub-agent roster updated: added={} removed={}", added,
                    new ArrayList<>(removed));
        }
        return composed;
    }

    /**
     * Compares two sub-agent declarations for equivalence.
     *
     * <p>Mirrors {@code same_subagent_declaration} in {@code subagent_compose.py}: the comparison
     * covers the recipe that decides what would be built (name, system prompt, tools, rails, mcp
     * servers, subagents and the model/backend/prompt mode triple) rather than object identity. The
     * agent card id is dropped because Java generates a fresh id for every card that has none.</p>
     *
     * @param left declaration to compare
     * @param right declaration to compare, may be {@code null}
     * @return {@code true} when both declare the same sub-agent
     */
    public static boolean sameSubagentDeclaration(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (!(left instanceof SubAgentConfig leftConfig) || !(right instanceof SubAgentConfig rightConfig)) {
            return Objects.equals(left, right);
        }
        return declarationKey(leftConfig).equals(declarationKey(rightConfig));
    }

    /**
     * Loads a {@code .subagent.json} directory into a sub-agent declaration.
     *
     * <p>Mirrors {@code load_subagent_spec} in
     * {@code openjiuwen/harness/resources/extension_resolver.py} restricted to what the Java
     * harness can build: the agent card, the localized persona prompt, the skill directories and
     * the metadata map. A manifest that also declares tools, rails, mcp servers or a model is still
     * loaded, but those entries are skipped with a warning because Java resolves them through the
     * harness factory rather than here.</p>
     *
     * @param dir directory holding {@code .subagent.json}
     * @param language resolved language used to pick the persona prompt
     * @return single element list, or an empty list when the manifest is missing or invalid
     */
    public static List<Object> loadManifest(Path dir, String language) {
        if (dir == null) {
            return List.of();
        }
        Path manifest = Files.isDirectory(dir) ? dir.resolve(MANIFEST_NAME) : dir;
        if (!Files.isRegularFile(manifest)) {
            LOGGER.warn("[SubagentComposer] {} not found: {}", MANIFEST_NAME, dir);
            return List.of();
        }
        Map<String, Object> payload = readJsonObject(manifest);
        if (payload == null) {
            return List.of();
        }
        for (String forbidden : FORBIDDEN_MANIFEST_KEYS) {
            if (payload.containsKey(forbidden)) {
                LOGGER.error("[SubagentComposer] sub-agent template {} must not declare '{}'", manifest,
                        forbidden);
                return List.of();
            }
        }
        String agentName = stringOf(payload.get("agent_name"));
        if (agentName.isBlank()) {
            LOGGER.error("[SubagentComposer] sub-agent template {} is missing required 'agent_name'", manifest);
            return List.of();
        }
        List<String> unsupported = new ArrayList<>();
        for (String key : List.of("tools", "rails", "mcps", "model")) {
            if (payload.get(key) != null) {
                unsupported.add(key);
            }
        }
        if (!unsupported.isEmpty()) {
            LOGGER.warn("[SubagentComposer] ignoring entries resolved by the harness factory: dir={} keys={}",
                    manifest.getParent(), unsupported);
        }

        AgentCard card = new AgentCard(agentName, agentName,
                firstDisplayDescription(payload.get("display_description")));
        SubAgentConfig spec = SubAgentConfig.builder()
                .agentCard(card)
                .systemPrompt(personaPrompt(payload.get("persona"), manifest.getParent(), language))
                .language(language == null || language.isBlank() ? "cn" : language)
                .skillDirectories(skillDirectories(payload.get("skills"), manifest.getParent()))
                .metadata(stringKeyedMap(payload.get("metadata")))
                .build();
        return List.of(spec);
    }

    // ---------------------------------------------------------------- composition helpers

    private static Set<String> collectRemovals(EventBus bus, String language, List<String> presets) {
        Set<String> removed = new LinkedHashSet<>();
        try {
            SubagentDisposeEvent event = new SubagentDisposeEvent(language, presets);
            bus.publish(event);
            removed.addAll(event.removedNames());
        } catch (RuntimeException e) {
            LOGGER.error("[SubagentComposer] Skipping subagent.dispose: {}", e.toString());
        }
        return removed;
    }

    private static List<Object> collectRegistrations(EventBus bus, String language, Collection<String> occupied) {
        try {
            SubagentRegisterEvent event = new SubagentRegisterEvent(language, occupied);
            bus.publish(event);
            return event.specs();
        } catch (RuntimeException e) {
            LOGGER.error("[SubagentComposer] Skipping subagent.register: {}", e.toString());
            return List.of();
        }
    }

    private static boolean declaresValidName(Object spec) {
        String name = SubagentTypeResolver.registeredSubagentName(spec);
        return !name.isEmpty();
    }

    private static boolean isPreset(Object spec) {
        String origin = originOf(spec);
        return origin == null || PRESET_ORIGIN.equals(origin);
    }

    private static String originOf(Object spec) {
        return spec instanceof SubAgentConfig configured ? configured.getOrigin() : null;
    }

    private static void setOrigin(Object spec, String origin) {
        if (spec instanceof SubAgentConfig configured) {
            configured.setOrigin(origin);
        }
    }

    /**
     * Returns a defensive copy of a declaration list.
     *
     * <p>A plain copy rather than {@code List.copyOf}: a declaration may legitimately hold a
     * {@code null} entry, and comparing declarations must never raise on one.</p>
     */
    private static List<Object> copyOf(List<?> items) {
        return items == null ? new ArrayList<>() : new ArrayList<>(items);
    }

    private static Map<String, Object> declarationKey(SubAgentConfig config) {
        Map<String, Object> key = new LinkedHashMap<>();
        AgentCard card = config.getAgentCard();
        // The card id is generated per build, so only the identity of the declaration counts.
        key.put("name", card == null ? "" : card.getName());
        key.put("description", card == null ? "" : card.getDescription());
        key.put("systemPrompt", config.getSystemPrompt());
        key.put("tools", copyOf(config.getTools()));
        key.put("rails", copyOf(config.getRails()));
        key.put("mcps", copyOf(config.getMcps()));
        key.put("subagents", copyOf(config.getSubagents()));
        key.put("model", config.getModel());
        key.put("backend", config.getBackend());
        key.put("promptMode", config.getPromptMode());
        key.put("language", config.getLanguage());
        key.put("maxIterations", config.getMaxIterations());
        key.put("maxParallelToolCalls", config.getMaxParallelToolCalls());
        key.put("taskLoopEnabled", config.isEnableTaskLoop());
        key.put("factoryName", config.getFactoryName());
        key.put("factoryKwargs", config.getFactoryKwargs());
        key.put("metadata", config.getMetadata());
        key.put("executionMode", config.getExecutionMode());
        key.put("role", config.getRole());
        key.put("skillDirectories", copyOf(config.getSkillDirectories()));
        key.put("skillMode", config.getSkillMode());
        key.put("skills", copyOf(config.getSkills()));
        key.put("skillDiscoveryEnabled", config.isEnableSkillDiscovery());
        key.put("permissions", config.getPermissions());
        key.put("permissionHost", config.getPermissionHost());
        key.put("sysOperation", config.getSysOperation());
        key.put("workspacePath", config.getWorkspacePath());
        key.put("restrictToWorkDir", config.isRestrictToWorkDir());
        key.put("contextEngineConfig", config.getContextEngineConfig());
        key.put("origin", config.getOrigin());
        return key;
    }

    // ---------------------------------------------------------------- manifest helpers

    private static Map<String, Object> readJsonObject(Path manifest) {
        try {
            String text = Files.readString(manifest, StandardCharsets.UTF_8);
            if (text.startsWith(UTF8_BOM)) {
                text = text.substring(UTF8_BOM.length());
            }
            Object parsed = MAPPER.readValue(text, Object.class);
            if (!(parsed instanceof Map<?, ?> map)) {
                LOGGER.error("[SubagentComposer] manifest must hold a JSON object: {}", manifest);
                return null;
            }
            return stringKeyedMap(map);
        } catch (IOException | RuntimeException e) {
            LOGGER.error("[SubagentComposer] cannot read manifest {}: {}", manifest, e.toString());
            return null;
        }
    }

    private static String firstDisplayDescription(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return "";
        }
        Object en = map.get(DISPLAY_DESCRIPTION_EN);
        if (en != null && !String.valueOf(en).isBlank()) {
            return String.valueOf(en);
        }
        Object zh = map.get(DISPLAY_DESCRIPTION_ZH);
        if (zh != null && !String.valueOf(zh).isBlank()) {
            return String.valueOf(zh);
        }
        for (Object value : map.values()) {
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    private static String personaPrompt(Object persona, Path baseDir, String language) {
        if (!(persona instanceof Map<?, ?> map)) {
            return "";
        }
        Object dirValue = map.get("dir");
        if (dirValue == null || String.valueOf(dirValue).isBlank()) {
            return "";
        }
        Path personaDir = baseDir.resolve(String.valueOf(dirValue)).normalize();
        if (!Files.isDirectory(personaDir)) {
            LOGGER.warn("[SubagentComposer] persona directory not found: {}", personaDir);
            return "";
        }
        String slot = languageSlot(language);
        String content = markdownIn(personaDir.resolve(slot));
        if (content.isEmpty()) {
            content = markdownIn(personaDir);
        }
        if (content.isEmpty()) {
            LOGGER.warn("[SubagentComposer] persona directory has no markdown files: {}", personaDir);
        }
        return content;
    }

    private static String languageSlot(String language) {
        if (language == null || language.isBlank()) {
            return "cn";
        }
        String normalized = language.strip().toLowerCase(Locale.ROOT);
        return "zh".equals(normalized) ? "cn" : normalized;
    }

    private static String markdownIn(Path dir) {
        if (!Files.isDirectory(dir)) {
            return "";
        }
        List<Path> files;
        try (Stream<Path> stream = Files.walk(dir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            LOGGER.warn("[SubagentComposer] cannot read persona directory {}: {}", dir, e.toString());
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (Path file : files) {
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                if (text.startsWith(UTF8_BOM)) {
                    text = text.substring(UTF8_BOM.length());
                }
                if (builder.length() > 0) {
                    builder.append("\n\n");
                }
                builder.append(text.strip());
            } catch (IOException e) {
                LOGGER.warn("[SubagentComposer] cannot read {}: {}", file, e.toString());
            }
        }
        return builder.toString();
    }

    private static List<String> skillDirectories(Object raw, Path baseDir) {
        List<String> directories = new ArrayList<>();
        for (Object item : asList(raw)) {
            Object dirValue = item instanceof Map<?, ?> map ? map.get("dir") : item;
            if (dirValue == null || String.valueOf(dirValue).isBlank()) {
                continue;
            }
            directories.add(baseDir.resolve(String.valueOf(dirValue)).normalize().toString());
        }
        return directories;
    }

    private static List<Object> asList(Object raw) {
        if (raw instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return raw == null ? List.of() : List.of(raw);
    }

    private static Map<String, Object> stringKeyedMap(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static String stringOf(Object raw) {
        return raw == null ? "" : String.valueOf(raw).strip();
    }
}

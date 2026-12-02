/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.guard;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.openjiuwen.core.common.logging.Loggers;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Trust declarations for the tool-result context-poisoning guard.
 *
 * <p>This is the only control surface of the guard: tools listed in
 * {@code trusted_tools} bypass the pipeline, every other tool (local tools
 * included) goes through it. The declarations live in one YAML file.
 * {@link #loadDefault()} reads {@value #DEFAULT_CONFIG_RESOURCE} from the
 * classpath, or the file named by the {@value #CONFIG_PATH_ENV} environment
 * variable when that is set. A per-agent JSON value nested under
 * {@code tool_result_guard} uses the same keys ({@code enabled},
 * {@code trusted_tools}).</p>
 *
 * @since 0.1.19
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ToolResultGuardConfig {
    /** Classpath location of the shipped trust declarations. */
    public static final String DEFAULT_CONFIG_RESOURCE =
            "com/openjiuwen/core/singleagent/guard/tool_result_guard.yaml";

    /** Environment variable naming a trust declaration file that replaces the shipped one. */
    public static final String CONFIG_PATH_ENV = "OPENJIUWEN_TOOL_RESULT_GUARD_CONFIG";

    private static final String ENABLED_KEY = "enabled";
    private static final String TRUSTED_TOOLS_KEY = "trusted_tools";

    private static volatile ToolResultGuardConfig defaultConfig;

    private boolean enabled = true;
    private Set<String> trustedTools = new LinkedHashSet<>();

    /**
     * Create declarations with the guard enabled and nothing trusted.
     */
    public ToolResultGuardConfig() {
    }

    /**
     * Create declarations.
     *
     * @param isEnabled whether the guard pipeline runs at all
     * @param trustedTools tool names whose results bypass the pipeline
     */
    public ToolResultGuardConfig(boolean isEnabled, Collection<String> trustedTools) {
        this.enabled = isEnabled;
        setTrustedTools(trustedTools);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean isEnabled) {
        this.enabled = isEnabled;
    }

    /**
     * Return the trusted tool names.
     *
     * @return an independent copy of the declared names
     */
    public Set<String> getTrustedTools() {
        return new LinkedHashSet<>(trustedTools);
    }

    @JsonAlias("trustedTools")
    public void setTrustedTools(Collection<String> trustedTools) {
        Set<String> normalized = new LinkedHashSet<>();
        if (trustedTools != null) {
            for (String toolName : trustedTools) {
                if (toolName != null && !toolName.isBlank()) {
                    normalized.add(toolName.strip());
                }
            }
        }
        this.trustedTools = normalized;
    }

    /**
     * Decide whether a tool result bypasses the guard pipeline.
     *
     * @param toolName tool name the model called; may be {@code null}
     * @return {@code true} only when the exact name is declared trusted
     */
    public boolean isTrusted(String toolName) {
        return toolName != null && !toolName.isBlank() && trustedTools.contains(toolName.strip());
    }

    /**
     * Load the process-wide trust declarations.
     *
     * <p>Resolution order: the file named by {@value #CONFIG_PATH_ENV}, then
     * {@value #DEFAULT_CONFIG_RESOURCE}. A missing or malformed file yields the
     * guard enabled with nothing trusted, so a broken declaration never widens
     * the bypass.</p>
     *
     * @return the default declarations, never {@code null}
     */
    public static ToolResultGuardConfig loadDefault() {
        ToolResultGuardConfig cached = defaultConfig;
        if (cached != null) {
            return cached;
        }
        synchronized (ToolResultGuardConfig.class) {
            if (defaultConfig == null) {
                defaultConfig = resolveDefault();
            }
            return defaultConfig;
        }
    }

    /**
     * Load trust declarations from one YAML file.
     *
     * @param path file to read
     * @return the declarations; on any read or parse problem the fail-closed defaults
     */
    public static ToolResultGuardConfig load(Path path) {
        try {
            Object loaded;
            try (InputStream stream = Files.newInputStream(path)) {
                loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(stream);
            }
            return fromMap(loaded instanceof Map<?, ?> map ? map : Map.of());
        } catch (YAMLException | IllegalArgumentException | IOException exception) {
            Loggers.AGENT.warning("event=tool_result_guard_config_invalid path={} reason={}",
                    path, exception.getMessage());
            return new ToolResultGuardConfig();
        }
    }

    /**
     * Resolve a path override with the same fail-closed defaults as {@link #load(Path)}.
     *
     * <p>Path parsing stays inside this method so an illegal path string cannot abort
     * agent construction.</p>
     *
     * @param override non-blank path from {@value #CONFIG_PATH_ENV}
     * @return the declarations, never {@code null}
     */
    static ToolResultGuardConfig loadOverride(String override) {
        try {
            return load(Path.of(override.strip()));
        } catch (IllegalArgumentException exception) {
            Loggers.AGENT.warning("event=tool_result_guard_config_invalid path={} reason={}",
                    override, exception.getMessage());
            return new ToolResultGuardConfig();
        }
    }

    private static ToolResultGuardConfig resolveDefault() {
        String override = System.getenv(CONFIG_PATH_ENV);
        if (override != null && !override.isBlank()) {
            return loadOverride(override);
        }
        try (InputStream stream = ToolResultGuardConfig.class.getClassLoader()
                .getResourceAsStream(DEFAULT_CONFIG_RESOURCE)) {
            if (stream == null) {
                Loggers.AGENT.warning(
                        "event=tool_result_guard_config_missing resource={} action=guard_enabled_no_trust",
                        DEFAULT_CONFIG_RESOURCE);
                return new ToolResultGuardConfig();
            }
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(stream);
            return fromMap(loaded instanceof Map<?, ?> map ? map : Map.of());
        } catch (YAMLException | IllegalArgumentException | IOException exception) {
            Loggers.AGENT.warning("event=tool_result_guard_config_invalid resource={} reason={}",
                    DEFAULT_CONFIG_RESOURCE, exception.getMessage());
            return new ToolResultGuardConfig();
        }
    }

    static ToolResultGuardConfig fromMap(Map<?, ?> raw) {
        ToolResultGuardConfig config = new ToolResultGuardConfig();
        Object enabled = raw.get(ENABLED_KEY);
        if (enabled instanceof Boolean isEnabledFlag) {
            config.setEnabled(isEnabledFlag);
        } else if (enabled != null) {
            throw new IllegalArgumentException(ENABLED_KEY + " must be a boolean: " + enabled);
        } else {
            // Key absent: keep the constructor default (guard on).
        }
        Object trusted = raw.get(TRUSTED_TOOLS_KEY);
        if (trusted instanceof List<?> list) {
            config.setTrustedTools(list.stream()
                    .filter(item -> item != null)
                    .map(item -> String.valueOf(item).strip())
                    .filter(name -> !name.isEmpty())
                    .toList());
        } else if (trusted != null) {
            throw new IllegalArgumentException(TRUSTED_TOOLS_KEY + " must be a list: " + trusted);
        } else {
            // Key absent: keep the constructor default (nothing trusted).
        }
        return config;
    }

    @Override
    public String toString() {
        return "ToolResultGuardConfig[enabled=" + enabled + ", trustedTools=" + trustedTools + "]";
    }
}

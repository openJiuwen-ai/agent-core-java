/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Path resolution for script records.
 *
 * <p>Script records are keyed by absolute path and looked up by exact equality, so a
 * write and a later execution of the same script must resolve to the same key. A
 * path that cannot be resolved is dropped rather than guessed.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardPaths {
    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    private static final String URI_SCHEME_SEPARATOR = "://";

    /**
     * Quoted strings, so a script path containing spaces stays one candidate.
     *
     * <p>Both quote characters are accepted, and the closing quote is required: an
     * unterminated quote falls through to the bare-token scan.</p>
     */
    private static final Pattern QUOTED_FRAGMENT = Pattern.compile("[\"']([^\"']+)[\"']");

    /**
     * Bare tokens delimited by whitespace or shell separators, keeping path characters
     * such as {@code . / ~ : - _}.
     */
    private static final Pattern BARE_FRAGMENT = Pattern.compile("[^\\s;&|()<>'\"`]+");

    private AgentGuardPaths() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Resolves a path candidate against the workspace root.
     *
     * <p>Relative candidates are resolved against {@code workspaceRoot}; when no root
     * is available they are resolved against the process working directory.</p>
     *
     * @param candidate     raw path text
     * @param workspaceRoot workspace root, may be {@code null}
     * @return absolute normalized path, or {@code null} when the candidate is unusable
     */
    static String resolve(String candidate, String workspaceRoot) {
        if (candidate == null || candidate.isBlank() || isUri(candidate)) {
            return null;
        }
        String trimmed = candidate.trim();
        if (trimmed.length() > 1 && (trimmed.charAt(0) == '"' || trimmed.charAt(0) == '\'')) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            Path path = Path.of(trimmed);
            if (!path.isAbsolute()) {
                Path base = basePath(workspaceRoot);
                path = base == null ? path.toAbsolutePath() : base.resolve(path);
            }
            return path.normalize().toAbsolutePath().toString();
        } catch (InvalidPathException exception) {
            LOGGER.debug("[agent-guard] unusable path candidate dropped: {}", exception.getMessage());
            return null;
        }
    }

    /**
     * Extracts the script fragments of a command text.
     *
     * <p>The command may reference a script in many shapes ({@code bash cleanup.sh},
     * {@code ./cleanup.sh --flag}, {@code sh -c "./cleanup.sh"},
     * {@code bash "my script.sh"}). Two shapes are recognized:</p>
     *
     * <ol>
     *   <li>a quoted string whose content ends with a script extension, so a path with
     *       spaces stays one candidate;</li>
     *   <li>a whitespace or shell separator delimited token ending with a script
     *       extension.</li>
     * </ol>
     *
     * @param commandText command text, may be {@code null}
     * @param extensions  accepted script extensions
     * @return script fragments in command order, without duplicates
     */
    static List<String> scriptFragments(String commandText, List<String> extensions) {
        List<String> fragments = new ArrayList<>();
        if (commandText == null || commandText.isBlank() || extensions == null || extensions.isEmpty()) {
            return fragments;
        }
        Set<String> seen = new LinkedHashSet<>();
        Matcher quoted = QUOTED_FRAGMENT.matcher(commandText);
        while (quoted.find()) {
            addFragment(quoted.group(1), extensions, seen, fragments);
        }
        Matcher bare = BARE_FRAGMENT.matcher(commandText);
        while (bare.find()) {
            addFragment(bare.group(), extensions, seen, fragments);
        }
        return fragments;
    }

    private static void addFragment(String raw, List<String> extensions, Set<String> seen, List<String> fragments) {
        String candidate = raw == null ? "" : raw.trim();
        if (candidate.isEmpty()) {
            return;
        }
        int separator = candidate.indexOf('=');
        if (separator > 0 && separator < candidate.length() - 1) {
            candidate = candidate.substring(separator + 1).trim();
        }
        if (hasScriptExtension(candidate, extensions) && seen.add(candidate)) {
            fragments.add(candidate);
        }
    }

    /**
     * Returns whether the path text ends with one of the accepted script extensions.
     *
     * @param pathText   path text, may be {@code null}
     * @param extensions accepted extensions, lower case and dot-prefixed
     * @return {@code true} when the extension matches
     */
    static boolean hasScriptExtension(String pathText, List<String> extensions) {
        if (pathText == null || pathText.isBlank() || extensions == null || extensions.isEmpty()) {
            return false;
        }
        String lower = pathText.toLowerCase(java.util.Locale.ROOT);
        for (String extension : extensions) {
            if (lower.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUri(String candidate) {
        int schemeIndex = candidate.indexOf(URI_SCHEME_SEPARATOR);
        if (schemeIndex <= 0) {
            return false;
        }
        for (int index = 0; index < schemeIndex; index++) {
            char current = candidate.charAt(index);
            if (!Character.isLetterOrDigit(current) && current != '+' && current != '.' && current != '-') {
                return false;
            }
        }
        return Character.isLetter(candidate.charAt(0));
    }

    private static Path basePath(String workspaceRoot) {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            return null;
        }
        try {
            return Path.of(workspaceRoot).toAbsolutePath().normalize();
        } catch (InvalidPathException exception) {
            LOGGER.debug("[agent-guard] unusable workspace root: {}", exception.getMessage());
            return null;
        }
    }
}

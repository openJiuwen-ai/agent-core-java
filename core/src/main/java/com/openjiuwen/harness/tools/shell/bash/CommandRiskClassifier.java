/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.shell.bash;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Classifies model-authored shell requests before approval and execution.
 *
 * <p>The class answers two questions. {@link #prohibitedReason(String)} names a command that is refused whatever
 * the permission policy says; {@link #classify(Map)} names the approval categories a command falls in, which the
 * permission policy may turn into a request for approval.
 *
 * @since 0.1.19
 */
public final class CommandRiskClassifier {
    /** Matches the start of a command or a shell separator, optionally followed by a system binary prefix. */
    private static final String COMMAND_BOUNDARY = "(^|[;&|\\s])(?:/(?:usr/)?(?:s?bin)/)?";

    private static final Pattern PRIVILEGE_COMMAND = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "(sudo|doas|pkexec|su)(?=\\s|$)");
    private static final Pattern SYSTEM_PACKAGE_COMMAND = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "(apt|apt-get|dnf|yum|zypper|pacman|apk|snap)(?=\\s|$)");
    private static final Pattern SYSTEM_CONTROL_COMMAND = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "(systemctl|service|shutdown|reboot|poweroff|mount|umount)(?=\\s|$)");
    private static final Pattern GLOBAL_INSTALL = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "((npm\\s+(?:install|i)\\s+[^;&|]*(?:--global|-g)(?=\\s|$))"
                    + "|(pnpm\\s+(?:add|install)\\s+[^;&|]*(?:--global|-g)(?=\\s|$))"
                    + "|(yarn\\s+global\\s+add(?=\\s|$)))");
    private static final Pattern DEPENDENCY_INSTALL = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "((npm|pnpm|yarn)\\s+(install|i|add|ci)|"
                    + "(pip|pip3|python(?:3)?\\s+-m\\s+pip)\\s+install|"
                    + "uv\\s+(sync|add|pip\\s+install)|cargo\\s+install|go\\s+install|"
                    + "(mvn|mvnw|\\./mvnw)\\s+[^;&|]*(package|install|verify)|"
                    + "(gradle|\\./gradlew)\\s+[^;&|]*(build|test|assemble))(?=\\s|$)");
    private static final Pattern NETWORK_ACCESS = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "(curl|wget|http|https|ssh|scp|sftp|rsync|nc|ncat|netcat|"
                    + "git\\s+(clone|fetch|pull|push)|"
                    + "npm\\s+(install|i|ci)|pnpm\\s+(install|add)|yarn\\s+(install|add)|"
                    + "pip(?:3)?\\s+install|python(?:3)?\\s+-m\\s+pip\\s+install|"
                    + "uv\\s+(sync|add|pip\\s+install)|cargo\\s+install|go\\s+install|"
                    + "(mvn|mvnw|\\./mvnw)\\s+[^;&|]*(package|install|verify)|"
                    + "(gradle|\\./gradlew)\\s+[^;&|]*(build|test|assemble))(?=\\s|$)");
    private static final Pattern SCRIPT_EXECUTION = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY
                    + "((bash|sh|zsh|python|python3|node|ruby|perl)\\s+[^;&|]*\\.(sh|py|js|rb|pl)|"
                    + "(bash|sh|zsh|python|python3|node|ruby|perl)\\s+-(c|e)|"
                    + "(npm|pnpm|yarn)\\s+(run\\s+[^;&|\\s]+|test|start|restart|stop)|"
                    + "(make|cmake|mvn|mvnw|gradle|cargo|go)\\s+[^;&|]+|"
                    + "java\\s+-jar|\\./[^;&|\\s]+)(?=\\s|$)");
    private static final Pattern DESTRUCTIVE_ROOT = Pattern.compile(
            "(?i)" + COMMAND_BOUNDARY + "rm\\s+[^;&|]*(--no-preserve-root|(^|\\s)/(?=\\s|$))");
    private static final Pattern FORK_BOMB = Pattern.compile("\\(\\)\\s*\\{[^}]*\\|[^}]*&[^}]*}");

    private CommandRiskClassifier() {
    }

    /** Approval categories surfaced to the permission rail. */
    public enum Risk {
        /** Package manager installs that pull remote dependencies. */
        DEPENDENCY_INSTALL,
        /** Commands that reach the network. */
        NETWORK_ACCESS,
        /** Interpreters, build tools and project-local executables. */
        SCRIPT_EXECUTION,
        /** Explicit writable paths outside the workspace. */
        OUTSIDE_WORKSPACE_WRITE
    }

    /**
     * Returns a reason when a command is forbidden even in full-access mode.
     *
     * @param command the command text as the model wrote it
     * @return the reason the command is forbidden, or an empty string when it is not
     */
    public static String prohibitedReason(String command) {
        String value = command == null ? "" : command.strip();
        if (value.isEmpty()) {
            return "command is required";
        }
        if (value.length() > 65_536 || value.indexOf('\u0000') >= 0) {
            return "command is too long or contains NUL";
        }
        if (PRIVILEGE_COMMAND.matcher(value).find()) {
            return "privilege escalation commands are disabled";
        }
        if (SYSTEM_PACKAGE_COMMAND.matcher(value).find() || GLOBAL_INSTALL.matcher(value).find()) {
            return "system-level or global dependency installation is disabled";
        }
        if (SYSTEM_CONTROL_COMMAND.matcher(value).find()) {
            return "system service and mount control commands are disabled";
        }
        if (DESTRUCTIVE_ROOT.matcher(value).find() || FORK_BOMB.matcher(value).find()) {
            return "destructive host commands are disabled";
        }
        return "";
    }

    /**
     * Determines the independent approval categories represented by tool arguments.
     *
     * @param arguments the arguments of the tool call; {@code null} reads as no arguments
     * @return the categories the call falls in, in a fixed order; empty when it falls in none
     */
    public static List<Risk> classify(Map<String, Object> arguments) {
        Map<String, Object> values = arguments == null ? Map.of() : arguments;
        String command = String.valueOf(values.getOrDefault("command", ""));
        List<Risk> risks = new ArrayList<>();
        if (DEPENDENCY_INSTALL.matcher(command).find()) {
            risks.add(Risk.DEPENDENCY_INSTALL);
        }
        if (NETWORK_ACCESS.matcher(command).find()) {
            risks.add(Risk.NETWORK_ACCESS);
        }
        if (SCRIPT_EXECUTION.matcher(command).find()) {
            risks.add(Risk.SCRIPT_EXECUTION);
        }
        Object writablePaths = values.get("writable_paths");
        if (writablePaths instanceof List<?> paths && !paths.isEmpty()) {
            risks.add(Risk.OUTSIDE_WORKSPACE_WRITE);
        }
        return List.copyOf(risks);
    }

    /**
     * Gives the stable lower-case values used in the WebUI interrupt context.
     *
     * @param arguments the arguments of the tool call; {@code null} reads as no arguments
     * @return the names of the categories in lower case, in the order {@link #classify} gives them
     */
    public static List<String> labels(Map<String, Object> arguments) {
        return classify(arguments).stream().map(risk -> risk.name().toLowerCase(Locale.ROOT)).toList();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Asks for approval when one shell call would remove many entries.
 *
 * <p>The guard reads the command and counts what it would remove. It reads directory listings and nothing else,
 * and changes nothing. It recognises {@code rm}, {@code rmdir}, {@code unlink}, the cmd {@code del}, {@code erase}
 * and {@code rd}, {@code find} with {@code -delete}, and the PowerShell {@code Remove-Item}. A call whose count
 * reaches the threshold asks; a call below it has nothing to say.
 *
 * <p>A count that cannot be completed asks as well: a target that holds an unexpanded variable, a directory that
 * cannot be read, a {@code find} expression the guard does not understand. A count that is only partly known is
 * never treated as below the threshold.
 *
 * <p>The guard does not read a soft-delete switch. The reference implementation counts only when its soft-delete
 * feature is on; the Java instance has no such feature, so reading the switch would leave the count off everywhere.
 *
 * @since 0.1.19
 */
public final class DeletionCountGuard implements PermissionComponent {

    /**
     * The rule of every answer this guard gives.
     */
    public static final String RULE = "del_guard:batch_delete";

    /**
     * The config key of the section that holds the threshold.
     */
    public static final String CONFIG_SECTION = "soft_delete";

    /**
     * The config key of the threshold inside the section.
     */
    public static final String CONFIG_THRESHOLD = "batch_delete_threshold";

    /**
     * The threshold used when the config names none.
     */
    public static final int DEFAULT_THRESHOLD = 100;

    private static final Set<String> DELETE_COMMANDS = Set.of(
            "rm", "rmdir", "unlink", "del", "erase", "rd", "remove-item", "ri");

    /**
     * The predicates of {@code find} whose effect on the count the guard understands. An expression that names
     * another predicate asks, because the guard cannot tell what it would match.
     */
    private static final Set<String> FIND_KNOWN_OPTIONS = Set.of(
            "-name", "-iname", "-type", "-maxdepth", "-mindepth", "-path", "-ipath", "-empty", "-print", "-delete");

    private static final String ARG_COMMAND = "command";
    private static final String ARG_WORKDIR = "workdir";
    private static final String FIND = "find";
    private static final String FIND_DELETE = "-delete";
    private static final String SUDO = "sudo";

    private final Path workspaceRoot;
    private final int threshold;

    /**
     * Creates the guard for one workspace and one threshold.
     *
     * @param workspaceRoot the directory relative paths are resolved against; may be {@code null}
     * @param threshold the count at which a call asks; {@code 0} switches the guard off
     */
    public DeletionCountGuard(Path workspaceRoot, int threshold) {
        this.workspaceRoot = workspaceRoot;
        this.threshold = threshold;
    }

    /**
     * Reads the threshold from the permissions config. A threshold of {@code 0} switches the count off; a value
     * that is not a whole number falls back to the default.
     *
     * @param config the permissions config, as the engine holds it
     * @return the threshold; {@code 0} when the count is switched off
     */
    public static int thresholdOf(Map<String, Object> config) {
        if (config == null || !(config.get(CONFIG_SECTION) instanceof Map<?, ?> section)) {
            return DEFAULT_THRESHOLD;
        }
        Object raw = section.get(CONFIG_THRESHOLD);
        if (raw == null) {
            return DEFAULT_THRESHOLD;
        }
        if (raw instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        try {
            return Math.max(0, Integer.parseInt(String.valueOf(raw).trim()));
        } catch (NumberFormatException error) {
            return DEFAULT_THRESHOLD;
        }
    }

    @Override
    public String name() {
        return RULE;
    }

    @Override
    public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
        if (threshold <= 0 || toolArgs == null || !(toolArgs.get(ARG_COMMAND) instanceof String command)
                || command.isBlank()) {
            return null;
        }
        Path workdir = workspaceRoot;
        if (toolArgs.get(ARG_WORKDIR) instanceof String dir && !dir.isBlank()) {
            workdir = Path.of(dir);
        }
        CountResult count;
        try {
            count = count(command, workdir);
        } catch (RangeUnknown unknown) {
            return new PermissionResult(PermissionLevel.ASK, RULE,
                    "the range of the deletion could not be determined, so the call needs an approval");
        }
        if (count.total() < threshold) {
            return null;
        }
        return new PermissionResult(PermissionLevel.ASK, RULE,
                "this call would remove about " + count.total() + " entries, which reaches the threshold of "
                        + threshold, count.paths().stream().map(Path::toString).toList());
    }

    /**
     * Counts what one command would remove.
     *
     * @param command the command text
     * @param workdir the directory the command runs in
     * @return the count; an empty total when the command removes nothing the guard recognises
     * @throws RangeUnknown when the range of a deletion could not be determined
     */
    static CountResult count(String command, Path workdir) throws RangeUnknown {
        ShellAstParseResult parsed = ShellAst.parseShellForPermission(command);
        if (!"simple".equals(parsed.getKind())) {
            throw new RangeUnknown();
        }
        Set<Path> targets = new LinkedHashSet<>();
        for (ShellSubcommand subcommand : parsed.getSubcommands()) {
            collectTargets(subcommand.getArgv(), workdir, targets);
        }
        if (targets.isEmpty()) {
            return new CountResult(0, List.of());
        }
        long total = 0;
        for (Path target : targets) {
            total += entryCost(target);
        }
        return new CountResult(total, List.copyOf(targets));
    }

    /**
     * Adds the targets of one simple command to the set.
     *
     * @param argv the words of the command, with its quotes removed
     * @param workdir the directory the command runs in
     * @param targets the targets found so far, added to in place
     * @throws RangeUnknown when a target cannot be resolved or a {@code find} expression is not understood
     */
    private static void collectTargets(List<String> argv, Path workdir, Set<Path> targets) throws RangeUnknown {
        if (argv.isEmpty()) {
            return;
        }
        int offset = SUDO.equals(argv.get(0)) ? 1 : 0;
        String verb = basename(argv.get(offset));
        boolean isFind = FIND.equals(verb);
        if (!DELETE_COMMANDS.contains(verb) && !isFind) {
            return;
        }
        List<String> rest = argv.subList(offset + 1, argv.size());
        if (isFind) {
            if (rest.contains(FIND_DELETE)) {
                targets.addAll(findTargets(rest, workdir));
            }
            return;
        }
        // The recursive flag does not change what is counted: a directory counts by everything inside it, because
        // a directory that is removed without the flag is empty and counts nothing either way.
        List<String> operands = new ArrayList<>();
        for (String arg : rest) {
            if (!arg.startsWith("-")) {
                operands.add(arg);
            }
        }
        for (String operand : operands) {
            Path target = resolve(operand, workdir);
            if (target == null) {
                throw new RangeUnknown();
            }
            targets.add(target);
        }
    }

    /**
     * Resolves the paths a {@code find ... -delete} command would reach.
     *
     * @param args the words after {@code find}
     * @param workdir the directory the command runs in
     * @return the roots the expression is evaluated over
     * @throws RangeUnknown when the expression names a predicate the guard does not understand
     */
    private static List<Path> findTargets(List<String> args, Path workdir) throws RangeUnknown {
        List<Path> roots = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.startsWith("-")) {
                if (!FIND_KNOWN_OPTIONS.contains(arg)) {
                    throw new RangeUnknown();
                }
                continue;
            }
            Path root = resolve(arg, workdir);
            if (root == null) {
                throw new RangeUnknown();
            }
            roots.add(root);
        }
        return roots;
    }

    /**
     * Resolves one operand against the directory the command runs in. A path that still holds a shell variable
     * cannot be resolved by a static read.
     *
     * @param operand the operand as written
     * @param workdir the directory the command runs in
     * @return the normalised path, or {@code null} when the operand holds an unexpanded variable
     */
    private static Path resolve(String operand, Path workdir) {
        if (operand.indexOf('$') >= 0 || operand.indexOf('%') >= 0 || operand.indexOf('`') >= 0) {
            return null;
        }
        Path path = Path.of(operand);
        if (!path.isAbsolute() && workdir != null) {
            path = workdir.resolve(path);
        }
        return path.normalize();
    }

    /**
     * Counts what removing one path would remove: one for a file or a link, the entries inside for a directory.
     * A directory that cannot be read is a range that could not be determined.
     *
     * @param path the path to count
     * @return the number of entries
     * @throws RangeUnknown when a directory cannot be read
     */
    private static long entryCost(Path path) throws RangeUnknown {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException error) {
            return 0;
        }
        if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
            return 1;
        }
        long cost = 0;
        List<Path> children;
        try (var stream = Files.list(path)) {
            children = stream.toList();
        } catch (IOException error) {
            throw new RangeUnknown();
        }
        for (Path child : children) {
            cost += entryCost(child);
        }
        return cost;
    }

    private static String basename(String word) {
        String normalized = word.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        return name.toLowerCase(Locale.ROOT).replaceAll("\\.exe$", "");
    }

    /**
     * The count of one call: the total and the top-level targets it was counted over.
     */
    record CountResult(long total, List<Path> paths) {
    }

    /**
     * Signals that the range of a deletion could not be determined.
     */
    static final class RangeUnknown extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}

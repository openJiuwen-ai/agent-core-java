/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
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
 * <p>A count that cannot be completed asks as well: a target that holds what the shell would expand, such as a
 * variable or a glob, a directory that cannot be read, a {@code find} expression the guard does not understand.
 * A count that is only partly known is never treated as below the threshold.
 *
 * <p>The command is read the way the shell runs it. A deletion behind wrappers is found, whether the wrappers
 * take values of their own or not: {@code sudo -u root rm -rf build} and {@code timeout 5 rm -rf build} count
 * what {@code rm -rf build} counts. A shell started with a command text is opened, so {@code bash -c "rm -rf
 * build"} counts as well, down to {@value #MAX_DEPTH} command texts deep.
 *
 * <p>The paths of the deletion are named in the reason of the answer. They are not given to the engine as paths
 * of an external directory, because the engine would write them into the allow-list of external directories
 * when the user asks it to remember the decision.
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
     * The deletion commands of cmd, whose options start with a slash. {@code rmdir} is the long form of
     * {@code rd}, and {@code del} of {@code erase}; each pair takes the options of the other.
     */
    private static final Set<String> CMD_DELETE_COMMANDS = Set.of("del", "erase", "rd", "rmdir");

    /**
     * The predicates of {@code find} whose effect on the count the guard understands. An expression that names
     * another predicate asks, because the guard cannot tell what it would match.
     */
    private static final Set<String> FIND_KNOWN_OPTIONS = Set.of(
            "-name", "-iname", "-type", "-maxdepth", "-mindepth", "-path", "-ipath", "-empty", "-print", "-delete");

    /**
     * The predicates of {@code find} that take the next word as their value.
     */
    private static final Set<String> FIND_OPTIONS_WITH_VALUE = Set.of(
            "-name", "-iname", "-type", "-maxdepth", "-mindepth", "-path", "-ipath");

    /**
     * The number of command texts the count opens at most. A command text inside a command text is opened in
     * turn; a call nested deeper than this asks.
     */
    private static final int MAX_DEPTH = 8;

    private static final String ARG_COMMAND = "command";
    private static final String ARG_WORKDIR = "workdir";
    private static final String FIND = "find";
    private static final String FIND_DELETE = "-delete";

    /**
     * The operator that runs a command in the background and starts the next one after it. It separates two
     * commands the way a semicolon does.
     */
    private static final String BACKGROUND_OPERATOR = "&";

    /**
     * The characters the shell expands inside a word: the dollar of a variable or of a command
     * substitution, the percent of a variable of cmd, the backtick of a command substitution, and
     * the characters of a glob.
     */
    private static final String EXPANSION_CHARACTERS = "$%`*?[]{}";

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
        } catch (RangeUnknown | InvalidPathException unknown) {
            // A path the file system of this platform cannot even name is a range that could not be determined.
            return new PermissionResult(PermissionLevel.ASK, RULE,
                    "the range of the deletion could not be determined, so the call needs an approval");
        }
        if (count.total() < threshold) {
            return null;
        }
        // The paths are named in the reason and in nothing else. The engine writes the paths of an answer into
        // the allow-list of external directories when the user asks it to remember the decision, and these are
        // the paths of a deletion, not of a directory the user chose to trust.
        return new PermissionResult(PermissionLevel.ASK, RULE,
                "this call would remove about " + count.total() + " entries, which reaches the threshold of "
                        + threshold + ": " + count.paths().stream().map(Path::toString).toList());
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
        Set<Path> targets = new LinkedHashSet<>();
        countCommand(command, workdir, 0, targets);
        if (targets.isEmpty()) {
            return new CountResult(0, List.of());
        }
        long total = 0L;
        for (Path target : targets) {
            total += entryCost(target);
        }
        return new CountResult(total, List.copyOf(targets));
    }

    /**
     * Finds the targets of the deletions in one command text, and in the command text of every shell it starts.
     *
     * <p>A shell started with a command text, such as {@code bash -c "rm -rf build"}, removes what its inner
     * text removes; the inner text is read in turn, down to a bound. A text this read cannot open asks: an
     * inner text that was not read, and an inner text that is nested too deep.
     *
     * @param command the command text
     * @param workdir the directory the command runs in
     * @param depth the number of command texts opened so far; the text of the call is at depth {@code 0}
     * @param targets the targets found so far, added to in place
     * @throws RangeUnknown when the range of a deletion could not be determined
     */
    private static void countCommand(String command, Path workdir, int depth, Set<Path> targets)
            throws RangeUnknown {
        if (depth > MAX_DEPTH) {
            throw new RangeUnknown();
        }
        ShellAstParseResult parsed = ShellAst.parseShellForPermission(command);
        if (!"simple".equals(parsed.getKind())) {
            throw new RangeUnknown();
        }
        for (ShellSubcommand subcommand : parsed.getSubcommands()) {
            List<String> argv = subcommand.getArgv();
            // A single ampersand that stands as a word of its own separates two commands. When the split leaves
            // it inside one command, the commands it separates were not told apart, and a deletion among them
            // would be read as an argument of the first one. The range is not known then.
            if (argv.subList(1, argv.size()).contains(BACKGROUND_OPERATOR)) {
                throw new RangeUnknown();
            }
            int start = ShellCommandExpander.commandStart(argv);
            if (start == ShellCommandExpander.NO_COMMAND) {
                continue;
            }
            ShellCommandExpander.InnerText inner = ShellCommandExpander.innerText(argv, start);
            if (!inner.isReadable()) {
                throw new RangeUnknown();
            }
            if (inner.text() != null) {
                countCommand(inner.text(), workdir, depth + 1, targets);
            }
            collectTargets(argv.subList(start, argv.size()), workdir, targets);
        }
    }

    /**
     * Adds the targets of one simple command to the set.
     *
     * @param argv the words of the command from its first word on, with its quotes removed and its wrappers
     *             skipped
     * @param workdir the directory the command runs in
     * @param targets the targets found so far, added to in place
     * @throws RangeUnknown when a target cannot be resolved or a {@code find} expression is not understood
     */
    private static void collectTargets(List<String> argv, Path workdir, Set<Path> targets) throws RangeUnknown {
        if (argv.isEmpty()) {
            return;
        }
        String verb = basename(argv.get(0));
        boolean isFind = FIND.equals(verb);
        if (!DELETE_COMMANDS.contains(verb) && !isFind) {
            return;
        }
        List<String> rest = argv.subList(1, argv.size());
        if (isFind) {
            if (rest.contains(FIND_DELETE)) {
                targets.addAll(findTargets(rest, workdir));
            }
            return;
        }
        // The recursive flag does not change what is counted: a directory counts by everything inside it, because
        // a directory that is removed without the flag is empty and counts nothing either way.
        List<String> operands = new ArrayList<>();
        boolean hasOptionsEnded = false;
        for (String arg : rest) {
            if (!hasOptionsEnded && "--".equals(arg)) {
                // What follows ends the options, so a target that starts with a dash can be named.
                hasOptionsEnded = true;
                continue;
            }
            if (!hasOptionsEnded && isOption(arg, verb)) {
                continue;
            }
            operands.add(arg);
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
     * Tells whether a word is an option of a deletion command. The commands of POSIX take a dash; the commands
     * of cmd and PowerShell take a dash as well, and cmd takes a slash too, so {@code del /s /q a} names no
     * target called {@code /s} or {@code /q}.
     *
     * @param word the word as written
     * @param verb the command the word follows
     * @return whether the word is an option
     */
    private static boolean isOption(String word, String verb) {
        if (word.startsWith("-")) {
            return word.length() > 1;
        }
        return CMD_DELETE_COMMANDS.contains(verb) && word.startsWith("/") && word.length() > 1;
    }

    /**
     * Resolves the paths a {@code find ... -delete} command would reach.
     *
     * <p>The roots come first and the expression follows. A word of the expression that takes a value, such as
     * the {@code name} of {@code -name name}, is the value of that predicate and not a root; so is the value of
     * {@code -type} or of a depth.
     *
     * @param args the words after {@code find}
     * @param workdir the directory the command runs in
     * @return the roots the expression is evaluated over
     * @throws RangeUnknown when the expression names a predicate the guard does not understand
     */
    private static List<Path> findTargets(List<String> args, Path workdir) throws RangeUnknown {
        List<Path> roots = new ArrayList<>();
        boolean hasExpressionStarted = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (hasExpressionStarted || arg.startsWith("-") || "!".equals(arg) || "(".equals(arg)) {
                hasExpressionStarted = true;
                if (!FIND_KNOWN_OPTIONS.contains(arg)) {
                    throw new RangeUnknown();
                }
                if (FIND_OPTIONS_WITH_VALUE.contains(arg)) {
                    i++;
                }
                continue;
            }
            Path root = resolve(arg, workdir);
            if (root == null) {
                throw new RangeUnknown();
            }
            roots.add(root);
        }
        if (roots.isEmpty()) {
            // A find without a root searches the directory it runs in.
            Path root = resolve(".", workdir);
            if (root == null) {
                throw new RangeUnknown();
            }
            roots.add(root);
        }
        return roots;
    }

    /**
     * Tells whether a word holds a character the shell would expand: a variable, a command substitution or a
     * glob. The tilde is not among them, because it is expanded only at the start of a word.
     *
     * @param word the word as written
     * @return whether the word holds such a character
     */
    private static boolean holdsExpansion(String word) {
        for (int i = 0; i < word.length(); i++) {
            if (EXPANSION_CHARACTERS.indexOf(word.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves one operand against the directory the command runs in. A path that still holds something the
     * shell would expand cannot be resolved by a static read: a variable, a glob, or the home directory.
     *
     * @param operand the operand as written
     * @param workdir the directory the command runs in
     * @return the normalised path, or {@code null} when the operand holds what the shell would expand
     */
    private static Path resolve(String operand, Path workdir) {
        if (holdsExpansion(operand) || operand.startsWith("~")) {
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
     * A directory that cannot be read is a range that could not be determined. A path that is not there counts
     * nothing; a path that is there and cannot be read is not assumed to be missing.
     *
     * @param path the path to count
     * @return the number of entries
     * @throws RangeUnknown when the path cannot be read for a reason other than that it is not there
     */
    private static long entryCost(Path path) throws RangeUnknown {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException error) {
            return 0L;
        } catch (IOException error) {
            throw new RangeUnknown();
        }
        if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
            return 1L;
        }
        long cost = 0L;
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
}

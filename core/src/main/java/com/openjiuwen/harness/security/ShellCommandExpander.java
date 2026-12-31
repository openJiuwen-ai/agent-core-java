/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads a shell call the way the shell runs it, so the guards of a command are not misled by its wrapping.
 *
 * <p>A command as the model writes it is often not the command that runs. {@code sudo rm -rf build} removes a
 * directory, but the word after {@code sudo} is not always the command: {@code sudo -u root rm -rf build} names a
 * user first, and {@code timeout 5 rm -rf build} names a duration first. {@code bash -c "rm -rf build"} removes a
 * directory as well, and its command is not the outer text at all.
 *
 * <p>This class offers two reads. {@link #commandStart} skips the wrappers that stand before a command, with their
 * options and their values, and gives where the command starts. {@link #innerText} reads the command text a shell
 * is started with, {@code sh -c "..."} or {@code powershell -Command "..."}; the caller hands that text to
 * {@link ShellAst} again to reach the commands inside it.
 *
 * <p>Both reads work on the words of the command as {@link ShellAst} splits them, which is with the quotes
 * removed. What they cannot read is given back as such: the command starts nowhere, or the inner text was not
 * read.
 *
 * <p>Only the text that is there to be read is read. A command built at run time, such as a variable that holds
 * the command or the command text, cannot be read by a static check; the caller decides about those.
 *
 * @since 0.1.19
 */
final class ShellCommandExpander {
    /**
     * The command starts nowhere: the words hold nothing but wrappers, or a wrapper is followed by a form the
     * read does not know.
     */
    static final int NO_COMMAND = -1;

    /**
     * The wrappers whose command is the first word after their options.
     */
    private static final Set<String> PLAIN_WRAPPERS = Set.of("sudo", "doas", "nohup", "command", "exec",
            "builtin", "timeout");

    /**
     * The wrapper whose arguments are one command text that the shell parses again, with the arguments joined
     * by spaces: {@code eval "rm a" b} runs the command text {@code rm a b}.
     */
    private static final String EVAL = "eval";

    /**
     * The wrappers whose command is the first word after their options and after the assignments that stand
     * before it, such as {@code env FOO=bar rm a}.
     */
    private static final Set<String> ASSIGNING_WRAPPERS = Set.of("env", "nice", "time", "xargs");

    /**
     * The shells whose {@code -c} option carries the command text.
     */
    private static final Set<String> SHELLS = Set.of("sh", "bash", "zsh", "dash", "ksh");

    /**
     * The command interpreter of Windows, whose {@code /c} or {@code /k} option carries the command text.
     */
    private static final String CMD = "cmd";

    /**
     * The options of {@code cmd} that carry the command text. {@code /k} keeps the interpreter running after
     * the command, and the text it carries is a command line all the same.
     */
    private static final Set<String> CMD_OPTIONS = Set.of("/c", "/k");

    /**
     * The options of a shell that take the next word as their value.
     */
    private static final Set<String> SHELL_OPTIONS_WITH_VALUE = Set.of("-o", "-O", "+o", "+O", "--rcfile",
            "--init-file");

    /**
     * The wrappers that take a value of their own before the command: the duration of {@code timeout}. The
     * adjustment of {@code nice} is always given by its option, so {@code nice} takes no value of its own.
     */
    private static final Set<String> WRAPPERS_WITH_LEADING_VALUE = Set.of("timeout");

    /**
     * The options of the wrappers that take the next word as their value.
     */
    private static final Set<String> WRAPPER_OPTIONS_WITH_VALUE = Set.of(
            "-u", "--user", "-g", "--group", "-C", "--close-from", "-p", "--prompt", "-t", "--timeout",
            "-T", "--command-timeout", "-r", "--role", "-D", "--chdir", "-h", "--host", "-U", "--other-user",
            "-s", "--signal", "-k", "--kill-after", "-n", "--adjustment",
            "-I", "--max-args", "-P", "--max-procs", "-d", "--delimiter", "-E", "-e", "--max-chars",
            "-L", "--max-lines");

    /**
     * The entry points of PowerShell.
     */
    private static final Set<String> POWERSHELLS = Set.of("powershell", "pwsh");

    /**
     * The options of a PowerShell entry point that carry the command text.
     */
    private static final Set<String> POWERSHELL_COMMAND_OPTIONS = Set.of("-c", "-command");

    /**
     * The answer for a shell that carries a command text which was not read.
     */
    private static final InnerText UNREADABLE = new InnerText(true, null, false);

    /**
     * The answer for a command that is not a shell, or a shell that carries no command text.
     */
    private static final InnerText NO_TEXT = new InnerText(false, null, true);

    /**
     * The command text a shell is started with, and whether it was read.
     *
     * @param isShell whether the command is a shell that can carry a command text
     * @param text the command text; {@code null} when the shell carries none, or when it was not read
     * @param isReadable whether a command text the shell carries was read; {@code true} when it carries none
     */
    record InnerText(boolean isShell, String text, boolean isReadable) {
    }

    private ShellCommandExpander() {
    }

    /**
     * Gives the index of the word the command starts at, after the wrappers before it.
     *
     * <p>The wrappers are read the way each of them reads its own arguments, so a value of an option is never
     * taken for the command: {@code sudo -u root rm a} starts its command at {@code rm}, {@code timeout 5 rm a}
     * starts it at {@code rm} after the duration, and {@code env FOO=bar rm a} starts it at {@code rm} after the
     * assignment. {@code --} ends the options of a wrapper, and the word after it is the command.
     *
     * @param argv the words of the command, with its quotes removed
     * @return the index of the first word of the command, or {@link #NO_COMMAND} when there is none
     */
    static int commandStart(List<String> argv) {
        int index = 0;
        while (index < argv.size()) {
            String name = basename(argv.get(index));
            boolean isAssigning = ASSIGNING_WRAPPERS.contains(name);
            if (!PLAIN_WRAPPERS.contains(name) && !isAssigning) {
                return index;
            }
            boolean hasLeadingValue = WRAPPERS_WITH_LEADING_VALUE.contains(name);
            index = afterWrapperOptions(argv, index + 1);
            if (index < 0) {
                return NO_COMMAND;
            }
            if (hasLeadingValue && index < argv.size()) {
                // The duration of timeout stands before the command.
                index++;
            }
            if (isAssigning) {
                index = afterAssignments(argv, index);
            }
        }
        return NO_COMMAND;
    }

    /**
     * Skips the options of one wrapper and their values.
     *
     * @param argv the words of the command
     * @param from the index of the first word after the wrapper word
     * @return the index of the first word that is not an option of the wrapper, or {@code -1} when the wrapper
     *         is not followed by a command
     */
    private static int afterWrapperOptions(List<String> argv, int from) {
        int index = from;
        while (index < argv.size()) {
            String word = argv.get(index);
            if ("--".equals(word)) {
                return index + 1 < argv.size() ? index + 1 : -1;
            }
            if (!isOption(word)) {
                return index;
            }
            // An option that carries its value after an equals sign, such as --signal=KILL, takes no next
            // word; one that is named alone takes the word after it.
            if (WRAPPER_OPTIONS_WITH_VALUE.contains(word)) {
                index++;
            }
            index++;
        }
        return -1;
    }

    /**
     * Skips the assignments that stand before a command.
     *
     * @param argv the words of the command
     * @param from the index to read from
     * @return the index of the first word that is not an assignment
     */
    private static int afterAssignments(List<String> argv, int from) {
        int index = from;
        while (index < argv.size() && isAssignment(argv.get(index))) {
            index++;
        }
        return index;
    }

    /**
     * Tells whether a word is an option: a dash and then something. A lone dash is a word that names the
     * standard input, not an option.
     *
     * @param word the word as written
     * @return whether the word is an option
     */
    private static boolean isOption(String word) {
        return word.startsWith("-") && word.length() > 1;
    }

    /**
     * Tells whether a word assigns a value to a variable, such as {@code FOO=bar}.
     *
     * @param word the word as written
     * @return whether the word is an assignment
     */
    private static boolean isAssignment(String word) {
        int equals = word.indexOf('=');
        if (equals <= 0) {
            return false;
        }
        for (int i = 0; i < equals; i++) {
            char c = word.charAt(i);
            if (!(Character.isLetter(c) || c == '_' || (i > 0 && Character.isDigit(c)))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads the command text a shell is started with, if it is started with one.
     *
     * <p>A POSIX shell reads its command text from the word after {@code -c}; the {@code c} must be the last
     * letter of its option group, because the letters after it are read as further options. A shell started
     * without {@code -c} reads its commands from a file or from the standard input, and carries no text. The
     * options that take a value are skipped together with their value, so {@code bash -o pipefail -c "rm a"}
     * finds its text. An encoded PowerShell payload is a command text that this read cannot open.
     *
     * @param argv the words of the command, with its quotes removed
     * @param command the index the command starts at, as {@link #commandStart} gives it
     * @return the command text, and whether it was read
     */
    static InnerText innerText(List<String> argv, int command) {
        String name = basename(argv.get(command));
        if (EVAL.equals(name)) {
            return evalText(argv, command + 1);
        }
        if (SHELLS.contains(name)) {
            return posixShellText(argv, command + 1);
        }
        if (CMD.equals(name)) {
            return cmdText(argv, command + 1);
        }
        if (POWERSHELLS.contains(name)) {
            return powershellText(argv, command + 1);
        }
        return NO_TEXT;
    }

    /**
     * Tells whether the command is one that runs a command text of its own: {@code eval}, a POSIX shell,
     * {@code cmd} or a PowerShell entry point. Every other command runs what its words name and nothing inside
     * them.
     *
     * @param argv the words of the command, with its quotes removed
     * @param command the index the command starts at, as {@link #commandStart} gives it
     * @return whether the command is one that carries a command text
     */
    static boolean carriesText(List<String> argv, int command) {
        String name = basename(argv.get(command));
        return EVAL.equals(name) || SHELLS.contains(name) || CMD.equals(name) || POWERSHELLS.contains(name);
    }

    /**
     * Reads the arguments of {@code eval} as the command text it runs: every word from the first one on, joined
     * by spaces, because the shell joins them before it parses them again. {@code eval} takes no options, so
     * its first argument starts the text.
     *
     * @param argv the words of the command
     * @param from the index of the first word after {@code eval}
     * @return the command text; it carries none when {@code eval} is given no argument
     */
    private static InnerText evalText(List<String> argv, int from) {
        if (from >= argv.size()) {
            return NO_TEXT;
        }
        return new InnerText(true, String.join(" ", argv.subList(from, argv.size())), true);
    }

    /**
     * Reads the options of {@code cmd} and gives the command text its {@code /c} or {@code /k} option carries.
     * The text is the command line {@code cmd} runs, with the separators inside it, so the caller reads it as a
     * command of its own.
     *
     * @param argv the words of the command
     * @param from the index of the first word after {@code cmd}
     * @return the command text, and whether it was read
     */
    private static InnerText cmdText(List<String> argv, int from) {
        for (int index = from; index < argv.size(); index++) {
            if (CMD_OPTIONS.contains(argv.get(index).toLowerCase(Locale.ROOT))) {
                if (index + 1 >= argv.size()) {
                    return UNREADABLE;
                }
                // Every word from the option on is the command line cmd runs, joined as the shell joins them.
                return new InnerText(true, String.join(" ", argv.subList(index + 1, argv.size())), true);
            }
            if (isCmdOption(argv.get(index))) {
                continue;
            }
            // A word that is not an option is not a form this read knows, so the text is not read.
            return UNREADABLE;
        }
        return NO_TEXT;
    }

    /**
     * Tells whether a word is an option of {@code cmd}: a slash and then something.
     *
     * @param word the word as written
     * @return whether the word is an option
     */
    private static boolean isCmdOption(String word) {
        return word.startsWith("/") && word.length() > 1;
    }

    /**
     * Reads the options of a POSIX shell and gives the command text its {@code -c} option carries.
     *
     * @param argv the words of the command
     * @param from the index of the first word after the shell name
     * @return the command text, and whether it was read
     */
    private static InnerText posixShellText(List<String> argv, int from) {
        for (int index = from; index < argv.size(); index++) {
            String word = argv.get(index);
            if ("--".equals(word)) {
                return NO_TEXT;
            }
            if ("-c".equals(word)) {
                return textAfter(argv, index);
            }
            if (SHELL_OPTIONS_WITH_VALUE.contains(word)) {
                index++;
                continue;
            }
            if (isOption(word)) {
                char last = word.charAt(word.length() - 1);
                // A group of short options carries the text only when it ends with c, as in {@code -lc "rm a"}.
                if (word.length() > 2 && last == 'c') {
                    return textAfter(argv, index);
                }
                // A group that ends with o or O takes the next word as the value of that option, as in
                // {@code -euo pipefail}; the value is neither an option nor the text.
                if (word.length() > 2 && (last == 'o' || last == 'O')) {
                    index++;
                }
                continue;
            }
            // A word that is not an option is the script file the shell runs.
            return NO_TEXT;
        }
        return NO_TEXT;
    }

    /**
     * Reads the options of a PowerShell entry point and gives the command text its {@code -Command} option
     * carries. An encoded command is a command text too, but one this read cannot open.
     *
     * @param argv the words of the command
     * @param from the index of the first word after the entry point name
     * @return the command text, and whether it was read
     */
    private static InnerText powershellText(List<String> argv, int from) {
        for (int index = from; index < argv.size(); index++) {
            String word = argv.get(index);
            String lower = word.toLowerCase(Locale.ROOT);
            if ("-enc".equals(lower) || "-encodedcommand".equals(lower)) {
                return UNREADABLE;
            }
            if (POWERSHELL_COMMAND_OPTIONS.contains(lower)) {
                return textAfter(argv, index);
            }
            if (isOption(word)) {
                continue;
            }
            // A word that is not an option is the script file the shell runs.
            return NO_TEXT;
        }
        return NO_TEXT;
    }

    /**
     * Gives the word after the option that carries the command text.
     *
     * @param argv the words of the command
     * @param option the index of the option
     * @return the command text, or the answer that it was not read when no word follows the option
     */
    private static InnerText textAfter(List<String> argv, int option) {
        return option + 1 < argv.size() ? new InnerText(true, argv.get(option + 1), true) : UNREADABLE;
    }

    /**
     * Gives the name of a word without its directory and its {@code .exe} suffix, in lower case.
     *
     * @param word the word as written
     * @return the name of the command the word spells
     */
    private static String basename(String word) {
        String normalized = word.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        return name.toLowerCase(Locale.ROOT).replaceAll("\\.exe$", "");
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Refuses a shell call that would terminate the process this guard runs in, or one it started.
 *
 * <p>The guard reads the command and nothing else. It recognises {@code kill}, {@code pkill}, {@code killall},
 * {@code taskkill}, the PowerShell {@code Stop-Process}, the WMI {@code wmic ... delete} and
 * {@code Invoke-CimMethod ... Terminate}, and a process listing piped into one of them. A target it can read
 * as a process number is compared with the protected set; a target that names the process by name is compared
 * with the name of the current process. A call that threatens nothing in the set has nothing to say.
 *
 * <p>The protected set is given by the host. It holds the process numbers of the process the agent runs in
 * and of every process it started. The guard reads the set on every call, so processes started and finished
 * between two calls are not protected; neither is a process number that was reused in between.
 *
 * @since 0.1.19
 */
public final class HostGuard implements PermissionComponent {
    /**
     * The rule of every answer this guard gives, in the vocabulary of the reference implementation.
     */
    public static final String RULE = "host_guard:safety";

    private static final String ARG_COMMAND = "command";

    private static final String KILL_NAME = "kill";

    private static final Pattern DIGITS = Pattern.compile("\\d+");

    /**
     * A process listing handed to a termination command: {@code Get-Process | Stop-Process},
     * {@code ps | xargs kill}. The listing must not narrow the processes down by number or by name, because
     * a listing that names its processes is checked as what it names. A filter in between, such as
     * {@code ps | grep x | xargs kill}, still hands over every process the filter matches, so it counts.
     */
    private static final Pattern LISTING_PIPE = Pattern.compile(
            "(?i)(?:^|[|;&])\\s*(?:[\\w.-]*[\\\\/])*(?:get-process|gps|tasklist|ps)\\b"
                    + "(?!\\s+-+\\w*(?:id|pid|name)\\b)[^|;\\n\\r]*"
                    + "(?:\\|\\s*[^|;\\n\\r]+)*\\|\\s*(?:[\\w.-]*[\\\\/])*"
                    + "(?:xargs\\s+(?:-[\\w]+\\s+)*(?:[\\w.-]*[\\\\/])*)?"
                    + "(?:stop-process|spps|kill(?:all)?|taskkill)\\b");

    /**
     * {@code taskkill /pid N}, {@code /pid:N} and {@code /pid=N}.
     */
    private static final Pattern TASKKILL_PID = Pattern.compile(
            "(?i)\\btaskkill\\b[^\\n\\r;|&]*?/+(?:pid|id)\\s*[:=]?\\s*(\\d+)");

    /**
     * The filter form {@code taskkill /fi "pid eq N"}.
     */
    private static final Pattern TASKKILL_FILTER_PID = Pattern.compile(
            "(?i)\\btaskkill\\b[^\\n\\r;|&]*?\\bpid\\s+eq\\s+(\\d+)");

    /**
     * {@code Stop-Process -Id N[, N]}, including the {@code -Id(N)} form.
     */
    private static final Pattern STOP_PROCESS_PID = Pattern.compile(
            "(?i)\\b(?:stop-process|spps)\\b[^\\n\\r;|&]*?\\s-+id\\s*\\(?\\s*(\\d+(?:\\s*,\\s*\\d+)*)");

    /**
     * {@code wmic ... processid=N ... terminate|delete}.
     */
    private static final Pattern WMIC_DELETE_PID = Pattern.compile(
            "(?i)\\bwmic\\b[^\\n\\r]*?\\bprocessid\\s*=\\s*'?(\\d+)[^\\n\\r]*?\\b(?:terminate|delete)\\b");

    /**
     * {@code Invoke-CimMethod ... -InputObject (... processid=N ...) -MethodName Terminate}.
     */
    private static final Pattern CIM_PROCESSID = Pattern.compile("(?i)\\bprocessid\\s*=\\s*'?(\\d+)");

    /**
     * {@code Invoke-CimMethod} together with {@code Terminate}, in either order.
     */
    private static final Pattern CIM_TERMINATE = Pattern.compile(
            "(?i)\\binvoke-cimmethod\\b[^\\n\\r]*\\bterminate\\b|\\bterminate\\b[^\\n\\r]*\\binvoke-cimmethod\\b");

    /**
     * A termination command of Windows or WMI, wherever it stands outside quotes.
     */
    private static final Pattern WINDOWS_TERMINATION_COMMAND = Pattern.compile(
            "(?i)\\b(?:taskkill|stop-process|spps|wmic|invoke-cimmethod)\\b");

    private static final Pattern KILL_WORDS = Pattern.compile("[^\\s|;&]+");

    /**
     * An option word of {@code kill} that takes no value: a named signal, {@code --} or a short number.
     */
    private static final Pattern OPTION_WORD = Pattern.compile("-[A-Za-z]+|--|-\\d{1,2}");

    /**
     * {@code pkill} and {@code killall} select by name, so a number after them is an operand of an option and
     * never a target; their target is the word after the options.
     */
    private static final Pattern NAME_KILLER_TARGET = Pattern.compile(
            "(?i)\\b(?:pkill|killall)\\b\\s+((?:-{1,2}[\\w-]+(?:[\\s=]+"
                    + "(?:[+-]?\\d+|[\\w./]+))?\\s+)*)(\"[^\"]*\"|'[^']*'|[^\\s;|&]+)");

    /**
     * An image name after {@code taskkill /im} or {@code Stop-Process -Name}. {@code /im} and {@code /imi}
     * are both read, because the shell completes option names by prefix.
     */
    private static final Pattern IMAGE_NAME_TARGET = Pattern.compile(
            "(?i)\\b(?:taskkill\\b[^\\n\\r;|&]*?/+i(?:m|mi)\\b|stop-process\\b[^\\n\\r;|&]*?\\s-+name\\b)"
                    + "\\s*(\"[^\"]*\"|'[^']*'|[^\\s'\"]+)");

    private final Supplier<Set<Long>> protectedProcesses;

    private final Supplier<String> processName;

    /**
     * Creates the guard for the process it runs in: the protected set is this process and every process it
     * started, and the name a target is compared with is the name of this process.
     */
    public HostGuard() {
        this(HostGuard::currentProcessTree, HostGuard::currentProcessName);
    }

    /**
     * Creates the guard around a protected set and a process name given by the host.
     *
     * @param protectedProcesses gives the process numbers to protect, read on every call; the set is the
     *                          process the agent runs in and every process it started
     * @param processName gives the name of the process the agent runs in, read on every call; may give
     *                    {@code null} when the host cannot tell it
     */
    public HostGuard(Supplier<Set<Long>> protectedProcesses, Supplier<String> processName) {
        this.protectedProcesses = Objects.requireNonNull(protectedProcesses, "protectedProcesses");
        this.processName = processName;
    }

    @Override
    public String name() {
        return RULE;
    }

    @Override
    public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
        if (toolArgs == null || !(toolArgs.get(ARG_COMMAND) instanceof String command) || command.isBlank()) {
            return null;
        }
        String text = joinContinuations(command);
        String reason = refusedReason(text);
        if (reason == null) {
            return null;
        }
        return new PermissionResult(PermissionLevel.DENY, RULE, reason);
    }

    /**
     * Reads the target of every termination command in the text and refuses the call when one of them is in
     * the protected set, names the current process, or is a process listing that was not narrowed down.
     *
     * @param text the command text, with its line continuations joined
     * @return the reason of the refusal, or {@code null} when nothing in the text threatens a protected process
     */
    private String refusedReason(String text) {
        String bare = outsideQuotes(text);
        Set<Long> targets = new LinkedHashSet<>();
        for (String segment : bare.split("[;\\n\\r|&]+")) {
            targets.addAll(posixKillTargets(segment));
        }
        // The Windows forms take their values in quotes, so the numbers are read from the text without its
        // quote characters; but only when the command word itself stands outside quotes, so a quoted command
        // is not read as one.
        String unquoted = text.replace("\"", "").replace("'", "");
        if (WINDOWS_TERMINATION_COMMAND.matcher(bare).find()) {
            addAll(targets, TASKKILL_PID, unquoted);
            addAll(targets, TASKKILL_FILTER_PID, unquoted);
            addAll(targets, STOP_PROCESS_PID, unquoted);
            addAll(targets, WMIC_DELETE_PID, unquoted);
            if (CIM_TERMINATE.matcher(unquoted).find()) {
                addAll(targets, CIM_PROCESSID, unquoted);
            }
        }
        boolean handsListing = LISTING_PIPE.matcher(bare).find();
        String namedTarget = namedTargetOf(text);
        if (targets.isEmpty() && !handsListing && namedTarget == null) {
            return null;
        }
        if (!targets.isEmpty()) {
            // A target that names a whole process group reaches this process whenever it shares the group of
            // the shell, so it is refused without asking for the protected set.
            for (Long target : targets) {
                if (isProcessGroupTarget(target)) {
                    return target == CALLERS_PROCESS_GROUP
                            ? "the command signals every process in the group of the shell, which holds the agent"
                            : "the command signals the process group " + target + ", which can hold the agent";
                }
            }
            Set<Long> protectedSet = protectedProcesses.get();
            for (Long target : targets) {
                if (protectedSet.contains(target)) {
                    return "process " + target + " is the agent process or one it started";
                }
            }
        }
        if (namedTarget != null) {
            return "the command names the agent process by its name: " + namedTarget;
        }
        if (handsListing) {
            return "the command hands a process listing that names no process to a termination command";
        }
        return null;
    }

    /**
     * Finds the first target that a termination command names by name and that is the current process.
     *
     * @param text the command text as written
     * @return the target as written, or {@code null} when no named target is the current process
     */
    private String namedTargetOf(String text) {
        Matcher named = IMAGE_NAME_TARGET.matcher(text);
        while (named.find()) {
            if (isCurrentProcessName(named.group(1))) {
                return named.group(1);
            }
        }
        Matcher byName = NAME_KILLER_TARGET.matcher(text);
        while (byName.find()) {
            if (isCurrentProcessName(byName.group(2))) {
                return byName.group(2);
            }
        }
        return null;
    }

    private static void addAll(Set<Long> targets, Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            for (Matcher number = DIGITS.matcher(matcher.group(1)); number.find(); ) {
                targets.add(Long.parseLong(number.group()));
            }
        }
    }

    /**
     * Reads the targets of every {@code kill} in one segment of a command. The words after {@code kill} are
     * read the way the shell reads them, so an option is never taken for a target: {@code -s NAME|N} and
     * {@code -n N} take the next word, {@code -SIGNAL} and {@code --} stand alone, and every number after
     * them is a target. {@code -l} lists the signal names and takes no target. A word that is not a number
     * ends the targets, and so does the end of the segment.
     *
     * <p>A {@code kill} behind wrappers is found with the wrappers read as each of them reads its own
     * arguments: {@code sudo -u root kill 1} and {@code timeout 5 kill 1} name the target {@code 1}, and the
     * {@code root} and the {@code 5} are values of the wrappers and not targets.
     *
     * @param segment one segment of the command, with its quotes removed
     * @return the process numbers the {@code kill} words in the segment name
     */
    static List<Long> posixKillTargets(String segment) {
        List<String> words = new ArrayList<>();
        for (Matcher matcher = KILL_WORDS.matcher(segment); matcher.find(); ) {
            words.add(matcher.group());
        }
        int command = ShellCommandExpander.commandStart(words);
        if (command == ShellCommandExpander.NO_COMMAND || !KILL_NAME.equals(basename(words.get(command)))) {
            return List.of();
        }
        return targetsAfterOptions(words, command + 1);
    }

    /**
     * Reads the process numbers a {@code kill} names, after its options. A target is a positive number; a
     * zero names every process in the group of the caller, a negative number names a process group, and both
     * reach the agent process when it shares the group of the shell. Both are given back as the special
     * targets they are, so the caller refuses them; the sign is kept and never dropped.
     *
     * @param words the words of the segment, with its quotes removed
     * @param first the index of the first word after {@code kill} and its options
     * @return the process numbers named, with {@code 0} and negative numbers kept as written
     */
    private static List<Long> targetsAfterOptions(List<String> words, int first) {
        List<Long> targets = new ArrayList<>();
        boolean hasOptionsEnded = false;
        for (int index = first; index < words.size(); index++) {
            String word = words.get(index);
            if (!hasOptionsEnded) {
                if ("--".equals(word)) {
                    hasOptionsEnded = true;
                    continue;
                }
                if ("-l".equals(word)) {
                    return List.of();
                }
                if ("-s".equals(word) || "-n".equals(word)) {
                    index++;
                    continue;
                }
                if (OPTION_WORD.matcher(word).matches()) {
                    continue;
                }
            }
            boolean negative = word.startsWith("-");
            String number = negative ? word.substring(1) : word;
            if (number.isEmpty() || !isDigits(number)) {
                break;
            }
            long target = Long.parseLong(number);
            // A negative number names a process group and zero names the group of the caller; neither is a
            // process number, and both can reach this process. Zero is kept apart from the negative numbers
            // so the reason can name it; Long.MIN_VALUE is no process group.
            if (negative) {
                targets.add(-target);
            } else if (target == 0L) {
                targets.add(CALLERS_PROCESS_GROUP);
            } else {
                targets.add(target);
            }
        }
        return targets;
    }

    /**
     * The target {@code 0} of a {@code kill}: every process in the group of the caller. Held as a value no
     * negative process-group number can take, so it is told apart from {@code kill -- -1}.
     */
    private static final long CALLERS_PROCESS_GROUP = Long.MIN_VALUE;

    /**
     * Tells whether a target reaches a whole process group rather than one process: {@code 0} and every
     * negative number.
     *
     * @param target the target as read
     * @return whether the target names a process group
     */
    private static boolean isProcessGroupTarget(long target) {
        return target <= 0L;
    }

    /**
     * Removes the quoted spans of a command, so a word inside quotes is not read as a command or a target.
     * A double-quoted string lets a backslash escape the next character, so {@code "a \"kill 1\" b"} is one
     * quoted span and not three; a single-quoted string does not. An unclosed quote removes the rest of the
     * text, the way the shell would wait for it to close.
     *
     * @param text the command text
     * @return the text without its quoted spans
     */
    private static String outsideQuotes(String text) {
        StringBuilder kept = new StringBuilder();
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (c != '"' && c != '\'') {
                kept.append(c);
                continue;
            }
            int end = closingQuote(text, index, c);
            if (end < 0) {
                return kept.toString();
            }
            index = end;
        }
        return kept.toString();
    }

    /**
     * Finds the quote that closes the one at the given index. A double-quoted string lets a backslash escape
     * the next character; a single-quoted string does not.
     *
     * @param text the command text
     * @param open the index of the opening quote
     * @param quote the quote character
     * @return the index of the closing quote, or {@code -1} when there is none
     */
    private static int closingQuote(String text, int open, char quote) {
        for (int index = open + 1; index < text.length(); index++) {
            char c = text.charAt(index);
            if (c == '\\' && quote == '"') {
                index++;
                continue;
            }
            if (c == quote) {
                return index;
            }
        }
        return -1;
    }

    private static boolean isDigits(String word) {
        for (int i = 0; i < word.length(); i++) {
            if (!Character.isDigit(word.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Joins the line continuation of each shell, so a command split over two lines is read as the shell
     * executes it.
     *
     * @param command the command as written
     * @return the command with the continuation of bash, PowerShell and cmd removed
     */
    private static String joinContinuations(String command) {
        return command.replace("\\\r\n", "").replace("\\\n", "")
                .replace("`\r\n", "").replace("`\n", "")
                .replace("^\r\n", "").replace("^\n", "");
    }

    /**
     * Gives this process and every process it started, read when asked.
     *
     * @return the process numbers of the current process tree
     */
    public static Set<Long> currentProcessTree() {
        Set<Long> pids = new LinkedHashSet<>();
        ProcessHandle current = ProcessHandle.current();
        pids.add(current.pid());
        collectDescendants(current, pids);
        return pids;
    }

    /**
     * Gives the name of the process this guard runs in, as the target of a termination command would spell
     * it: the file name of the executable without its {@code .exe} suffix.
     *
     * @return the process name, or {@code null} when the system does not tell it
     */
    public static String currentProcessName() {
        return ProcessHandle.current().info().command().map(command -> {
            String normalized = command.replace('\\', '/');
            String base = normalized.substring(normalized.lastIndexOf('/') + 1);
            return base.toLowerCase(Locale.ROOT).replaceAll("\\.exe$", "");
        }).orElse(null);
    }

    /**
     * Adds every process started by the given process, and the ones they started in turn, to the set. A
     * child that ends while it is read is left out: the set is a snapshot, and a process that ended is no
     * longer there to be terminated.
     *
     * @param process the process whose children are collected
     * @param pids the set collected so far, added to in place
     */
    private static void collectDescendants(ProcessHandle process, Set<Long> pids) {
        List<ProcessHandle> children;
        try {
            children = process.children().toList();
        } catch (RuntimeException error) {
            return;
        }
        for (ProcessHandle child : children) {
            pids.add(child.pid());
            collectDescendants(child, pids);
        }
    }

    /**
     * Tells whether a named target is the current process. {@code pkill} and {@code killall} match the target
     * against the name as an extended regular expression, so the target is read as one: {@code ^java$},
     * {@code j.va} and {@code java|python} all name the process {@code java}. A target that is not a valid
     * expression names nothing the guard can tell, so it is taken to name the process: a target the guard
     * cannot read must not let a call through. A target that names a whole command line, the way
     * {@code pkill -f} matches one, is read by its first word: the name of the program.
     *
     * @param target the name as written in the command
     * @return whether the target names the current process
     */
    private boolean isCurrentProcessName(String target) {
        String current = processName == null ? null : processName.get();
        if (current == null || target == null) {
            return false;
        }
        String stripped = target.strip();
        if (stripped.length() >= 2) {
            char first = stripped.charAt(0);
            if ((first == '"' || first == '\'') && stripped.charAt(stripped.length() - 1) == first) {
                stripped = stripped.substring(1, stripped.length() - 1);
            } else if (first == '"' || first == '\'') {
                stripped = stripped.substring(1);
            }
        }
        int space = stripped.indexOf(' ');
        if (space >= 0) {
            stripped = stripped.substring(0, space);
        }
        String wanted = basename(stripped);
        if (wanted.isEmpty()) {
            return false;
        }
        try {
            return Pattern.compile(wanted, Pattern.CASE_INSENSITIVE).matcher(current).find();
        } catch (PatternSyntaxException error) {
            // Not an expression the guard can read; the process it names is unknown, so it is taken to match.
            return true;
        }
    }

    private static String basename(String word) {
        String normalized = word.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        return name.toLowerCase(Locale.ROOT).replaceAll("\\.exe$", "");
    }
}

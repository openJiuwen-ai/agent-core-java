/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.shell.bash;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the hard refusal of {@link CommandRiskClassifier} effective when a command wraps another command.
 *
 * <p>The refusal reads the text of a command as the model wrote it. A command that carries another command inside
 * it -- a shell started with {@code -c}, a substitution, an encoded PowerShell payload -- is judged by its outer
 * text only, so {@code bash -c "sudo id"} was never refused. This guard extracts the commands nested in a shell
 * call and hands each one, and the outer command, to the refusal.
 *
 * <p>The guard is asked by the bash tool before the permission policy is read, so its refusal holds when the
 * policy is off. Only the refusal of the classifier is applied here: it names commands that have no legitimate
 * use in a command the model authors. The forms that merely hide a command from a static read -- the PowerShell
 * forms and the POSIX substitutions -- are judged by {@link CommandStructureGuard}, which the permission engine
 * asks only when the policy is on, as in the reference implementation.
 *
 * <p>Extraction is done by a scanner of quotes and parentheses, not by a parse tree. A payload built at run time,
 * such as a variable that holds a command, cannot be extracted by any static check; the policy decides those.
 *
 * @since 0.1.19
 */
public final class CommandGuard {
    /**
     * Nested commands a call may hold at most; a call beyond it is refused as unreadable.
     */
    public static final int MAX_NESTED_COMMANDS = 64;

    /**
     * Levels of nesting the guard reads at most; a command beyond it is refused as unreadable.
     */
    public static final int MAX_NESTING = 8;

    /**
     * Prefix of the reason of a refusal raised by this guard, so a caller can tell it from the classifier.
     */
    public static final String REASON_PREFIX = "command cannot be read: ";

    private static final Pattern SHELL_NAME = Pattern.compile(
            "(?i)(?:^|[;&|\\s(])(?:\\S*/)?(?:bash|sh|zsh|dash|ksh)(?:\\.exe)?(?:\\s|$)");

    private static final Pattern ENCODED_COMMAND = Pattern.compile(
            "(?i)\\b(?:powershell|pwsh)(?:\\.exe)?\\b[^\\n]*?-(?:enc|encodedcommand)\\b[\\s\"']*(\\S*)");

    /**
     * {@code Invoke-Expression} in command position: at the start of a line or after {@code ;}, a line break,
     * {@code |} or {@code &}. A command that only carries the word as an argument, such as {@code grep iex .},
     * is not matched, as in the reference implementation.
     */
    private static final Pattern INVOKE_EXPRESSION = Pattern.compile(
            "(?i)(?:^|[;\\n|&])\\s*(?:invoke-expression|iex)\\b");

    /**
     * {@code Invoke-Expression} inside a script passed to a PowerShell entry point, such as
     * {@code powershell -c "iex ..."}: the payload is about to run, although it does not sit in command position.
     */
    private static final Pattern NESTED_INVOKE_EXPRESSION = Pattern.compile(
            "(?i)\\b(?:powershell|pwsh)(?:\\.exe)?\\b[^\\n]*-(?:c|command)\\s+[\"'][^\"']*"
                    + "\\b(?:invoke-expression|iex)\\b");
    private static final Pattern SCRIPTBLOCK_CREATE = Pattern.compile("(?i)\\[scriptblock\\]::create\\b");

    /**
     * The PowerShell call operator {@code &} followed by what a static read cannot see through: a script block
     * or an expression in parentheses, such as {@code & {Get-Date}}, or a variable that holds the command, such
     * as {@code & $script}. It is matched at the start of a line or after {@code ;}, as in the reference
     * implementation. A quoted script path, such as {@code & "./script.ps1"}, is not matched: the path is there
     * to be read. Bash uses a trailing {@code &} to run a command in the background, which does not match either,
     * because what follows it is neither a parenthesis nor a dollar sign.
     */
    private static final Pattern DYNAMIC_CALL = Pattern.compile("(?:^|[;\\n])\\s*&\\s*(?:\\(|\\$)");
    private static final Pattern BASH_WITH_POWERSHELL_PAYLOAD = Pattern.compile(
            "(?i)\\bbash\\s+-c\\s+[\"']?\\s*(?:powershell|pwsh)(?:\\.exe)?\\b");

    private CommandGuard() {
    }

    /**
     * Returns the reason a shell call is refused, or an empty string when this guard has nothing against it.
     *
     * <p>The outer command and every command nested in it are each handed to {@link CommandRiskClassifier}. A
     * command whose wrapping cannot be read is not refused here: the nested commands that could be read are
     * judged, and the unreadable form itself is left to {@link CommandStructureGuard}.
     *
     * @param command the {@code command} argument of the tool call; {@code null} counts as empty
     * @return the reason of the refusal, or an empty string when the call is not refused by this guard
     */
    public static String prohibitedReason(String command) {
        return prohibitedReason(command, CommandRiskClassifier::prohibitedReason);
    }

    /**
     * Returns the reason a shell call is refused, with the refusal of the hard rules supplied by the caller.
     *
     * <p>The rules are a parameter so the guard can be tested against a fixed refusal, and so a caller can hand
     * in a refusal of its own.
     *
     * @param command the {@code command} argument of the tool call; {@code null} counts as empty
     * @param hardRules the refusal of the hard rules; returns a reason to refuse, an empty string to pass
     * @return the reason of the refusal, or an empty string when the call is not refused by this guard
     */
    public static String prohibitedReason(String command, Function<String, String> hardRules) {
        String text = command == null ? "" : command;
        // The outer text is judged first and unconditionally, so a refusal that does not depend on wrapping,
        // such as an empty or an oversized command, keeps the text of the classifier.
        String outer = hardRules.apply(text);
        if (outer != null && !outer.isEmpty()) {
            return outer;
        }
        Optional<List<String>> expanded = expand(text);
        if (expanded.isEmpty()) {
            // The wrapping cannot be read, so the nested commands are unknown; the classifier judges the outer
            // text alone, and the unreadable form is refused by CommandStructureGuard when the policy is on.
            return "";
        }
        List<String> commands = expanded.get();
        // The first entry is the outer text, which was judged above; the rest are the nested commands.
        for (String nested : commands.subList(1, commands.size())) {
            String reason = hardRules.apply(nested);
            if (reason != null && !reason.isEmpty()) {
                return reason;
            }
        }
        return "";
    }

    /**
     * Returns the outer command and every command nested in it, each with its wrapping removed.
     *
     * <p>The list starts with the outer command, followed by the nested commands in the order they were read. A
     * command whose wrapping cannot be read returns nothing, so the caller can refuse it. An empty command
     * returns the empty list.
     *
     * @param command the command text; {@code null} counts as empty
     * @return the commands to judge, or nothing when a wrapping form could not be read
     */
    static Optional<List<String>> expand(String command) {
        if (command == null || command.isBlank()) {
            return Optional.of(List.of());
        }
        List<String> collected = new ArrayList<>();
        return collect(command, 0, collected) ? Optional.of(List.copyOf(collected)) : Optional.empty();
    }

    /**
     * Refuses the PowerShell forms the reference injection rules name and Java does not have. They are not a
     * wrapping, so there is nothing to extract; the form itself is refused.
     *
     * @param command the command text
     * @return the reason of the refusal, or an empty string
     */
    static String portedRefusal(String command) {
        if (INVOKE_EXPRESSION.matcher(command).find()
                || NESTED_INVOKE_EXPRESSION.matcher(command).find()) {
            return "Invoke-Expression is disabled";
        }
        if (SCRIPTBLOCK_CREATE.matcher(command).find()) {
            return "[scriptblock]::Create is disabled";
        }
        if (DYNAMIC_CALL.matcher(command).find()) {
            return "the PowerShell call operator & is disabled";
        }
        if (BASH_WITH_POWERSHELL_PAYLOAD.matcher(command).find()) {
            return "a PowerShell payload routed through a bash entry point is disabled";
        }
        return "";
    }

    /**
     * Reads the commands of one level and recurses into each nested command.
     *
     * @param command the command text of this level
     * @param depth the nesting depth; the outer command is at depth 0
     * @param collected the commands read so far, appended to in place
     * @return {@code true} when every command was read, {@code false} when a bound or a form stopped the read
     */
    private static boolean collect(String command, int depth, List<String> collected) {
        if (depth > MAX_NESTING || collected.size() >= MAX_NESTED_COMMANDS) {
            return false;
        }
        if (!hasBalancedQuotes(command)) {
            return false;
        }
        Optional<List<String>> nested = nestedPayloads(command);
        if (nested.isEmpty()) {
            return false;
        }
        collected.add(command.strip());
        for (String payload : nested.get()) {
            if (!collect(payload, depth + 1, collected)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the payloads of the wrapping forms found in one command, in the order they appear.
     *
     * @param command the command text
     * @return the nested payloads, or nothing when a wrapping form could not be read
     */
    private static Optional<List<String>> nestedPayloads(String command) {
        List<String> payloads = new ArrayList<>();
        Matcher shell = SHELL_NAME.matcher(command);
        while (shell.find()) {
            int payloadAt = commandOptionEnd(command, shell.end());
            if (payloadAt >= 0) {
                String payload = quotedOrBareToken(command, payloadAt);
                if (payload == null) {
                    return Optional.empty();
                }
                payloads.add(payload);
            }
        }
        if (!substitutionPayloads(command, payloads) || !encodedPayloads(command, payloads)) {
            return Optional.empty();
        }
        return Optional.of(payloads);
    }

    /**
     * Reads the options that follow a shell name, as the shell reads them, and returns where the command of its
     * {@code -c} option starts. A short option that takes a value -- {@code -o} and {@code -O}, and the same two with
     * a leading {@code +} -- takes the next word as its value; so do {@code --rcfile} and {@code --init-file}. The
     * other short options take no value and may be written together after one dash, such as {@code -eu}, so
     * {@code -c} is found wherever it stands in the group. A long option ends at {@code =} or at the next space.
     *
     * @param command the command text
     * @param from the index just after the shell name
     * @return the index of the first character of the command, or {@code -1} when the shell reads its commands
     *         from a file or from the standard input rather than from an option
     */
    private static int commandOptionEnd(String command, int from) {
        int index = from;
        while (true) {
            index = skipWhitespace(command, index);
            if (index >= command.length()) {
                return -1;
            }
            String word = wordEndingAt(command, index);
            if ("--".equals(word)) {
                return -1;
            }
            if ("-c".equals(word) || "--command".equals(word)) {
                return index + word.length();
            }
            if ("-o".equals(word) || "-O".equals(word) || "+o".equals(word) || "+O".equals(word)) {
                index = index + word.length();
                index = skipWhitespace(command, index);
                index = index + wordEndingAt(command, index).length();
                continue;
            }
            if (word.startsWith("--")) {
                String name = word.length() > 2 ? word.substring(2) : "";
                int equals = name.indexOf('=');
                String optionName = equals < 0 ? name : name.substring(0, equals);
                if (equals < 0 && ("rcfile".equals(optionName) || "init-file".equals(optionName))) {
                    index = index + word.length();
                    index = skipWhitespace(command, index);
                    index = index + wordEndingAt(command, index).length();
                } else {
                    index = index + word.length();
                }
                continue;
            }
            if (word.startsWith("-") && word.length() > 1) {
                String group = word.substring(1);
                int commandAt = group.indexOf('c');
                if (commandAt >= 0) {
                    // What follows the c in the same word is the start of the command, as in {@code -c'ls'}.
                    return index + 1 + commandAt + 1;
                }
                index = index + word.length();
                // When a group of short options ends with o or O, the next word is the value of that option,
                // as in {@code -euo pipefail}; it is not an option and not a command.
                char last = word.charAt(word.length() - 1);
                if (last == 'o' || last == 'O') {
                    index = skipWhitespace(command, index);
                    index = index + wordEndingAt(command, index).length();
                }
                continue;
            }
            // A word that is not an option is the script file the shell runs, or a value; the commands of this
            // call are in that file, not in a -c option.
            return -1;
        }
    }

    private static int skipWhitespace(String command, int index) {
        int at = index;
        while (at < command.length() && Character.isWhitespace(command.charAt(at))) {
            at++;
        }
        return at;
    }

    private static String wordEndingAt(String command, int from) {
        int end = from;
        while (end < command.length() && !Character.isWhitespace(command.charAt(end))) {
            end++;
        }
        return command.substring(from, end);
    }

    /**
     * Returns the text of the payload that follows an option: a quoted string, or one bare token.
     *
     * @param command the command text
     * @param from the index just after the option and its whitespace
     * @return the payload text, or {@code null} when a quote is left open
     */
    private static String quotedOrBareToken(String command, int from) {
        int start = from;
        while (start < command.length() && Character.isWhitespace(command.charAt(start))) {
            start++;
        }
        if (start < command.length() && command.charAt(start) == '\\' && start + 1 < command.length()) {
            start++;
        }
        if (start >= command.length()) {
            return null;
        }
        char quote = command.charAt(start);
        if (quote != '"' && quote != '\'') {
            int end = start;
            while (end < command.length() && !Character.isWhitespace(command.charAt(end))) {
                end++;
            }
            return command.substring(start, end);
        }
        int close = closingQuote(command, start, quote);
        if (close < 0) {
            return null;
        }
        String payload = command.substring(start + 1, close);
        return quote == '"' ? unescapeDoubleQuoted(payload) : payload;
    }

    /**
     * Undoes the escapes a double-quoted string applies: a backslash before {@code "}, {@code \\}, {@code $} or
     * {@code @} is dropped. One level of nesting is undone per call, so the recursion meets the next level as
     * plain text.
     *
     * @param payload the text between the quotes
     * @return the text as the shell would read it
     */
    private static String unescapeDoubleQuoted(String payload) {
        StringBuilder text = new StringBuilder(payload.length());
        for (int i = 0; i < payload.length(); i++) {
            char ch = payload.charAt(i);
            if (ch == '\\' && i + 1 < payload.length() && isEscapableInDoubleQuotes(payload.charAt(i + 1))) {
                i++;
                text.append(payload.charAt(i));
                continue;
            }
            text.append(ch);
        }
        return text.toString();
    }

    private static boolean isEscapableInDoubleQuotes(char ch) {
        return ch == '"' || ch == '\\' || ch == '$' || ch == '`';
    }

    /**
     * Appends the payloads of the command substitutions, backtick substitutions and process substitutions of a
     * command. In bash a double quote does not suppress {@code $(...)} or a backtick; only a single quote does.
     *
     * @param command the command text
     * @param payloads the list to append to
     * @return {@code true} when every payload was read, {@code false} when a closing marker is missing
     */
    private static boolean substitutionPayloads(String command, List<String> payloads) {
        boolean isSingleQuoted = false;
        boolean isDoubleQuoted = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '\\' && isDoubleQuoted) {
                i++;
                continue;
            }
            if (ch == '\'' && !isDoubleQuoted) {
                isSingleQuoted = !isSingleQuoted;
                continue;
            }
            if (ch == '"' && !isSingleQuoted) {
                isDoubleQuoted = !isDoubleQuoted;
                continue;
            }
            if (isSingleQuoted) {
                continue;
            }
            int next = appendSubstitution(command, i, isDoubleQuoted, payloads);
            if (next < 0) {
                return false;
            }
            i = next;
        }
        return true;
    }

    /**
     * Reads the substitution that starts at the given index, if one does, and appends its payload.
     *
     * @param command the command text
     * @param index the index to read from
     * @param isDoubleQuoted whether the index is inside a double-quoted string
     * @param payloads the list to append to
     * @return the index of the closing marker, or the index itself when no substitution starts there, or
     *         {@code -1} when a closing marker is missing
     */
    private static int appendSubstitution(String command, int index, boolean isDoubleQuoted, List<String> payloads) {
        char ch = command.charAt(index);
        boolean isCommandSubstitution = ch == '$' && index + 1 < command.length() && command.charAt(index + 1) == '(';
        boolean isProcessSubstitution = !isDoubleQuoted && ch == '<' && index + 1 < command.length()
                && command.charAt(index + 1) == '(';
        if (isCommandSubstitution || isProcessSubstitution) {
            int close = matchingParen(command, index + 1);
            if (close < 0) {
                return -1;
            }
            payloads.add(command.substring(index + 2, close));
            return close;
        }
        if (ch == '`') {
            int close = command.indexOf('`', index + 1);
            if (close < 0) {
                return -1;
            }
            payloads.add(command.substring(index + 1, close));
            return close;
        }
        return index;
    }

    /**
     * Appends the decoded script of every encoded PowerShell payload of a command.
     *
     * @param command the command text
     * @param payloads the list to append to
     * @return {@code true} when every payload decoded, {@code false} when one did not
     */
    private static boolean encodedPayloads(String command, List<String> payloads) {
        Matcher encoded = ENCODED_COMMAND.matcher(command);
        while (encoded.find()) {
            String decoded = decodeEncodedPayload(encoded.group(1));
            if (decoded == null) {
                return false;
            }
            payloads.add(decoded);
        }
        return true;
    }

    /**
     * Finds the parenthesis that closes the one at the given index, skipping quoted text.
     *
     * @param command the command text
     * @param open the index of the opening parenthesis
     * @return the index of the closing parenthesis, or {@code -1} when there is none
     */
    private static int matchingParen(String command, int open) {
        int depth = 0;
        boolean isSingleQuoted = false;
        boolean isDoubleQuoted = false;
        for (int i = open; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '\\' && isDoubleQuoted) {
                i++;
                continue;
            }
            if (ch == '\'' && !isDoubleQuoted) {
                isSingleQuoted = !isSingleQuoted;
                continue;
            }
            if (ch == '"' && !isSingleQuoted) {
                isDoubleQuoted = !isDoubleQuoted;
                continue;
            }
            if (isSingleQuoted || isDoubleQuoted) {
                continue;
            }
            if (ch == '(') {
                depth++;
            } else if (ch == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Finds the quote that closes the one at the given index. A double-quoted string lets a backslash escape the
     * next character; a single-quoted string does not.
     *
     * @param command the command text
     * @param open the index of the opening quote
     * @param quote the quote character
     * @return the index of the closing quote, or {@code -1} when there is none
     */
    private static int closingQuote(String command, int open, char quote) {
        for (int i = open + 1; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '\\' && quote == '"') {
                i++;
                continue;
            }
            if (ch == quote) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Tells whether every quote of a command is closed, ignoring quotes inside the other kind of quote.
     *
     * @param command the command text
     * @return {@code true} when no quote is left open
     */
    private static boolean hasBalancedQuotes(String command) {
        boolean isSingleQuoted = false;
        boolean isDoubleQuoted = false;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (ch == '\\' && isDoubleQuoted) {
                i++;
                continue;
            }
            if (ch == '\'' && !isDoubleQuoted) {
                isSingleQuoted = !isSingleQuoted;
            } else if (ch == '"' && !isSingleQuoted) {
                isDoubleQuoted = !isDoubleQuoted;
            }
        }
        return !isSingleQuoted && !isDoubleQuoted;
    }

    /**
     * Decodes a PowerShell {@code -EncodedCommand} payload, which is Base64 of UTF-16LE text.
     *
     * @param payload the Base64 text
     * @return the decoded script, or {@code null} when it does not decode or decodes to nothing
     */
    private static String decodeEncodedPayload(String payload) {
        try {
            String decoded = new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_16LE);
            return decoded.isBlank() ? null : decoded;
        } catch (IllegalArgumentException error) {
            return null;
        }
    }
}

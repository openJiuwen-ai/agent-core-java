/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.shell.bash;

import com.openjiuwen.harness.security.PermissionComponent;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.PermissionResult;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Refuses the shell forms that hide a command from a static read.
 *
 * <p>Mirrors the {@code InjectionComponent} of the reference implementation in
 * {@code agent_shield/tool_permission/toolguard/injection.py}. The component judges the whole command text, not
 * each nested command: the form itself is what is refused, because a static check cannot tell what the form
 * will run.
 *
 * <p>Three groups of forms are refused. The POSIX substitutions -- backticks, {@code $(...)} and the process
 * substitution {@code <(...)} or {@code >(...)} -- carry the patterns of the reference implementation unchanged,
 * so the two implementations refuse the same commands. The PowerShell forms are the ones {@link CommandGuard}
 * reads for the hard refusal; they are refused here as well, because the guard is asked before the policy and
 * these forms are not hard refusals. A wrapping that cannot be read -- an unbalanced quote, nesting past
 * {@link CommandGuard#MAX_NESTING}, a payload that does not decode -- is refused too: what it holds is unknown.
 *
 * <p>The engine asks this component only when the policy is on. With the policy off the forms are let through, as
 * in the reference implementation, where the component is not among the always-on components.
 *
 * @since 0.1.19
 */
public final class CommandStructureGuard implements PermissionComponent {
    /**
     * Prefix of the rule of every answer this component gives, in the vocabulary of the reference implementation.
     */
    public static final String RULE_PREFIX = "shell_injection:";

    /**
     * The rule of a wrapping that cannot be read.
     */
    public static final String UNREADABLE_RULE = RULE_PREFIX + "unreadable_wrapping";

    private static final String ARG_COMMAND = "command";
    private static final String KIND = "Shell";

    /**
     * Backticks that are not preceded by a single quote. The reference implementation keeps this look-behind, so
     * {@code echo '`id`'} is literal text and is not refused, while {@code echo "a`id`"} is.
     */
    private static final Pattern BACKTICK = Pattern.compile("(?<!')`[^`]+`");
    private static final Pattern DOLLAR_PAREN = Pattern.compile("\\$\\(");
    private static final Pattern PROCESS_SUBSTITUTION = Pattern.compile("[<>]\\(");

    /**
     * The POSIX rules with the labels of the reference implementation, in its order.
     */
    private static final List<Rule> POSIX_RULES = List.of(
            new Rule(BACKTICK, "backtick command substitution"),
            new Rule(DOLLAR_PAREN, "$() command substitution"),
            new Rule(PROCESS_SUBSTITUTION, "process substitution <() or >()"));

    @Override
    public String name() {
        return getClass().getSimpleName();
    }

    /**
     * Judges one tool call.
     *
     * @param toolName the name of the tool
     * @param toolArgs the arguments of the call
     * @return the refusal, or {@code null} when this component has nothing to say about the call
     */
    @Override
    public PermissionResult evaluate(String toolName, Map<String, Object> toolArgs) {
        if (toolArgs == null || !(toolArgs.get(ARG_COMMAND) instanceof String command) || command.isBlank()) {
            return null;
        }
        Optional<List<String>> expanded = CommandGuard.expand(command);
        if (expanded.isEmpty()) {
            return refusal(UNREADABLE_RULE, "a wrapping form could not be read");
        }
        List<String> commands = expanded.get();
        String ported = CommandGuard.portedRefusal(command);
        // The first entry is the outer text, judged above; the rest are the nested commands and the decoded
        // scripts. The decoded script of an encoded PowerShell payload is a script about to run, so the forms
        // that hide a command are looked for in it as well.
        for (int i = 1; ported.isEmpty() && i < commands.size(); i++) {
            ported = CommandGuard.portedRefusal(commands.get(i));
        }
        if (!ported.isEmpty()) {
            return refusal(RULE_PREFIX + ported, ported);
        }
        for (Rule rule : POSIX_RULES) {
            if (rule.pattern().matcher(command).find()) {
                return refusal(RULE_PREFIX + rule.label(), KIND + " injection detected: " + rule.label());
            }
        }
        return null;
    }

    private static PermissionResult refusal(String rule, String reason) {
        return new PermissionResult(PermissionLevel.DENY, rule, reason);
    }

    private record Rule(Pattern pattern, String label) {
    }
}

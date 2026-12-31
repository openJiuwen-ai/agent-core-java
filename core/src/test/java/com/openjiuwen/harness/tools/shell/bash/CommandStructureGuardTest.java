/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.shell.bash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.PermissionResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * Unit tests for the structure guard.
 *
 * <p>The guard is a component of the permission engine, so every test asks it directly with the arguments of one
 * call. A refusal is an answer at {@code DENY}; a call the guard has nothing against gets {@code null}, which
 * leaves the decision to the rest of the policy.
 *
 * <p>Each group of forms is exercised on both sides: a form the guard names is refused with its rule, and a
 * command that merely carries the same words as an argument is not.
 */
class CommandStructureGuardTest {
    private final CommandStructureGuard guard = new CommandStructureGuard();

    @Test
    void invokeExpressionInCommandPositionIsRefused() {
        assertFormRefused("iex (Get-Content x)", "Invoke-Expression is disabled");
        assertFormRefused("Invoke-Expression (Get-Content x)", "Invoke-Expression is disabled");
        assertFormRefused("Get-Date; iex \"whoami\"", "Invoke-Expression is disabled");
    }

    @Test
    void invokeExpressionInsideAPowerShellEntryPointIsRefused() {
        // The payload does not sit in command position, but it is about to run.
        assertFormRefused("powershell -c \"iex (Get-Content x)\"", "Invoke-Expression is disabled");
        assertFormRefused("pwsh -Command 'iex (Get-Content x)'", "Invoke-Expression is disabled");
    }

    @Test
    void scriptBlockCreateAndCallOperatorAreRefused() {
        assertFormRefused("[scriptblock]::Create('x')", "[scriptblock]::Create is disabled");
        assertFormRefused("& (Get-Content x)", "the PowerShell call operator & is disabled");
        assertFormRefused("& $script", "the PowerShell call operator & is disabled");
        assertFormRefused("Get-Date; & $script", "the PowerShell call operator & is disabled");
    }

    @Test
    void callOperatorFollowedByAPathOrAScriptBlockIsNotRefused() {
        // The rule is the one of the reference implementation: the operator is refused when what follows is an
        // expression in parentheses or a variable. A quoted script path is there to be read, and a script block
        // is written out in the command; the reference implementation refuses neither, so neither does this guard.
        assertNotRefused("& \"./script.ps1\"");
        assertNotRefused("& './script.ps1'");
        assertNotRefused("& {Get-Date}");
    }

    @Test
    void theWordAsAnArgumentIsNotRefused() {
        // The fix of the first batch holds here as well: a command that only carries the word as an argument,
        // such as a search for it or a commit message that mentions it, is not the form.
        assertNotRefused("grep iex .");
        assertNotRefused("echo iex");
        assertNotRefused("git commit -m \"mentioning iex in a message\"");
    }

    @Test
    void powerShellEntryPointsWithoutTheFormsAreNotRefused() {
        assertNotRefused("pwsh -Command \"Get-Date\"");
        assertNotRefused("powershell -c Get-Date");
    }

    @Test
    void powerShellPayloadRoutedThroughBashIsRefused() {
        assertFormRefused("bash -c \"powershell -c Get-Date\"",
                "a PowerShell payload routed through a bash entry point is disabled");
    }

    @Test
    void bashBackgroundOperatorIsNotTheCallOperator() {
        // Bash uses a trailing & to run a command in the background; what follows it is neither a parenthesis nor
        // a dollar sign.
        assertNotRefused("sleep 10 &");
        assertNotRefused("make build & make test");
    }

    @Test
    void unbalancedQuoteIsRefusedAsUnreadable() {
        assertRefused("bash -c \"sudo id", CommandStructureGuard.UNREADABLE_RULE);
        assertRefused("bash -c 'sudo id", CommandStructureGuard.UNREADABLE_RULE);
    }

    @Test
    void unbalancedSubstitutionIsRefusedAsUnreadable() {
        assertRefused("echo $(sudo id", CommandStructureGuard.UNREADABLE_RULE);
        assertRefused("echo `sudo id", CommandStructureGuard.UNREADABLE_RULE);
        assertRefused("bash <(sudo id", CommandStructureGuard.UNREADABLE_RULE);
    }

    @Test
    void undecodableOrMissingEncodedPayloadIsRefusedAsUnreadable() {
        assertRefused("powershell -enc @@@not-base64@@@", CommandStructureGuard.UNREADABLE_RULE);
        assertRefused("powershell -enc", CommandStructureGuard.UNREADABLE_RULE);
        assertRefused("powershell -enc " + encoded(""), CommandStructureGuard.UNREADABLE_RULE);
    }

    @Test
    void theFormsInsideAnEncodedPayloadAreRefused() {
        // The decoded script is about to run, so the forms that hide a command are looked for in it as they are
        // in a command passed with -c. They were not, and a script that only carried a form was let through.
        assertFormRefused(encodedCommand("iex (Get-Content x)"), "Invoke-Expression is disabled");
        assertFormRefused(encodedCommand("Invoke-Expression 'whoami'"), "Invoke-Expression is disabled");
        assertFormRefused(encodedCommand("[scriptblock]::Create('whoami')"),
                "[scriptblock]::Create is disabled");
        assertFormRefused(encodedCommand("& $script"), "the PowerShell call operator & is disabled");
        assertFormRefused(encodedCommand("Get-Date; & (Get-Content x)"),
                "the PowerShell call operator & is disabled");
    }

    @Test
    void anEncodedPayloadWithoutTheFormsIsNotRefused() {
        // A script that only carries a word as text, or a form the reference implementation lets through, is not
        // the form; the rest of the policy decides the call.
        assertNotRefused(encodedCommand("Get-Date"));
        assertNotRefused(encodedCommand("Get-ChildItem"));
        assertNotRefused(encodedCommand("Write-Output 'grep iex .'"));
        assertNotRefused(encodedCommand("& \"./script.ps1\""));
        assertNotRefused(encodedCommand("& {Get-Date}"));
    }

    @Test
    void nestingBeyondTheLimitIsRefusedAsUnreadable() {
        // The limit is the one the command guard reads to; one level past it can no longer be read.
        assertNotRefused(nestedWrappers(CommandGuard.MAX_NESTING));
        assertRefused(nestedWrappers(CommandGuard.MAX_NESTING + 1), CommandStructureGuard.UNREADABLE_RULE);
    }

    @Test
    void nestedCommandsBeyondTheLimitAreRefusedAsUnreadable() {
        // The outer command counts, so 63 nested commands are the last count that is read. The nested commands
        // are wrapped in bash -c, which is a form the guard does not refuse, so only the count can refuse them.
        assertNotRefused(siblings(CommandGuard.MAX_NESTED_COMMANDS - 1));
        assertRefused(siblings(CommandGuard.MAX_NESTED_COMMANDS), CommandStructureGuard.UNREADABLE_RULE);
    }

    @Test
    void posixSubstitutionsAreRefusedWithThePatternsOfTheReferenceImplementation() {
        assertRefused("echo `id`", CommandStructureGuard.RULE_PREFIX + "backtick command substitution");
        assertRefused("echo $(id)", CommandStructureGuard.RULE_PREFIX + "$() command substitution");
        assertRefused("bash <(id)", CommandStructureGuard.RULE_PREFIX + "process substitution <() or >()");
        assertRefused("cat >(tee log)", CommandStructureGuard.RULE_PREFIX + "process substitution <() or >()");
    }

    @Test
    void posixSubstitutionsAreRefusedEvenWithoutAForbiddenCommand() {
        // The form itself is refused, whatever it runs: a static check cannot tell what it will run.
        assertRefused("git commit -m \"fix: $(whoami) typo\"",
                CommandStructureGuard.RULE_PREFIX + "$() command substitution");
        assertRefused("echo `date`", CommandStructureGuard.RULE_PREFIX + "backtick command substitution");
    }

    @Test
    void aSingleQuotedDollarSubstitutionIsRefusedAsTheReferenceImplementationDoes() {
        // The reference implementation exempts a single quote for the backtick only; its rule for $(...) has no
        // such exemption, so literal text between single quotes is refused as well. The rule is carried over as it
        // is, so the two implementations refuse the same commands.
        assertRefused("echo '$(id)'", CommandStructureGuard.RULE_PREFIX + "$() command substitution");
    }

    @Test
    void singleQuotedBacktickIsLiteralTextAndNotRefused() {
        // A single-quoted backtick is text the shell never runs. The reference implementation keeps a look-behind
        // for it, so its behaviour is kept as it is.
        assertNotRefused("echo '`id`'");
    }

    @Test
    void doubleQuotedSubstitutionStillRunsAndIsRefused() {
        // In bash a double quote does not suppress a substitution; only a single quote does.
        assertRefused("echo \"$(id)\"", CommandStructureGuard.RULE_PREFIX + "$() command substitution");
        assertRefused("echo \"`id`\"", CommandStructureGuard.RULE_PREFIX + "backtick command substitution");
    }

    @Test
    void parenthesesThatAreNotASubstitutionAreNotRefused() {
        assertNotRefused("echo \"text (in parentheses)\"");
        assertNotRefused("ls -la");
        assertNotRefused("bash -c \"ls\"");
    }

    @Test
    void aRefusalCarriesTheRuleOfTheFormAndTheLevelDeny() {
        PermissionResult result = guard.evaluate("bash", Map.of("command", "iex (Get-Content x)"));

        assertEquals(PermissionLevel.DENY, result.getPermission());
        assertEquals(CommandStructureGuard.RULE_PREFIX + "Invoke-Expression is disabled", result.getMatchedRule());
        assertEquals("Invoke-Expression is disabled", result.getReason());
    }

    @Test
    void aCallWithoutACommandIsLeftToTheRestOfThePolicy() {
        assertNull(guard.evaluate("bash", null));
        assertNull(guard.evaluate("bash", Map.of()));
        assertNull(guard.evaluate("bash", Map.of("command", "   ")));
        assertNull(guard.evaluate("bash", Map.of("command", 42)));
    }

    /**
     * Asserts the refusal of a form by the label of the form, without the rule prefix.
     *
     * @param command the command to judge
     * @param label the label of the form, as the reference implementation names it
     */
    private void assertFormRefused(String command, String label) {
        assertRefused(command, CommandStructureGuard.RULE_PREFIX + label);
    }

    private void assertRefused(String command, String rule) {
        PermissionResult result = guard.evaluate("bash", Map.of("command", command));
        assertEquals(PermissionLevel.DENY, result.getPermission(), command);
        assertEquals(rule, result.getMatchedRule(), command);
    }

    private void assertNotRefused(String command) {
        assertNull(guard.evaluate("bash", Map.of("command", command)), command);
    }

    private static String encoded(String script) {
        byte[] bytes = script.getBytes(StandardCharsets.UTF_16LE);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * A call of the PowerShell host that carries the script as an encoded payload.
     *
     * @param script the script the payload decodes to
     * @return the command of the call
     */
    private static String encodedCommand(String script) {
        return "powershell -EncodedCommand " + encoded(script);
    }

    /**
     * Wraps a command in the given number of {@code bash -c} layers, each double-quoting its payload.
     *
     * @param layers the number of {@code bash -c} layers to add
     * @return the wrapped command
     */
    private static String nestedWrappers(int layers) {
        String text = "sudo id";
        for (int i = 0; i < layers; i++) {
            text = "bash -c \"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return text;
    }

    /**
     * Joins the given number of {@code bash -c "id"} calls with a separator, so each one is a nested command.
     *
     * @param count the number of calls to join
     * @return the joined command
     */
    private static String siblings(int count) {
        return String.join("; ", java.util.Collections.nCopies(count, "bash -c \"id\""));
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.shell.bash;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for the command guard.
 *
 * <p>Each wrapping form is exercised on both sides: a nested command the hard refusal names is refused, and a
 * nested command it does not name is not. The bounds are tested at the last value that passes and the first that
 * is refused.
 *
 * <p>The forms that hide a command from a static read -- the PowerShell forms, the POSIX substitutions and a
 * wrapping that cannot be read -- are not refused here. They are the business of {@link CommandStructureGuard},
 * which the permission engine asks only while the policy is on.
 */
class CommandGuardTest {
    private static final String PRIVILEGE = "privilege escalation commands are disabled";
    private static final String SYSTEM_CONTROL = "system service and mount control commands are disabled";
    private static final String DESTRUCTIVE = "destructive host commands are disabled";

    @Test
    void wrappedPrivilegeCommandIsRefused() {
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c \"sudo id\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c 'sudo id'"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c sudo id"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo $(sudo id)"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo `sudo id`"));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash <(sudo id)"));
    }

    @Test
    void wrappedSystemCommandIsRefused() {
        String reason = CommandGuard.prohibitedReason("bash -c 'systemctl stop nginx'");
        assertEquals(SYSTEM_CONTROL, reason);
        reason = CommandGuard.prohibitedReason("bash -c \"rm -rf / --no-preserve-root\"");
        assertEquals(DESTRUCTIVE, reason);
    }

    @Test
    void wrappedCommandInDoubleQuotesIsAlsoRead() {
        // In bash a double quote does not suppress a substitution; only a single quote does.
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo \"$(sudo id)\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("echo \"`sudo id`\""));
    }

    @Test
    void wrappedCommandInSingleQuotesIsNotACommand() {
        // A single-quoted substitution is literal text the shell never runs.
        assertEquals("", CommandGuard.prohibitedReason("echo '$(sudo id)'"));
        assertEquals("", CommandGuard.prohibitedReason("echo '`sudo id`'"));
    }

    @Test
    void legallyNestedWrappersAreReadThrough() {
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c \"bash -c 'sudo id'\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -c \"bash -c 'bash -c \\\"sudo id\\\"'\""));
    }

    @Test
    void optionsBeforeTheCommandOptionAreRead() {
        // The options of the shell that stand before -c do not hide the command: the shell reads them as
        // switches without a value, and the command is what follows the c.
        for (String command : List.of(
                "bash -x -c \"sudo id\"",
                "bash -e -c \"sudo id\"",
                "bash --noprofile --norc -c \"sudo id\"",
                "bash -lc \"sudo id\"",
                "sh -eu -c 'sudo id'",
                "sh -xc 'sudo id'",
                "cd /tmp && bash -o pipefail -c \"sudo id\"")) {
            assertEquals(PRIVILEGE, CommandGuard.prohibitedReason(command), command);
        }
    }

    @Test
    void theValueOfAnOptionIsNotReadAsTheCommand() {
        // -o, -O, --rcfile and --init-file take the next word as their value. The value is skipped, and the
        // command is read after it; a value that happens to be followed by -c is not mistaken for one.
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -o pipefail -c \"sudo id\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -O extdebug -c \"sudo id\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash --rcfile /tmp/rc -c \"sudo id\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash --rcfile=/tmp/rc -c \"sudo id\""));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash --init-file /tmp/rc -c \"sudo id\""));
        // The same options written together after one dash: -euo pipefail is -e, -u and -o pipefail.
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason("bash -euo pipefail -c \"sudo id\""));
        // A valued option written last in the group, with nothing after it, leaves no command to read.
        assertEquals("", CommandGuard.prohibitedReason("bash -o pipefail"));
        assertEquals("", CommandGuard.prohibitedReason("bash -euo"));
    }

    @Test
    void aScriptFileIsNotReadAsTheCommand() {
        // A word that is not an option is the script file the shell runs; the commands are in that file, so
        // there is nothing to read here, and the file is not refused however it is named.
        for (String command : List.of(
                "bash script.sh",
                "bash -x script.sh",
                "bash --noprofile script.sh",
                "bash -- -c",
                "/bin/sh /opt/tool.sh")) {
            assertEquals("", CommandGuard.prohibitedReason(command), command);
            assertEquals(List.of(command), CommandGuard.expand(command), command);
        }
    }

    @Test
    void encodedPowerShellPayloadIsDecodedAndRefused() {
        String reason = CommandGuard.prohibitedReason(
                "powershell -EncodedCommand " + encoded("sudo id"));
        assertEquals(PRIVILEGE, reason);
    }

    @Test
    void encodedPowerShellAbbreviationIsDecodedAndRefused() {
        // PowerShell accepts any unambiguous prefix of a parameter name; the reference only knows the full name.
        String reason = CommandGuard.prohibitedReason("pwsh -enc " + encoded("sudo id"));
        assertEquals(PRIVILEGE, reason);
    }

    @Test
    void encodedPowerShellPayloadWithoutForbiddenCommandIsNotRefused() {
        String reason = CommandGuard.prohibitedReason(
                "powershell -EncodedCommand " + encoded("Get-Date"));
        assertEquals("", reason);
    }

    @Test
    void unbalancedQuoteIsLeftToTheStructureGuard() {
        // The outer text names no hard refusal, so the guard has nothing against the call; the unreadable
        // form itself is refused by the structure guard while the policy is on.
        assertEquals("", CommandGuard.prohibitedReason("bash -c \"sudo id"));
        assertEquals("", CommandGuard.prohibitedReason("bash -c 'sudo id"));
    }

    @Test
    void unbalancedSubstitutionIsLeftToTheStructureGuard() {
        assertEquals("", CommandGuard.prohibitedReason("echo $(sudo id"));
        assertEquals("", CommandGuard.prohibitedReason("echo `sudo id"));
        assertEquals("", CommandGuard.prohibitedReason("bash <(sudo id"));
    }

    @Test
    void undecodableOrMissingEncodedPayloadIsLeftToTheStructureGuard() {
        assertEquals("", CommandGuard.prohibitedReason("powershell -enc @@@not-base64@@@"));
        assertEquals("", CommandGuard.prohibitedReason("powershell -enc"));
        assertEquals("", CommandGuard.prohibitedReason("powershell -enc " + encoded("")));
    }

    @Test
    void nestingBeyondTheLimitIsLeftToTheStructureGuard() {
        String seven = nestedWrappers(CommandGuard.MAX_NESTING - 1);
        String eight = nestedWrappers(CommandGuard.MAX_NESTING);
        String nine = nestedWrappers(CommandGuard.MAX_NESTING + 1);
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason(seven));
        assertEquals(PRIVILEGE, CommandGuard.prohibitedReason(eight));
        assertEquals("", CommandGuard.prohibitedReason(nine));
    }

    @Test
    void nestedCommandsBeyondTheLimitAreLeftToTheStructureGuard() {
        // The outer command counts, so 63 siblings are the last count that is read; beyond it the guard lets go.
        String last = siblings(CommandGuard.MAX_NESTED_COMMANDS - 1);
        String first = siblings(CommandGuard.MAX_NESTED_COMMANDS);
        assertEquals("", CommandGuard.prohibitedReason(last));
        assertEquals("", CommandGuard.prohibitedReason(first));
    }

    @Test
    void harmlessWrappedCommandsAreNotRefused() {
        for (String command : List.of("bash -c \"ls\"", "bash -c ls", "bash -c 'git status'",
                "echo \"text (in parentheses)\"", "ls -la")) {
            assertEquals("", CommandGuard.prohibitedReason(command), command);
        }
    }

    @Test
    void substitutionWithoutForbiddenCommandIsNotRefusedHere() {
        // The nested command names no hard refusal, so the hard refusal lets go; the substitution itself is
        // refused by the structure guard while the policy is on.
        assertEquals("", CommandGuard.prohibitedReason("git commit -m \"fix: $(whoami) typo\""));
        assertEquals("", CommandGuard.prohibitedReason("echo `date`"));
    }

    @Test
    void variableHoldingACommandIsLeftToThePolicy() {
        // A value built at run time cannot be read by a static check; the guard does not refuse it.
        assertEquals("", CommandGuard.prohibitedReason("cmd=\"sudo id\"; bash -c \"$cmd\""));
    }

    @Test
    void powershellFormsAreLeftToTheStructureGuard() {
        // The PowerShell forms are not hard refusals: they are refused by the structure guard, not here.
        assertEquals("", CommandGuard.prohibitedReason("powershell -c \"iex (Get-Content x)\""));
        assertEquals("", CommandGuard.prohibitedReason("iex (Get-Content x)"));
        assertEquals("", CommandGuard.prohibitedReason("[scriptblock]::Create('x')"));
        assertEquals("", CommandGuard.prohibitedReason("& \"./script.ps1\""));
        assertEquals("", CommandGuard.prohibitedReason("bash -c \"powershell -c Get-Date\""));
    }

    @Test
    void expandListsOuterCommandFirstThenNested() {
        List<String> expanded = CommandGuard.expand("bash -c \"sudo id\"");
        assertNotNull(expanded);
        assertEquals(List.of("bash -c \"sudo id\"", "sudo id"), expanded);
    }

    @Test
    void expandReturnsEmptyForBlankAndNullForUnreadable() {
        assertEquals(List.of(), CommandGuard.expand(null));
        assertEquals(List.of(), CommandGuard.expand("   "));
        assertNull(CommandGuard.expand("bash -c \"sudo id"));
    }

    @Test
    void nullCommandIsLeftToTheClassifier() {
        // The guard does not judge an empty command; the classifier reports it as required.
        assertEquals("command is required", CommandGuard.prohibitedReason(null));
    }

    @Test
    void hardRulesAreAppliedToEveryNestedCommand() {
        List<String> seen = new java.util.ArrayList<>();
        CommandGuard.prohibitedReason("bash -c \"ls\"; echo $(id)", nested -> {
            seen.add(nested);
            return "";
        });
        assertEquals(List.of("bash -c \"ls\"; echo $(id)", "ls", "id"), seen);
    }

    @Test
    void outerCommandIsJudgedBeforeNestedCommands() {
        // The outer text still reaches the classifier first, so an unwrapped refusal keeps its rule.
        assertEquals(DESTRUCTIVE, CommandGuard.prohibitedReason("rm -rf / --no-preserve-root; bash -c \"ls\""));
    }

    @Test
    void unreadableWrappingStillJudgesTheOuterText() {
        // A wrapping that cannot be read leaves the nested commands unknown; the outer text is still judged, so a
        // hard refusal that does not depend on wrapping keeps its reason.
        assertEquals(DESTRUCTIVE, CommandGuard.prohibitedReason("rm -rf / --no-preserve-root; bash -c \"ls"));
    }

    private static String encoded(String script) {
        byte[] bytes = script.getBytes(StandardCharsets.UTF_16LE);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Wraps a privilege command in the given number of {@code bash -c} layers. Each layer double-quotes its
     * payload and escapes the double quotes the payload already holds, which is how a model writes deep nesting.
     */
    private static String nestedWrappers(int layers) {
        String text = "sudo id";
        for (int i = 0; i < layers; i++) {
            text = "bash -c \"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return text;
    }

    private static String siblings(int count) {
        StringBuilder text = new StringBuilder("echo");
        for (int i = 0; i < count; i++) {
            text.append(" $(id)");
        }
        return text.toString();
    }
}

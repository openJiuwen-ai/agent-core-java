/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The host process guard: what it refuses, what it leaves alone, and that it reads nothing when it has no
 * target to compare.
 */
class HostGuardTest {

    private static final long SELF = 4242L;

    private static final long CHILD = 7777L;

    private static final long OTHER = 99999L;

    @Test
    void aKillOfTheAgentProcessIsRefused() {
        for (String command : new String[] {
                "kill " + SELF,
                "kill -9 " + SELF,
                "kill -s KILL " + SELF,
                "kill -n 9 " + SELF,
                "kill -- " + SELF,
                "kill -0 " + SELF,
                "/bin/kill " + SELF,
                "sudo kill " + SELF,
                "kill " + OTHER + " " + SELF,
                "echo done; kill " + SELF,
                "sleep 1 & kill " + SELF}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getMatchedRule()).as(command).isEqualTo(HostGuard.RULE);
            assertThat(result.getReason()).as(command).contains(String.valueOf(SELF));
        }
    }

    @Test
    void aKillOfAProcessTheAgentStartedIsRefused() {
        PermissionResult result = guard().evaluate("bash", Map.of("command", "kill " + CHILD));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains(String.valueOf(CHILD));
    }

    @Test
    void aKillOfAnotherProcessSaysNothing() {
        for (String command : new String[] {
                "kill " + OTHER,
                "kill -9 " + OTHER,
                "kill -l",
                "kill %1"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aKillThatOnlyListsSignalsSaysNothing() {
        // The number after -l is a signal to name, not a process to signal.
        assertThat(guard().evaluate("bash", Map.of("command", "kill -l " + SELF))).isNull();
    }

    @Test
    void theWindowsFormsOfAKillAreRead() {
        for (String command : new String[] {
                "taskkill /PID " + SELF + " /F",
                "taskkill /pid:" + SELF,
                "taskkill /pid=" + SELF,
                "taskkill /FI \"PID eq " + SELF + "\"",
                "Stop-Process -Id " + SELF,
                "Stop-Process -Id(" + SELF + ")",
                "spps -Id " + OTHER + "," + SELF,
                "stop-process -id " + SELF + " -force",
                "wmic process where processid=" + SELF + " delete",
                "wmic process where processid=" + SELF + " call terminate",
                "Invoke-CimMethod -InputObject (Get-CimInstance Win32_Process -Filter \"ProcessId=" + SELF
                        + "\") -MethodName Terminate"}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
        }
    }

    @Test
    void theWindowsFormsOfAnotherProcessSayNothing() {
        for (String command : new String[] {
                "taskkill /PID " + OTHER,
                "Stop-Process -Id " + OTHER,
                "wmic process where processid=" + OTHER + " delete"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aKillWordInsideQuotesIsNotACommand() {
        for (String command : new String[] {
                "echo 'kill " + SELF + "'",
                "echo \"taskkill /PID " + SELF + "\"",
                "grep kill " + SELF + " notes.txt"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aKillWordThatIsAnArgumentOfAnotherCommandIsNotACommand() {
        assertThat(guard().evaluate("bash", Map.of("command", "echo kill " + SELF))).isNull();
    }

    @Test
    void aProcessListingHandedToATerminationCommandIsRefused() {
        for (String command : new String[] {
                "Get-Process | Stop-Process",
                "gps | spps",
                "ps | xargs kill",
                "ps aux | grep x | xargs kill",
                "ps -ef | xargs kill -9",
                "tasklist | taskkill",
                "Get-Process python | Stop-Process"}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getReason()).as(command).contains("process listing");
        }
    }

    @Test
    void aListingThatNamesItsProcessesIsNotReadAsAListingOfEverything() {
        for (String command : new String[] {
                "Get-Process -Id " + OTHER + " | Stop-Process",
                "Get-Process -Name notepad | Stop-Process"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aListingThatIsNotHandedToATerminationCommandSaysNothing() {
        for (String command : new String[] {
                "ps | grep java",
                "ps | wc -l",
                "ps aux | head -1"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aTargetThatNamesTheAgentProcessIsRefused() {
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> "java");

        for (String command : new String[] {
                "taskkill /IM java.exe /F",
                "taskkill /im java",
                "Stop-Process -Name java",
                "pkill java",
                "killall java",
                "pkill -f java",
                "pkill -9 -f java",
                "killall -9 java",
                "pkill -u root java",
                "pkill -f 'java -jar x.jar'"}) {
            PermissionResult result = guard.evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getReason()).as(command).contains("by its name");
        }
    }

    @Test
    void aTargetThatNamesAPatternOfTheAgentProcessIsRefused() {
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> "java");

        assertThat(guard.evaluate("bash", Map.of("command", "pkill jav*"))).isNotNull();
        assertThat(guard.evaluate("bash", Map.of("command", "taskkill /IM java*"))).isNotNull();
    }

    @Test
    void aTargetThatNamesTheAgentProcessAsAnExpressionIsRefused() {
        // pkill and killall match the name as an extended regular expression, not as a glob.
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> "java");

        for (String command : new String[] {
                "pkill '^java$'",
                "pkill 'j.va'",
                "pkill 'java|python'",
                "pkill '^j'",
                "killall -r 'ja.a'",
                "pkill -f '^java -jar x.jar$'"}) {
            PermissionResult result = guard.evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getReason()).as(command).contains("by its name");
        }
    }

    @Test
    void aTargetThatIsNotAnExpressionIsRefusedBecauseItCannotBeRead() {
        // An expression that does not compile names an unknown set of processes; the guard does not let it through.
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> "java");

        assertThat(guard.evaluate("bash", Map.of("command", "pkill 'java('"))).isNotNull();
    }

    @Test
    void aTargetThatNamesAProcessGroupIsRefused() {
        for (String command : new String[] {
                "kill 0",
                "kill -9 0",
                "kill -- -1",
                "kill -- -" + SELF,
                "kill -9 -- -1",
                "sudo kill -- -1",
                // The signal is named once; a negative number after it is a process group, with or without --.
                "kill -9 -1",
                "kill -s 9 -1",
                "kill -s KILL -1",
                "kill -9 -" + SELF,
                "kill -s 9 -" + SELF,
                "sh -c 'kill -9 -1'"}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getReason()).as(command).contains("group");
        }
    }

    @Test
    void aSignalNumberIsNotReadAsAProcessGroup() {
        // -9 is the signal, and the target after it is a process.
        assertThat(guard().evaluate("bash", Map.of("command", "kill -9 " + OTHER))).isNull();
        assertThat(guard().evaluate("bash", Map.of("command", "kill -s KILL " + OTHER))).isNull();
        // A lone negative option is the signal, and nothing is targeted.
        assertThat(guard().evaluate("bash", Map.of("command", "kill -1"))).isNull();
        assertThat(guard().evaluate("bash", Map.of("command", "kill -9"))).isNull();
    }

    @Test
    void aTargetThatNamesAnotherProcessSaysNothing() {
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> "java");

        for (String command : new String[] {
                "pkill notepad",
                "taskkill /IM notepad.exe",
                "Stop-Process -Name node",
                "pkill -f x.jar"}) {
            assertThat(guard.evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aNameTargetIsNotComparedWhenTheProcessNameIsUnknown() {
        // Without the name of the process nothing can be said about a target that names one.
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> null);

        assertThat(guard.evaluate("bash", Map.of("command", "pkill java"))).isNull();
    }

    @Test
    void aCommandContinuedOnTheNextLineIsReadAsOneCommand() {
        HostGuard guard = new HostGuard(() -> Set.of(SELF), () -> "java");

        assertThat(guard.evaluate("bash", Map.of("command", "kill \\\n " + SELF))).isNotNull();
        assertThat(guard.evaluate("bash", Map.of("command", "pkill `\n-f java"))).isNotNull();
    }

    @Test
    void aCommandWithoutATerminationTargetDoesNotReadTheProtectedSet() {
        boolean[] asked = {false};
        HostGuard guard = new HostGuard(() -> {
            asked[0] = true;
            return Set.of(SELF);
        }, () -> "java");

        assertThat(guard.evaluate("bash", Map.of("command", "ls -la"))).isNull();
        assertThat(guard.evaluate("bash", Map.of("command", "kill -l"))).isNull();

        assertThat(asked[0]).isFalse();
    }

    @Test
    void aTerminationTargetOfAnotherProcessSaysNothingAfterReadingTheSet() {
        boolean[] asked = {false};
        HostGuard guard = new HostGuard(() -> {
            asked[0] = true;
            return Set.of(SELF);
        }, () -> "java");

        assertThat(guard.evaluate("bash", Map.of("command", "kill " + OTHER))).isNull();

        assertThat(asked[0]).isTrue();
    }

    @Test
    void aCommandWithoutTheCommandArgumentSaysNothing() {
        assertThat(guard().evaluate("bash", Map.of())).isNull();
        assertThat(guard().evaluate("bash", Map.of("command", "   "))).isNull();
        assertThat(guard().evaluate("bash", null)).isNull();
    }

    @Test
    void aToolWithoutACommandArgumentSaysNothing() {
        assertThat(guard().evaluate("read_file", Map.of("path", "a"))).isNull();
    }

    @Test
    void theProtectedSetIsReadOnEveryCall() {
        Set<Long> protectedSet = new HashSet<>(Set.of(SELF));
        HostGuard guard = new HostGuard(() -> protectedSet, () -> "java");

        assertThat(guard.evaluate("bash", Map.of("command", "kill " + CHILD))).isNull();

        // A process started after the first call is protected at the next one.
        protectedSet.add(CHILD);

        assertThat(guard.evaluate("bash", Map.of("command", "kill " + CHILD))).isNotNull();
    }

    @Test
    void theCurrentProcessIsInItsOwnTree() {
        assertThat(HostGuard.currentProcessTree()).contains(ProcessHandle.current().pid());
    }

    @Test
    void aKillBehindWrappersIsReadWithTheValuesOfTheWrappersSkipped() {
        for (String command : new String[] {
                "sudo -u root kill " + SELF,
                "timeout 5 kill " + SELF,
                "env FOO=bar kill " + SELF,
                "sudo -- kill " + SELF,
                "sudo timeout 5 kill " + SELF}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains(String.valueOf(SELF));
        }
    }

    @Test
    void aValueOfAWrapperIsNotReadAsATarget() {
        // 4242 is the user number sudo is told to run as, and the duration timeout is told to wait; neither
        // is a process the call terminates.
        for (String command : new String[] {
                "sudo -u " + SELF + " true",
                "timeout " + SELF + " true",
                "env A=" + SELF + " true"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aKillWordInsideAQuotedStringWithAnEscapedQuoteIsNotACommand() {
        // The backslash escapes the quote, so the whole text is one quoted span.
        for (String command : new String[] {
                "echo \"a \\\"kill " + SELF + "\\\" b\"",
                "echo \"before \\\" kill " + SELF + " after\"",
                "grep 'it''s kill " + SELF + "'"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aKillAfterAnEscapedQuoteIsStillReadAsACommand() {
        // The escaped quote does not end the string, but the string does end, and what follows runs.
        PermissionResult result = guard().evaluate("bash", Map.of("command",
                "echo \"a \\\" b\" ; kill " + SELF));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains(String.valueOf(SELF));
    }

    @Test
    void aKillInsideTheCommandTextOfAShellIsRefused() {
        // The command that runs is the one inside the shell, not the shell itself.
        for (String command : new String[] {
                "sh -c \"kill " + SELF + "\"",
                "bash -c 'kill " + SELF + "'",
                "sh -lc \"kill " + SELF + "\"",
                "bash -o pipefail -c \"kill " + SELF + "\"",
                "sudo sh -c \"kill " + SELF + "\"",
                "env FOO=1 bash -c \"kill " + SELF + "\"",
                "eval \"kill " + SELF + "\"",
                "eval 'kill " + SELF + "' extra",
                "cmd /c \"taskkill /pid " + SELF + "\"",
                "cmd /k \"taskkill /pid " + SELF + "\"",
                "cmd /C \"taskkill /pid " + SELF + "\"",
                "cmd.exe /c \"taskkill /pid " + SELF + "\"",
                "cmd /c taskkill /pid " + SELF,
                "cmd /c \"echo a & taskkill /pid " + SELF + "\"",
                "sh -c \"echo a & kill " + SELF + "\"",
                "powershell -Command \"Stop-Process -Id " + SELF + "\"",
                "powershell -c \"Stop-Process -Id " + SELF + "\"",
                "powershell -NoProfile -Command \"Stop-Process -Id " + SELF + "\"",
                "sh -c \"bash -c 'kill " + SELF + "'\""}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getReason()).as(command).contains(String.valueOf(SELF));
        }
    }

    @Test
    void aNamedTargetInsideTheCommandTextOfAShellIsRefused() {
        for (String command : new String[] {
                "sh -c \"pkill java\"",
                "bash -c \"killall java\"",
                "cmd /c \"taskkill /im java.exe\"",
                "powershell -Command \"Stop-Process -Name java\"",
                "eval \"pkill java\""}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains("java");
        }
    }

    @Test
    void aTargetInQuotesIsReadAsATarget() {
        // The shell hands the quoted number to kill as it is, so the quotes hide nothing.
        for (String command : new String[] {
                "kill \"" + SELF + "\"",
                "kill '" + SELF + "'",
                "kill -9 '" + SELF + "'"}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains(String.valueOf(SELF));
        }
    }

    @Test
    void aTargetTheShellFillsInIsRefusedBecauseItCannotBeRead() {
        // $PPID is the process that runs the shell, and the shell runs inside the agent.
        for (String command : new String[] {
                "kill $PPID",
                "kill \"$PPID\"",
                "kill '$PPID'",
                "sh -c \"kill $PPID\"",
                "kill `cat pid`"}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
            assertThat(result.getReason()).as(command).contains("filled in by the shell");
        }
    }

    @Test
    void aShellWhoseTextCannotBeReadIsRefused() {
        for (String command : new String[] {
                "powershell -EncodedCommand UABDAGwAYQB0AGgA",
                "sh -c",
                "cmd /c"}) {
            PermissionResult result = guard().evaluate("bash", Map.of("command", command));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.DENY);
        }
    }

    @Test
    void aKillWordThatIsAnArgumentOfAnotherCommandIsNotReadInsideTheShellOfAnother() {
        // The word is quoted and stands as an argument of echo, inside a text that cannot be split; it is not
        // a command.
        for (String command : new String[] {
                "echo \"before \\\" kill " + SELF + " after\"",
                "echo 'sh -c \"kill " + SELF + "\"'",
                "echo \"kill " + SELF + "\"",
                "grep kill " + SELF + " notes.txt"}) {
            assertThat(guard().evaluate("bash", Map.of("command", command))).as(command).isNull();
        }
    }

    @Test
    void aProcessStartedByThisProcessIsInTheTree() throws Exception {
        // A process that stays alive until the test ends it: java -version exits at once, and the tree is read
        // after the read of the process, so a short-lived child is gone before the guard can see it.
        Process child = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp",
                System.getProperty("java.class.path"), Sleeper.class.getName()).start();
        try {
            // The child needs a moment to appear in the table of children of this process.
            Set<Long> tree = Set.of();
            for (int attempt = 0; attempt < 50 && !tree.contains(child.pid()); attempt++) {
                tree = HostGuard.currentProcessTree();
                if (!tree.contains(child.pid())) {
                    Thread.sleep(100L);
                }
            }
            assertThat(tree).contains(child.pid());
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    /** A process that waits until it is destroyed, started by the test above. */
    public static final class Sleeper {
        public static void main(String[] args) throws Exception {
            Thread.sleep(60_000L);
        }

        private Sleeper() {
        }
    }

    private HostGuard guard() {
        return new HostGuard(() -> Set.of(SELF, CHILD), () -> "java");
    }
}

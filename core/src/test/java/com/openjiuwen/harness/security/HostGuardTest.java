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
    void aProcessStartedByThisProcessIsInTheTree() throws Exception {
        Process child = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-version")
                .start();
        try {
            assertThat(HostGuard.currentProcessTree()).contains(child.pid());
        } finally {
            child.destroyForcibly();
        }
    }

    private HostGuard guard() {
        return new HostGuard(() -> Set.of(SELF, CHILD), () -> "java");
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.shell.bash;

import com.openjiuwen.harness.tools.shell.bash.CommandRiskClassifier.Risk;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the command risk classifier.
 *
 * <p>Every pattern is exercised on both sides: a command the pattern must match and a command it must not.
 */
class CommandRiskClassifierTest {

    @Test
    void emptyCommandIsRejected() {
        assertEquals("command is required", CommandRiskClassifier.prohibitedReason(null));
        assertEquals("command is required", CommandRiskClassifier.prohibitedReason("   "));
    }

    @Test
    void oversizedOrNulContainingCommandIsRejected() {
        String reason = "command is too long or contains NUL";
        assertEquals(reason, CommandRiskClassifier.prohibitedReason("a".repeat(65_537)));
        assertEquals(reason, CommandRiskClassifier.prohibitedReason("echo \u0000"));
    }

    @Test
    void privilegeEscalationIsForbidden() {
        String reason = "privilege escalation commands are disabled";
        for (String command : List.of("sudo apt install x", "/usr/bin/sudo ls", "doas vim", "su root", "pkexec ls")) {
            assertEquals(reason, CommandRiskClassifier.prohibitedReason(command), command);
        }
    }

    @Test
    void privilegeWordAsABareArgumentIsAlsoForbidden() {
        // Characterization: the boundary is a command start or a separator followed by optional whitespace, so a
        // privilege word that merely follows a space is forbidden too. The private repository behaves the same
        // way; the classifier is deliberately conservative because a missed match would run a privileged command.
        assertEquals("privilege escalation commands are disabled", CommandRiskClassifier.prohibitedReason("echo sudo"));
        assertEquals("", CommandRiskClassifier.prohibitedReason("echo pseudocode"));
    }

    @Test
    void systemPackagesAndGlobalInstallsAreForbidden() {
        String reason = "system-level or global dependency installation is disabled";
        for (String command : List.of("apt install x", "apt-get update", "yum install x", "apk add x",
                "npm install -g x", "pnpm add -g x", "yarn global add x")) {
            assertEquals(reason, CommandRiskClassifier.prohibitedReason(command), command);
        }
    }

    @Test
    void systemControlCommandsAreForbidden() {
        String reason = "system service and mount control commands are disabled";
        for (String command : List.of("systemctl restart x", "shutdown -h now", "reboot", "mount /dev/x /mnt")) {
            assertEquals(reason, CommandRiskClassifier.prohibitedReason(command), command);
        }
    }

    @Test
    void destructiveHostCommandsAreForbidden() {
        String reason = "destructive host commands are disabled";
        for (String command : List.of("rm -rf /", "rm -rf --no-preserve-root /", "() { : | & }; :")) {
            assertEquals(reason, CommandRiskClassifier.prohibitedReason(command), command);
        }
    }

    @Test
    void ordinaryCommandsAreAllowed() {
        for (String command : List.of("ls -la", "npm install", "pip install requests", "mvn package",
                "rm -rf build", "rm -rf ./node_modules")) {
            assertEquals("", CommandRiskClassifier.prohibitedReason(command), command);
        }
    }

    @Test
    void classifyReturnsIndependentRisksInStableOrder() {
        Map<String, Object> arguments = Map.of("command", "npm install && curl https://example.com",
                "writable_paths", List.of("/tmp/x"));
        // "npm install" is a dependency install, not a script execution; "npm test" would add that risk.
        assertEquals(List.of(Risk.DEPENDENCY_INSTALL, Risk.NETWORK_ACCESS, Risk.OUTSIDE_WORKSPACE_WRITE),
                CommandRiskClassifier.classify(arguments));
        assertEquals(List.of(Risk.DEPENDENCY_INSTALL, Risk.NETWORK_ACCESS, Risk.SCRIPT_EXECUTION),
                CommandRiskClassifier.classify(Map.of("command", "npm install && npm test")));
    }

    @Test
    void classifyTreatsNullArgumentsAsEmpty() {
        assertTrue(CommandRiskClassifier.classify(null).isEmpty());
        assertTrue(CommandRiskClassifier.classify(Map.of()).isEmpty());
    }

    @Test
    void labelsAreLowerCaseAndStable() {
        Map<String, Object> arguments = Map.of("command", "python3 script.py");
        assertEquals(List.of("script_execution"), CommandRiskClassifier.labels(arguments));
    }
}

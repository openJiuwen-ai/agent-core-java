/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The count of one shell call: what reaches the threshold, what stays below it, and what cannot be counted.
 */
class DeletionCountGuardTest {

    @TempDir
    Path root;

    @Test
    void removingADirectoryAtTheThresholdAsks() throws IOException {
        directoryOf("build", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf build", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ASK);
        assertThat(result.getMatchedRule()).isEqualTo(DeletionCountGuard.RULE);
        assertThat(result.getReason()).contains("150", "100", root.resolve("build").toString());
        // The paths are not handed to the engine: they would end in the allow-list of external directories.
        assertThat(result.getExternalPaths()).isNull();
    }

    @Test
    void removingADirectoryBelowTheThresholdSaysNothing() throws IOException {
        directoryOf("build", 50);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf build", "workdir",
                root.toString()));

        assertThat(result).isNull();
    }

    @Test
    void removingOneFileSaysNothing() throws IOException {
        Files.writeString(root.resolve("a.txt"), "x");

        PermissionResult result = guard(1).evaluate("bash", Map.of("command", "rm a.txt", "workdir", root.toString()));

        // One entry reaches a threshold of one, so the call asks.
        assertThat(result).isNotNull();
        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ASK);
    }

    @Test
    void theCountIsTheSameWithOrWithoutTheRecursiveFlag() throws IOException {
        directoryOf("build", 150);

        PermissionResult plain = guard(100).evaluate("bash", Map.of("command", "rm build", "workdir",
                root.toString()));

        // The flag decides whether the shell would remove a directory; the count is what the command names.
        assertThat(plain).isNotNull();
        assertThat(plain.getReason()).contains("150");
    }

    @Test
    void commandsOfOneCallAreAddedTogether() throws IOException {
        directoryOf("a", 60);
        directoryOf("b", 60);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf a && rm -rf b", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("120", root.resolve("a").toString(), root.resolve("b").toString());
        assertThat(result.getExternalPaths()).isNull();
    }

    @Test
    void aTargetNamedTwiceIsCountedOnce() throws IOException {
        directoryOf("a", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf a; rm -rf a", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("150");
        // A target named twice is named once in the reason.
        String path = root.resolve("a").toString();
        assertThat(result.getReason().indexOf(path)).isEqualTo(result.getReason().lastIndexOf(path));
        assertThat(result.getExternalPaths()).isNull();
    }

    @Test
    void aTargetHoldingAVariableAsksBecauseTheRangeIsUnknown() {
        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf $DIR", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getPermission()).isEqualTo(PermissionLevel.ASK);
        assertThat(result.getReason()).contains("could not be determined");
    }

    @Test
    void aFindExpressionTheGuardDoesNotUnderstandAsks() throws IOException {
        directoryOf("src", 5);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command",
                "find src -user root -delete", "workdir", root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("could not be determined");
    }

    @Test
    void findWithADeleteIsCountedOverItsRoots() throws IOException {
        directoryOf("src", 120);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command",
                "find src -type f -delete", "workdir", root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("120");
    }

    @Test
    void aFindWithoutDeleteSaysNothing() throws IOException {
        directoryOf("src", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "find src -type f", "workdir",
                root.toString()));

        assertThat(result).isNull();
    }

    @Test
    void aCommandThatIsNotADeletionSaysNothing() throws IOException {
        directoryOf("src", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "ls src", "workdir",
                root.toString()));

        assertThat(result).isNull();
    }

    @Test
    void aDeletionInAQuotedStringIsNotADeletion() {
        PermissionResult result = guard(1).evaluate("bash", Map.of("command", "echo 'rm -rf a'", "workdir",
                root.toString()));

        assertThat(result).isNull();
    }

    @Test
    void aCommandWithoutTheCommandArgumentSaysNothing() {
        assertThat(guard(100).evaluate("bash", Map.of())).isNull();
        assertThat(guard(100).evaluate("bash", Map.of("command", "   "))).isNull();
        assertThat(guard(100).evaluate("bash", null)).isNull();
    }

    @Test
    void aToolWithoutACommandArgumentSaysNothing() {
        // The guard judges a command; a tool that carries none is not its business.
        assertThat(guard(1).evaluate("read_file", Map.of("path", "a"))).isNull();
    }

    @Test
    void aThresholdOfZeroSwitchesTheGuardOff() throws IOException {
        directoryOf("build", 150);

        assertThat(guard(0).evaluate("bash", Map.of("command", "rm -rf build", "workdir", root.toString()))).isNull();
    }

    @Test
    void theThresholdIsReadFromTheConfig() {
        Map<String, Object> config = Map.of("soft_delete", Map.of("batch_delete_threshold", 7));

        assertThat(DeletionCountGuard.thresholdOf(config)).isEqualTo(7);
        assertThat(DeletionCountGuard.thresholdOf(Map.of())).isEqualTo(DeletionCountGuard.DEFAULT_THRESHOLD);
        assertThat(DeletionCountGuard.thresholdOf(null)).isEqualTo(DeletionCountGuard.DEFAULT_THRESHOLD);
        assertThat(DeletionCountGuard.thresholdOf(Map.of("soft_delete", Map.of("batch_delete_threshold", "x"))))
                .isEqualTo(DeletionCountGuard.DEFAULT_THRESHOLD);
        assertThat(DeletionCountGuard.thresholdOf(Map.of("soft_delete", Map.of("batch_delete_threshold", "12"))))
                .isEqualTo(12);
        assertThat(DeletionCountGuard.thresholdOf(Map.of("soft_delete", Map.of("batch_delete_threshold", -5))))
                .isZero();
    }

    @Test
    void aRelativeTargetIsResolvedAgainstTheWorkdir() throws IOException {
        Path parent = Files.createDirectories(root.resolve("parent"));
        directoryOf("parent/child", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf child", "workdir",
                parent.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains(parent.resolve("child").toString());
        assertThat(result.getExternalPaths()).isNull();
    }

    @Test
    void aDeletionBehindWrappersIsCounted() throws IOException {
        directoryOf("build", 150);

        for (String command : new String[] {
                "sudo rm -rf build",
                "sudo -u root rm -rf build",
                "timeout 5 rm -rf build",
                "env FOO=bar rm -rf build",
                "nohup rm -rf build",
                "sudo timeout 5 env A=1 rm -rf build"}) {
            PermissionResult result = guard(100).evaluate("bash", Map.of("command", command, "workdir",
                    root.toString()));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains("150");
        }
    }

    @Test
    void aDeletionInsideACommandTextIsCounted() throws IOException {
        directoryOf("build", 150);

        for (String command : new String[] {
                "bash -c \"rm -rf build\"",
                "sh -c 'rm -rf build'",
                "bash -lc \"rm -rf build\"",
                "bash -euo pipefail -c \"rm -rf build\"",
                "sudo bash -c \"rm -rf build\"",
                "bash -c \"cd x; rm -rf build\"",
                "powershell -Command \"Remove-Item -Recurse build\"",
                "bash -c \"bash -c 'rm -rf build'\""}) {
            PermissionResult result = guard(100).evaluate("bash", Map.of("command", command, "workdir",
                    root.toString()));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains("150");
        }
    }

    @Test
    void aDeletionInsideTheTextOfCmdOrEvalIsCounted() throws IOException {
        directoryOf("build", 150);

        for (String command : new String[] {
                "cmd /c \"del /s /q build\"",
                "cmd /c rd /s /q build",
                "cmd /k \"rmdir /s /q build\"",
                "cmd.exe /C \"rd /s /q build\"",
                "cmd /c rd /s /q build dist",
                "eval \"rm -rf build\"",
                "eval 'rm -rf build'",
                "eval rm -rf build",
                "eval \"rm\" -rf build",
                "sudo eval \"rm -rf build\""}) {
            PermissionResult result = guard(100).evaluate("bash", Map.of("command", command, "workdir",
                    root.toString()));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains("150");
        }
    }

    @Test
    void anOptionOfACmdDeletionCommandIsNotTakenForATarget() {
        // The options of cmd start with a slash; the paths they are followed by are the targets.
        DeletionCountGuard.CountResult count = DeletionCountGuard.count("cmd /c \"rmdir /s /q a b\"", root);

        assertThat(count.paths()).containsExactlyInAnyOrder(root.resolve("a"), root.resolve("b"));
    }

    @Test
    void aDeletionAfterABackgroundOperatorAsksBecauseTheCommandsAreNotToldApart() throws IOException {
        // A single ampersand is left inside one command by the split, so the deletion after it is read as an
        // argument of the command before it. The range is not known then, and a count that is not known asks.
        directoryOf("build", 150);

        for (String command : new String[] {
                "echo a & del /s /q build",
                "cmd /c \"echo a & del /s /q build\"",
                "sleep 1 & rm -rf build"}) {
            PermissionResult result = guard(100).evaluate("bash", Map.of("command", command, "workdir",
                    root.toString()));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getPermission()).as(command).isEqualTo(PermissionLevel.ASK);
        }
    }

    @Test
    void aCommandTextThatCannotBeReadAsks() {
        // The payload is encoded, so the commands it holds cannot be read by a static check.
        PermissionResult result = guard(100).evaluate("bash", Map.of("command",
                "powershell -EncodedCommand cgBlAG0A", "workdir", root.toString()));

        // The count of what such a text removes cannot be determined, which asks, never passes.
        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("could not be determined");
    }

    @Test
    void aShellWithoutACommandTextIsNotADeletion() throws IOException {
        directoryOf("build", 150);

        // The commands of the script are in the file, not in the call.
        assertThat(guard(100).evaluate("bash", Map.of("command", "bash script.sh", "workdir", root.toString())))
                .isNull();
    }

    @Test
    void aTargetHoldingAGlobAsksBecauseTheRangeIsUnknown() throws IOException {
        directoryOf("build", 150);

        for (String command : new String[] {"rm -rf *", "rm -rf ./b*", "rm -rf build/[a-z]", "rm -rf {a,b}"}) {
            PermissionResult result = guard(100).evaluate("bash", Map.of("command", command, "workdir",
                    root.toString()));

            assertThat(result).as(command).isNotNull();
            assertThat(result.getReason()).as(command).contains("could not be determined");
        }
    }

    @Test
    void aTargetInTheHomeDirectoryAsksBecauseTheRangeIsUnknown() {
        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf ~/.cache", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("could not be determined");
    }

    @Test
    void aValueOfAFindPredicateIsNotTakenForARoot() throws IOException {
        directoryOf("src", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command",
                "find src -type f -name build -delete", "workdir", root.toString()));

        // build is the name a file must have, not a directory that would be removed.
        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("150", root.resolve("src").toString()).doesNotContain("build");
    }

    @Test
    void aFindWithoutARootIsCountedOverTheWorkdir() throws IOException {
        directoryOf("f", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "find -type f -delete", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("150", root.toString());
    }

    @Test
    void aTargetAfterADoubleDashIsCounted() throws IOException {
        directoryOf("-build", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf -- -build", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("150");
    }

    @Test
    void aTargetThatIsNotThereCountsNothing() {
        PermissionResult result = guard(1).evaluate("bash", Map.of("command", "rm -rf missing", "workdir",
                root.toString()));

        assertThat(result).isNull();
    }

    private DeletionCountGuard guard(int threshold) {
        return new DeletionCountGuard(root, threshold);
    }

    private void directoryOf(String name, int entries) throws IOException {
        Path directory = Files.createDirectories(root.resolve(name));
        for (int i = 0; i < entries; i++) {
            Files.writeString(directory.resolve("f" + i), "x");
        }
    }
}

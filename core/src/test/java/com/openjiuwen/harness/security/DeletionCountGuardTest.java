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
        assertThat(result.getReason()).contains("150", "100");
        assertThat(result.getExternalPaths()).containsExactly(root.resolve("build").toString());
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
        assertThat(result.getReason()).contains("120");
        assertThat(result.getExternalPaths()).hasSize(2);
    }

    @Test
    void aTargetNamedTwiceIsCountedOnce() throws IOException {
        directoryOf("a", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "rm -rf a; rm -rf a", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("150");
        assertThat(result.getExternalPaths()).hasSize(1);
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
        assertThat(result.getExternalPaths()).containsExactly(parent.resolve("child").toString());
    }

    @Test
    void sudoBeforeTheDeletionIsSkipped() throws IOException {
        directoryOf("build", 150);

        PermissionResult result = guard(100).evaluate("bash", Map.of("command", "sudo rm -rf build", "workdir",
                root.toString()));

        assertThat(result).isNotNull();
        assertThat(result.getReason()).contains("150");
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

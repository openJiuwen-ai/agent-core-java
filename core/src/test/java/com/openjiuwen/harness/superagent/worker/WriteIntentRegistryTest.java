/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class WriteIntentRegistryTest {

    @Test
    void differentPathsDoNotConflict() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        registry.register(intent("w1", "task-1", List.of("src/a/A.java")));

        Optional<WriteIntentRegistry.Conflict> conflict = registry.check(
                intent("w2", "task-2", List.of("src/b/B.java")));

        assertThat(conflict).isEmpty();
    }

    @Test
    void identicalPathConflictsWithExistingIntent() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        WriteIntentRegistry.Intent existing = intent("w1", "task-1", List.of("src/a/A.java"));
        registry.register(existing);

        WriteIntentRegistry.Conflict conflict = registry.check(
                intent("w2", "task-2", List.of("src/a/A.java"))).orElseThrow();

        assertThat(conflict.path()).isEqualTo("src/a/A.java");
        assertThat(conflict.existing()).isEqualTo(existing);
    }

    @Test
    void parentDirectoryOverlapConflictsInBothDirections() {
        WriteIntentRegistry parentFirst = new WriteIntentRegistry();
        parentFirst.register(intent("w1", "task-1", List.of("src/module")));

        assertThat(parentFirst.check(intent("w2", "task-2", List.of("src/module/File.java"))))
                .isPresent();

        WriteIntentRegistry childFirst = new WriteIntentRegistry();
        childFirst.register(intent("w1", "task-1", List.of("src/module/File.java")));

        assertThat(childFirst.check(intent("w2", "task-2", List.of("src/module"))))
                .isPresent();
    }

    @Test
    void normalizedPathsConflict() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        registry.register(intent("w1", "task-1", List.of("src/./nested/../a/A.java")));

        assertThat(registry.check(intent("w2", "task-2", List.of("src/a/A.java")))).isPresent();

        WriteIntentRegistry windowsSeparators = new WriteIntentRegistry();
        windowsSeparators.register(intent("w1", "task-1", List.of("src\\a\\A.java")));

        assertThat(windowsSeparators.check(intent("w2", "task-2", List.of("src/a/A.java"))))
                .isPresent();
    }

    @Test
    void sameWorkerDoesNotConflictWithItself() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        WriteIntentRegistry.Intent intent = intent("w1", "task-1", List.of("src/a/A.java"));
        registry.register(intent);

        assertThat(registry.check(intent)).isEmpty();
        assertThat(registry.check(intent("w1", "task-2", List.of("src/a/A.java")))).isEmpty();
    }

    @Test
    void releaseRemovesIntent() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        registry.register(intent("w1", "task-1", List.of("src/a/A.java")));

        registry.release("w1");

        assertThat(registry.active()).isEmpty();
        assertThat(registry.check(intent("w2", "task-2", List.of("src/a/A.java")))).isEmpty();
    }

    @Test
    void registerReplacesPreviousIntentOfSameWorker() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        registry.register(intent("w1", "task-1", List.of("src/a/A.java")));
        registry.register(intent("w1", "task-1", List.of("src/b/B.java")));

        assertThat(registry.active()).hasSize(1);
        assertThat(registry.active().get(0).paths()).containsExactly("src/b/B.java");
        assertThat(registry.check(intent("w2", "task-2", List.of("src/a/A.java")))).isEmpty();
        assertThat(registry.check(intent("w2", "task-2", List.of("src/b/B.java")))).isPresent();
    }

    @Test
    void blankAndEmptyPathsNeverConflict() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        registry.register(intent("w1", "task-1", List.of("", "   ")));

        assertThat(registry.check(intent("w2", "task-2", List.of("src/a/A.java")))).isEmpty();
        assertThat(registry.check(intent("w2", "task-2", List.of("")))).isEmpty();

        WriteIntentRegistry emptyIntent = new WriteIntentRegistry();
        emptyIntent.register(intent("w1", "task-1", List.of()));
        assertThat(emptyIntent.check(intent("w2", "task-2", List.of("src/a/A.java")))).isEmpty();
    }

    @Test
    void releaseUnknownWorkerIsSafe() {
        WriteIntentRegistry registry = new WriteIntentRegistry();
        registry.register(intent("w1", "task-1", List.of("src/a/A.java")));

        assertThatCode(() -> registry.release("missing")).doesNotThrowAnyException();
        assertThatCode(() -> registry.release(null)).doesNotThrowAnyException();
        assertThat(registry.active()).hasSize(1);
    }

    @Test
    void intentCopiesPathListDefensively() {
        List<String> paths = new ArrayList<>(List.of("src/a/A.java"));
        WriteIntentRegistry.Intent intent = new WriteIntentRegistry.Intent("w1", "task-1", paths);

        paths.add("src/b/B.java");

        assertThat(intent.paths()).containsExactly("src/a/A.java");
        assertThat(new WriteIntentRegistry.Intent("w1", "task-1", null).paths()).isEmpty();
    }

    private static WriteIntentRegistry.Intent intent(String workerId, String taskId, List<String> paths) {
        return new WriteIntentRegistry.Intent(workerId, taskId, paths);
    }
}

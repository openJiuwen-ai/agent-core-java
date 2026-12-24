/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.Cwd;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.core.sysop.protocal.BaseFsProtocal;
import com.openjiuwen.core.sysop.result.ReadFileResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Skill documents are read once per file revision instead of once per agent, and the cache never
 * changes what a registration observes.
 *
 * @since 0.1.19
 */
class SkillDocumentCacheTest {
    private static final String SYS_OPERATION_ID = "skill-document-cache-test";

    private static final int CONCURRENT_MANAGERS = 8;

    @TempDir
    private Path tempDir;

    private CountingLocalFsOperation fs;

    @BeforeEach
    void setUp() {
        SkillDocumentCache.clearForTesting();
        System.clearProperty(SkillDocumentCache.MAX_ENTRIES_PROPERTY);
        Cwd.initCwd(tempDir.toString(), tempDir.toString(), tempDir.toString(), null);
        fs = new CountingLocalFsOperation();
    }

    @AfterEach
    void tearDown() {
        Cwd.clear();
        SkillDocumentCache.clearForTesting();
        System.clearProperty(SkillDocumentCache.MAX_ENTRIES_PROPERTY);
    }

    @Test
    void register_twoFreshManagers_readsEachDocumentOnce() throws IOException {
        writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        SkillManager first = newManager();
        first.register(List.of(tempDir), true);
        int readsAfterFirst = fs.readCount();
        assertThat(readsAfterFirst).isEqualTo(1);

        SkillManager second = newManager();
        second.register(List.of(tempDir), true);

        assertThat(fs.readCount()).isEqualTo(readsAfterFirst);
        assertThat(second.get("alpha").getDescription()).isEqualTo("Alpha skill");
        assertThat(SkillDocumentCache.sizeForTesting()).isEqualTo(1);
    }

    @Test
    void register_afterMtimeChange_rereadsDocument() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha one");
        newManager().register(List.of(tempDir), true);
        int readsAfterFirst = fs.readCount();

        Files.writeString(skillMd, skillMarkdown("Alpha two"));
        forceMtimeChange(skillMd);
        SkillManager second = newManager();
        second.register(List.of(tempDir), true);

        assertThat(fs.readCount()).isEqualTo(readsAfterFirst + 1);
        assertThat(second.get("alpha").getDescription()).isEqualTo("Alpha two");
    }

    @Test
    void register_afterInodeReplacementWithPreservedStamp_rereadsDocument() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha one");
        Assumptions.assumeTrue(Files.readAttributes(skillMd, BasicFileAttributes.class).fileKey() != null,
                "file keys are unavailable on this platform");
        newManager().register(List.of(tempDir), true);
        int readsAfterFirst = fs.readCount();

        Path replacement = tempDir.resolve("replacement.tmp");
        Files.writeString(replacement, skillMarkdown("Alpha two"));
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(skillMd));
        try {
            Files.move(replacement, skillMd, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException error) {
            Assumptions.assumeTrue(false, "atomic move is unavailable on this platform");
        }

        SkillManager second = newManager();
        second.register(List.of(tempDir), true);

        assertThat(fs.readCount()).isEqualTo(readsAfterFirst + 1);
        assertThat(second.get("alpha").getDescription()).isEqualTo("Alpha two");
    }

    @Test
    void register_metadataNameMissingOnCacheHit_throwsWithDescriptionReset() throws IOException {
        writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        newManager().register(List.of(tempDir), true, false);

        SkillManager second = newManager();
        assertThatThrownBy(() -> second.register(List.of(tempDir), true, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid string name field");
        assertThat(second.getDescription()).isEmpty();
    }

    @Test
    void register_documentWithoutDescription_isNotCachedAndThrowsEveryTime() throws IOException {
        Path skillDir = tempDir.resolve("alpha");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: alpha\n---\n# Alpha");

        assertThatThrownBy(() -> newManager().register(List.of(tempDir), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("description field");
        assertThatThrownBy(() -> newManager().register(List.of(tempDir), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("description field");

        assertThat(fs.readCount()).isEqualTo(2);
        assertThat(SkillDocumentCache.sizeForTesting()).isZero();
    }

    @Test
    void register_cachedDocument_stillSetsDescriptionField() throws IOException {
        writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        newManager().register(List.of(tempDir), true);

        SkillManager second = newManager();
        second.register(List.of(tempDir), true);

        assertThat(second.getDescription()).isEqualTo("Alpha skill");
    }

    @Test
    void register_cacheDisabledByProperty_readsEveryTime() throws IOException {
        System.setProperty(SkillDocumentCache.MAX_ENTRIES_PROPERTY, "0");
        writeSkill(tempDir.resolve("alpha"), "Alpha skill");

        newManager().register(List.of(tempDir), true);
        newManager().register(List.of(tempDir), true);

        assertThat(fs.readCount()).isEqualTo(2);
        assertThat(SkillDocumentCache.sizeForTesting()).isZero();
    }

    @Test
    void register_cacheFull_degradesWithoutFailing() throws IOException {
        System.setProperty(SkillDocumentCache.MAX_ENTRIES_PROPERTY, "1");
        writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        writeSkill(tempDir.resolve("beta"), "Beta skill");

        SkillManager manager = newManager();
        manager.register(List.of(tempDir), true);

        assertThat(manager.getNames()).containsExactlyInAnyOrder("alpha", "beta");
        assertThat(SkillDocumentCache.sizeForTesting()).isEqualTo(1);
    }

    @Test
    void register_concurrentFreshManagers_allSeeSameDescription() throws Exception {
        writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        ThreadPoolExecutor executor = new ThreadPoolExecutor(CONCURRENT_MANAGERS, CONCURRENT_MANAGERS, 0L,
                TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int index = 0; index < CONCURRENT_MANAGERS; index++) {
                futures.add(executor.submit(() -> {
                    SkillManager manager = newManager();
                    manager.register(List.of(tempDir), true);
                    return manager.get("alpha").getDescription();
                }));
            }
            for (Future<String> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS)).isEqualTo("Alpha skill");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cacheKeyFor_localAbsolutePath_returnsRealPath() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha skill");

        SkillDocumentCache.CacheKey key = SkillDocumentCache.cacheKeyFor(fs, skillMd).orElseThrow();

        assertThat(key.realPath()).isEqualTo(skillMd.toRealPath().toString());
    }

    @Test
    void cacheKeyFor_restrictedChannel_differsFromUnrestrictedKey() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha skill");

        SkillDocumentCache.CacheKey unrestricted = SkillDocumentCache.cacheKeyFor(fs, skillMd).orElseThrow();
        SkillDocumentCache.CacheKey restricted = SkillDocumentCache.cacheKeyFor(restrictedFs(), skillMd)
                .orElseThrow();

        assertThat(restricted.asMapKey()).isNotEqualTo(unrestricted.asMapKey());
    }

    @Test
    void register_restrictedChannelAfterUnrestrictedCache_isStillDenied() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        newManager().register(skillMd, false);
        assertThat(SkillDocumentCache.sizeForTesting()).isEqualTo(1);

        SkillManager restricted = new SkillManager(SYS_OPERATION_ID, ignored -> restrictedFs());

        assertThatThrownBy(() -> restricted.register(skillMd, false)).isInstanceOf(IOException.class);
        assertThat(restricted.getNames()).isEmpty();
    }

    @Test
    void register_tenantRootChanged_cacheIsNotShared() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        newManager().register(skillMd, false);
        int readsAfterFirst = fs.readCount();

        // The tenant root still contains the document, so the read is allowed; only the boundary
        // context differs, and that alone must prevent a cache hit.
        Cwd.setTenantRoot(tempDir.toString());
        try {
            newManager().register(skillMd, false);
        } finally {
            Cwd.clear();
            Cwd.initCwd(tempDir.toString(), tempDir.toString(), tempDir.toString(), null);
        }

        assertThat(fs.readCount()).isEqualTo(readsAfterFirst + 1);
    }

    @Test
    void cacheKeyFor_relativePath_isNotCacheable() throws IOException {
        Path workingDir = Path.of("").toAbsolutePath();
        Path scratch = Files.createTempDirectory(workingDir, "skill-cache-relative-");
        try {
            Path skillMd = writeSkill(scratch.resolve("alpha"), "Alpha skill");
            Path relative = workingDir.relativize(skillMd);

            assertThat(relative.isAbsolute()).isFalse();
            assertThat(SkillDocumentCache.cacheKeyFor(fs, relative)).isEmpty();
        } finally {
            deleteRecursively(scratch);
        }
    }

    @Test
    void cacheKeyFor_nonLocalFileSystemChannel_isNotCacheable() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        BaseFsOperation nonLocal = mock(BaseFsOperation.class);

        assertThat(SkillDocumentCache.cacheKeyFor(nonLocal, skillMd)).isEmpty();
    }

    @Test
    void cacheKeyFor_missingFile_isNotCacheable() {
        assertThat(SkillDocumentCache.cacheKeyFor(fs, tempDir.resolve("absent").resolve("SKILL.md"))).isEmpty();
    }

    @Test
    void lookup_afterFileDeleted_returnsEmptyAndEvictsEntry() throws IOException {
        Path skillMd = writeSkill(tempDir.resolve("alpha"), "Alpha skill");
        newManager().register(List.of(tempDir), true);
        SkillDocumentCache.CacheKey key = SkillDocumentCache.cacheKeyFor(fs, skillMd).orElseThrow();
        assertThat(SkillDocumentCache.sizeForTesting()).isEqualTo(1);

        Files.delete(skillMd);

        assertThat(SkillDocumentCache.lookup(key)).isEmpty();
        assertThat(SkillDocumentCache.sizeForTesting()).isZero();
    }

    private SkillManager newManager() {
        return new SkillManager(SYS_OPERATION_ID, ignored -> fs);
    }

    private LocalFsOperation restrictedFs() {
        LocalWorkConfig config = LocalWorkConfig.builder()
                .restrictToSandbox(true)
                .sandboxRoot(List.of(tempDir.resolve("sandbox-root").toString()))
                .build();
        return new LocalFsOperation("fs", OperationMode.LOCAL, "restricted local fs operation", config);
    }

    private static Path writeSkill(Path skillDir, String description) throws IOException {
        Files.createDirectories(skillDir);
        Path skillMd = skillDir.resolve("SKILL.md");
        Files.writeString(skillMd, skillMarkdown(description));
        return skillMd;
    }

    private static String skillMarkdown(String description) {
        return "---\ndescription: " + description + "\n---\n";
    }

    private static void forceMtimeChange(Path file) throws IOException {
        try {
            Thread.sleep(100);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        file.toFile().setLastModified(file.toFile().lastModified() + 2000);
    }

    private static void deleteRecursively(Path root) throws IOException {
        try (var entries = Files.walk(root)) {
            for (Path entry : entries.sorted((left, right) -> right.toString().compareTo(left.toString())).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }

    private static final class CountingLocalFsOperation extends LocalFsOperation {
        private final AtomicInteger readCount = new AtomicInteger();

        private CountingLocalFsOperation() {
            super("fs", OperationMode.LOCAL, "counting local fs operation", null);
        }

        @Override
        public CompletableFuture<ReadFileResult> readFile(String path, FileMode mode, Integer head, Integer tail,
                BaseFsProtocal.LineRange lineRange, String encoding, int chunkSize,
                Map<String, Object> options) {
            readCount.incrementAndGet();
            return super.readFile(path, mode, head, tail, lineRange, encoding, chunkSize, options);
        }

        private int readCount() {
            return readCount.get();
        }
    }
}

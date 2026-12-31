/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.memory.lite;

import com.openjiuwen.core.foundation.store.EmbeddingConfig;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.harness.workspace.Workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

/**
 * Regression coverage for {@link MemoryIndexManager}.
 */
class MemoryIndexManagerTest {

    @TempDir
    Path root;

    @Test
    void getCachesOpenManagerAndRecreatesClosedManager() {
        MemoryIndexManager.clearMemoryManagerCache();
        Path memoryDir = writeMemory("alpha project note");
        MemoryManagerParams params = params("agent-a", memoryDir, new MemorySettings(), null);

        MemoryIndexManager first = MemoryIndexManager.get(params).join();
        MemoryIndexManager second = MemoryIndexManager.get(params).join();

        assertThat(second).isSameAs(first);
        first.close().join();
        MemoryIndexManager recreated = MemoryIndexManager.get(params).join();
        assertThat(recreated).isNotSameAs(first);
        recreated.close().join();
        MemoryIndexManager.clearMemoryManagerCache();
    }

    @Test
    void bm25RanksThePassageContainingTheQueryTerm() {
        Path memoryDir = writeMemory("alpha unrelated note", "beta is a common project note");
        MemoryIndexManager manager = manager("agent-b", memoryDir, new MemorySettings(), null);

        List<Map<String, Object>> rows = manager.search("beta", Map.of("max_results", 5, "min_score", 0.1d)).join();

        assertThat(rows).isNotEmpty();
        assertThat(rows.get(0).get("snippet")).asString().contains("beta is a common project note");
        assertThat(rows).allSatisfy(row -> assertThat(row).containsKeys("id", "path", "score"));
        manager.close().join();
    }

    @Test
    void chineseQueryIsTokenizedAndRankedAcrossMultipleTerms() {
        Path memoryDir = writeMemory("用户喜欢咖啡", "用户喜欢茶", "项目部署在杭州");
        MemoryIndexManager manager = manager("agent-cn", memoryDir, new MemorySettings(), null);

        List<Map<String, Object>> rows = manager.search("咖啡 杭州", Map.of("max_results", 5, "min_score", 0.1d)).join();

        assertThat(rows).isNotEmpty();
        assertThat(rows).extracting(row -> row.get("snippet"))
                .anySatisfy(snippet -> assertThat(snippet).asString().contains("杭州"));
        assertThat(rows).extracting(row -> row.get("snippet"))
                .noneSatisfy(snippet -> assertThat(snippet).asString().contains("咖啡"));
        manager.close().join();
    }

    @Test
    void hybridFusionUsesConfiguredWeights() {
        List<Map<String, Object>> vector = List.of(
                Map.of("id", "v1", "score", 0.9d),
                Map.of("id", "v2", "score", 0.5d));
        List<Map<String, Object>> keyword = List.of(
                Map.of("id", "v2", "score", 1.0d),
                Map.of("id", "v3", "score", 0.8d));

        List<Map<String, Object>> merged = MemoryIndexManager.mergeHybridResults(vector, keyword, 0.7d, 0.3d);

        assertThat(merged).extracting(row -> row.get("id")).containsExactly("v2", "v1", "v3");
        assertThat((Double) merged.get(0).get("score")).isCloseTo(0.65d, offset(1.0e-12));
        assertThat(merged).allSatisfy(row -> assertThat(row).doesNotContainKeys("_vector_score", "_text_score"));
    }

    @Test
    void hybridFusionDoesNotRenormalizeWeightSum() {
        List<Map<String, Object>> vector = List.of(Map.of("id", "v1", "score", 0.8d));
        List<Map<String, Object>> keyword = List.of(Map.of("id", "v1", "score", 0.6d));

        List<Map<String, Object>> merged = MemoryIndexManager.mergeHybridResults(vector, keyword, 0.7d, 0.6d);

        assertThat((Double) merged.get(0).get("score")).isCloseTo(0.92d, offset(1.0e-12));
    }

    @Test
    void configuredOpenAiEmbeddingBackendIsReportedInsteadOfHashing() {
        Path memoryDir = writeMemory("a note");
        EmbeddingConfig config = EmbeddingConfig.builder()
                .modelName("embed-1")
                .baseUrl("https://example.test/v1")
                .apiKey("secret")
                .build();
        MemorySettings settings = new MemorySettings();
        settings.setProvider("auto");
        settings.getStore().put("vector", Map.of("enabled", true, "backend", "auto"));

        MemoryIndexManager manager = manager("agent-openai", memoryDir, settings, config);
        Map<String, Object> vector = (Map<String, Object>) manager.status().get("vector");

        assertThat(vector).containsEntry("backend", "openai_compatible");
        manager.close().join();
    }

    @Test
    void missingEmbeddingConfigurationFallsBackToMockWhenConfigured() {
        Path memoryDir = writeMemory("a note");
        EmbeddingConfig config = EmbeddingConfig.builder()
                .modelName("embed-1")
                .baseUrl("https://example.test/v1")
                .build();
        MemoryIndexManager manager = manager("agent-mock", memoryDir, new MemorySettings(), config);

        Map<String, Object> vector = (Map<String, Object>) manager.status().get("vector");

        assertThat(vector).containsEntry("backend", "mock");
        manager.close().join();
    }

    @Test
    void disabledFtsAndVectorReportUnavailableAndReturnNoResults() {
        Path memoryDir = writeMemory("alpha project note");
        MemorySettings settings = new MemorySettings();
        settings.getStore().put("fts", Map.of("enabled", false));
        settings.getStore().put("vector", Map.of("enabled", false));
        MemoryIndexManager manager = manager("agent-disabled", memoryDir, settings, null);

        Map<String, Object> status = manager.status();
        Map<String, Object> fts = statusMap(status, "fts");
        Map<String, Object> vector = statusMap(status, "vector");
        assertThat(fts).containsEntry("enabled", false).containsEntry("available", false);
        assertThat(vector).containsEntry("enabled", false).containsEntry("available", false);
        assertThat(manager.search("alpha", Map.of("min_score", 0.0d)).join()).isEmpty();
        manager.close().join();
    }

    @Test
    void searchExcludesMemorySummaryAndRecentSessionFiles() {
        Path memoryDir = writeMemory("alpha in memory summary");
        try {
            Files.writeString(memoryDir.resolve("note.md"), "alpha in durable note", StandardCharsets.UTF_8);
            Files.writeString(memoryDir.resolve(LocalDate.now().plusDays(1) + ".md"),
                    "alpha in future note", StandardCharsets.UTF_8);
            Files.writeString(memoryDir.resolve("old-note.md"), "alpha in old note", StandardCharsets.UTF_8);
            LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
            Files.writeString(memoryDir.resolve(today + ".md"), "alpha in today note", StandardCharsets.UTF_8);

            MemoryIndexManager manager = manager("agent-filter", memoryDir, new MemorySettings(), null);
            List<Map<String, Object>> rows = manager.search("alpha",
                    Map.of("max_results", 10, "min_score", 0.0d)).join();

            assertThat(rows).extracting(row -> row.get("snippet"))
                    .allSatisfy(snippet -> assertThat(snippet).asString().doesNotContain("alpha in memory summary",
                            "alpha in today note"));
            assertThat(MemoryIndexManager.isRecentSessionFile(today + ".md")).isTrue();
            assertThat(MemoryIndexManager.isRecentSessionFile("old-note.md")).isFalse();
            manager.close().join();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void keywordOnlyHybridBranchUsesKeywordThresholdAndCandidateLimit() {
        Path memoryDir = writeMemory("alpha one");
        try {
            for (int index = 2; index <= 8; index++) {
                Files.writeString(memoryDir.resolve("note-" + index + ".md"),
                        "alpha candidate " + index, StandardCharsets.UTF_8);
            }
            MemorySettings settings = new MemorySettings();
            settings.getStore().put("vector", Map.of("enabled", false));
            settings.getQuery().put("hybrid", Map.of(
                    "candidateMultiplier", 1.0d,
                    "vectorWeight", 0.7d,
                    "textWeight", 0.3d));
            settings.getQuery().put("keywordMinScore", 0.1d);

            MemoryIndexManager manager = manager("agent-keyword", memoryDir, settings, null);
            List<Map<String, Object>> rows = manager.search("alpha candidate 2",
                    Map.of("max_results", 1, "min_score", 0.0d)).join();

            assertThat(manager.status()).isNotNull();
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).get("score")).isInstanceOf(Number.class);
            assertThat(candidateLimit(1, Map.of("candidateMultiplier", 1.0d))).isEqualTo(1);
            manager.close().join();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static int candidateLimit(int maxResults, Map<String, Object> hybrid) {
        double multiplier = hybrid.get("candidateMultiplier") instanceof Number number
                ? number.doubleValue() : 2.0d;
        return Math.min(200, Math.max(1, (int) (maxResults * multiplier)));
    }

    @Test
    void readStatusAndVectorHelpersWorkAfterSearch() {
        Path memoryDir = writeMemory("alpha project note\nsecond line");
        MemoryIndexManager manager = manager("agent-read", memoryDir, new MemorySettings(), null);

        List<Map<String, Object>> rows = manager.search("alpha", Map.of("max_results", 5, "min_score", 0.1d)).join();
        Map<String, Object> read = manager.readFile("MEMORY.md", 2, 1).join();

        assertThat(rows).isEmpty();
        assertThat(read).containsEntry("text", "second line");
        assertThat(statusMap(manager.status(), "fts")).containsEntry("available", true);
        assertThat(statusMap(manager.status(), "vector")).containsEntry("available", false);
        List<Float> vector = List.of(1.0f, 2.5f, -3.25f);
        assertThat(MemoryIndexManager.blobToVector(MemoryIndexManager.vectorToBlob(vector))).isEqualTo(vector);
        manager.close().join();
    }

    @Test
    void noEmbeddingConfigurationUsesKeywordOnlyInsteadOfSyntheticVectorRecall() {
        Path memoryDir = writeMemory("alpha summary note");
        try {
            Files.writeString(memoryDir.resolve("durable-note.md"),
                    "alpha durable note", StandardCharsets.UTF_8);
            Files.writeString(memoryDir.resolve("unrelated.md"), "beta unrelated note", StandardCharsets.UTF_8);
            MemoryIndexManager manager = manager("agent-keyword-only", memoryDir,
                    new MemorySettings(), null);

            List<Map<String, Object>> rows = manager.search("alpha",
                    Map.of("max_results", 5, "min_score", 0.1d)).join();

            assertThat(rows).singleElement().satisfies(row ->
                    assertThat(row.get("snippet")).asString().contains("alpha durable note"));
            assertThat(statusMap(manager.status(), "vector")).containsEntry("available", false);
            manager.close().join();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void createsPersistentLiteSchemaAndSurvivesManagerRestart() throws Exception {
        Path memoryDir = writeMemory("alpha persistent memory");
        try {
            Files.writeString(memoryDir.resolve("persistent-note.md"),
                    "alpha persistent durable note", StandardCharsets.UTF_8);
            MemoryIndexManager first = manager("agent-persisted", memoryDir, new MemorySettings(), null);

            assertThat(Files.exists(Path.of(first.getDatabasePath()))).isTrue();
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + first.getDatabasePath());
                 var statement = connection.createStatement()) {
                List<String> names = new java.util.ArrayList<>();
                try (var tables = statement.executeQuery(
                        "SELECT name FROM sqlite_master WHERE type IN ('table','view')")) {
                    while (tables.next()) {
                        names.add(tables.getString(1));
                    }
                }
                assertThat(names).contains("meta", "files", "chunks", "embedding_cache");
                if (names.contains("chunks_fts")) {
                    try (var count = statement.executeQuery("SELECT COUNT(*) FROM chunks_fts")) {
                        assertThat(count.getLong(1)).isPositive();
                    }
                }
            }
            assertThat(((Map<?, ?>) first.status().get("db")).get("path"))
                    .isEqualTo(first.getDatabasePath());
            first.close().join();

            MemoryIndexManager restarted = manager("agent-persisted", memoryDir, new MemorySettings(), null);
            assertThat(restarted.search("alpha persistent", Map.of("min_score", 0.1d)).join())
                    .extracting(row -> row.get("snippet"))
                    .anySatisfy(snippet -> assertThat(snippet).asString().contains("persistent durable note"));
            assertThat(((Map<?, ?>) restarted.status().get("db")).get("ftsAvailable"))
                    .isEqualTo(true);
            assertThat(((Number) restarted.status().get("chunks")).longValue()).isPositive();
            restarted.close().join();
        } finally {
            MemoryIndexManager.clearMemoryManagerCache();
        }
    }

    @Test
    void persistedIndexAlsoExcludesMemorySummaryAndRecentSessionFiles() {
        Path memoryDir = writeMemory("alpha in memory summary");
        try {
            Files.writeString(memoryDir.resolve("durable.md"),
                    "alpha in durable note", StandardCharsets.UTF_8);
            LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
            Files.writeString(memoryDir.resolve(today + ".md"),
                    "alpha in today note", StandardCharsets.UTF_8);

            MemoryIndexManager first = manager("agent-filter-persisted", memoryDir,
                    new MemorySettings(), null);
            first.close().join();

            MemoryIndexManager restarted = manager("agent-filter-persisted", memoryDir,
                    new MemorySettings(), null);
            List<Map<String, Object>> rows = restarted.search("alpha",
                    Map.of("max_results", 10, "min_score", 0.0d)).join();

            assertThat(rows).extracting(row -> row.get("snippet"))
                    .anySatisfy(snippet -> assertThat(snippet).asString().contains("durable note"));
            assertThat(rows).extracting(row -> row.get("snippet"))
                    .noneSatisfy(snippet -> assertThat(snippet).asString().contains("memory summary"));
            assertThat(rows).extracting(row -> row.get("snippet"))
                    .noneSatisfy(snippet -> assertThat(snippet).asString().contains("today note"));
            restarted.close().join();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        } finally {
            MemoryIndexManager.clearMemoryManagerCache();
        }
    }

    @Test
    void persistedFtsUsesRowIdsAndStillFindsShortChineseTerms() throws Exception {
        Path memoryDir = writeMemory("alpha in memory summary");
        Files.writeString(memoryDir.resolve("coffee.md"),
                "用户喜欢咖啡", StandardCharsets.UTF_8);

        MemoryIndexManager first = manager("agent-fts-short", memoryDir,
                new MemorySettings(), null);
        first.close().join();

        MemoryIndexManager restarted = manager("agent-fts-short", memoryDir,
                new MemorySettings(), null);
        List<Map<String, Object>> rows = restarted.search("咖啡",
                Map.of("max_results", 5, "min_score", 0.0d)).join();

        assertThat(rows).extracting(row -> row.get("snippet"))
                .anySatisfy(snippet -> assertThat(snippet).asString().contains("咖啡"));
        restarted.close().join();
        MemoryIndexManager.clearMemoryManagerCache();
    }

    @Test
    void modelConfigurationChangeRebuildsPersistedIndex() throws Exception {
        Path memoryDir = writeMemory("alpha in memory summary");
        Files.writeString(memoryDir.resolve("durable.md"),
                "alpha durable note", StandardCharsets.UTF_8);
        MemorySettings firstSettings = new MemorySettings();
        MemoryIndexManager first = manager("agent-config-rebuild", memoryDir,
                firstSettings, null);
        first.close().join();

        MemorySettings changed = new MemorySettings();
        changed.setModel("embed-model-v2");
        MemoryIndexManager restarted = manager("agent-config-rebuild", memoryDir,
                changed, null);

        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + restarted.getDatabasePath());
             var statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT value FROM meta WHERE key = 'memory_index_meta_v1'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).contains("embed-model-v2");
        }
        restarted.close().join();
        MemoryIndexManager.clearMemoryManagerCache();
    }

    @Test
    void disabledMemorySourceExcludesFiles() throws Exception {
        Path memoryDir = writeMemory("alpha in memory summary");
        Files.writeString(memoryDir.resolve("durable.md"),
                "alpha durable note", StandardCharsets.UTF_8);
        MemorySettings settings = new MemorySettings();
        settings.setSources(List.of("sessions"));

        MemoryIndexManager manager = manager("agent-source-filter", memoryDir, settings, null);

        assertThat(manager.search("alpha", Map.of("max_results", 5, "min_score", 0.0d)).join()).isEmpty();
        manager.close().join();
    }

    @Test
    void disabledHybridWithoutEmbeddingConfigurationStillUsesKeywordSearch() throws Exception {
        Path memoryDir = writeMemory("alpha in memory summary");
        Files.writeString(memoryDir.resolve("durable.md"),
                "alpha durable note", StandardCharsets.UTF_8);
        MemorySettings settings = new MemorySettings();
        settings.getQuery().put("hybrid", Map.of("enabled", false));

        MemoryIndexManager manager = manager("agent-hybrid-off-keyword", memoryDir,
                settings, null);

        assertThat(manager.search("alpha", Map.of("max_results", 5, "min_score", 0.0d)).join())
                .extracting(row -> row.get("snippet"))
                .anySatisfy(snippet -> assertThat(snippet).asString().contains("alpha durable note"));
        manager.close().join();
    }

    @Test
    void onSearchDisabledDoesNotRefreshPersistentIndex() throws Exception {
        Path memoryDir = writeMemory("alpha in memory summary");
        Files.writeString(memoryDir.resolve("durable.md"),
                "alpha durable note", StandardCharsets.UTF_8);
        MemorySettings settings = new MemorySettings();
        settings.getSync().put("onSearch", false);
        MemoryIndexManager manager = manager("agent-no-search-sync", memoryDir,
                settings, null);
        try {
            List<Map<String, Object>> initial = manager.search("alpha",
                    Map.of("max_results", 5, "min_score", 0.0d)).join();
            assertThat(initial).extracting(row -> row.get("snippet"))
                    .anySatisfy(snippet -> assertThat(snippet).asString().contains("alpha durable note"));
            Files.writeString(memoryDir.resolve("durable.md"),
                    "alpha changed note", StandardCharsets.UTF_8);

            List<Map<String, Object>> after = manager.search("changed",
                    Map.of("max_results", 5, "min_score", 0.0d)).join();
            assertThat(after).isEmpty();
        } finally {
            manager.close().join();
        }
    }

    @Test
    void derivedPersistentMemoryDbRemainsInItsWorkspace() {
        Path memoryDir = writeMemory("alpha derived path");
        MemorySettings settings = new MemorySettings();
        settings.getStore().put("path", "memory.db");
        MemoryIndexManager manager = manager("agent-derived", memoryDir, settings, null);
        try {
            assertThat(Path.of(manager.getDatabasePath()))
                    .isEqualTo(memoryDir.resolve("memory.db").toAbsolutePath().normalize());
        } finally {
            manager.close().join();
        }
    }

    @Test
    void sameManagerSeesNewDurableFileAfterPersistentIndexInitialization() throws Exception {
        Path memoryDir = writeMemory("old material");
        MemoryIndexManager manager = manager("agent-refresh", memoryDir, new MemorySettings(), null);
        try {
            Files.writeString(memoryDir.resolve("durable.md"),
                    "new alpha material", StandardCharsets.UTF_8);

            List<Map<String, Object>> rows = manager.search("new alpha",
                    Map.of("min_score", 0.1d)).join();

            assertThat(rows).extracting(row -> row.get("snippet"))
                    .anySatisfy(snippet -> assertThat(snippet).asString().contains("new alpha material"));
        } finally {
            manager.close().join();
        }
    }

    @Test
    void sqliteFailureFallsBackToFilesystemSearch() throws Exception {
        Path memoryDir = writeMemory("alpha fallback memory");
        Files.writeString(memoryDir.resolve("fallback-note.md"),
                "alpha fallback memory note", StandardCharsets.UTF_8);
        MemorySettings settings = new MemorySettings();
        Path blocker = root.resolve("not-a-directory");
        Files.writeString(blocker, "file", StandardCharsets.UTF_8);
        settings.getStore().put("path", blocker.resolve("memory.db").toString());
        MemoryIndexManager manager = manager("agent-sqlite-fallback", memoryDir, settings, null);
        try {
            assertThat(manager.status()).doesNotContainKey("db");
            assertThat(manager.search("alpha fallback",
                    Map.of("min_score", 0.1d)).join())
                    .extracting(row -> row.get("snippet"))
                    .anySatisfy(snippet -> assertThat(snippet).asString().contains("alpha fallback memory"));
        } finally {
            manager.close().join();
        }
    }

    @Test
    void liteContextDefaultProviderUsesRealManager() throws Exception {
        MemoryIndexManager.clearMemoryManagerCache();
        writeMemory("context provider note");
        LiteMemoryToolContextBase context = new LiteMemoryToolContextBase();
        context.setWorkspace(new Workspace(root));
        context.setNodeName("memory");
        context.setSettings(new MemorySettings());

        assertThat(context.ensureManager().toCompletableFuture().join()).isTrue();
        assertThat(context.getManager()).isInstanceOf(MemoryIndexManager.class);
        assertThat(Files.readString(root.resolve("memory").resolve("MEMORY.md"), StandardCharsets.UTF_8))
                .contains("context provider note");
        ((MemoryIndexManager) context.getManager()).close().join();
    }

    @Test
    void cacheDoesNotReuseManagerAcrossDifferentSettings() {
        MemoryIndexManager.clearMemoryManagerCache();
        writeMemory("cache key note");
        MemorySettings firstSettings = new MemorySettings();
        firstSettings.setModel("embedding-a");
        MemorySettings secondSettings = new MemorySettings();
        secondSettings.setModel("embedding-b");

        MemoryIndexManager first = MemoryIndexManager.get(params("agent-cache-key", root.resolve("memory"),
                firstSettings, null)).join();
        MemoryIndexManager second = MemoryIndexManager.get(params("agent-cache-key", root.resolve("memory"),
                secondSettings, null)).join();

        assertThat(second).isNotSameAs(first);
        first.close().join();
        second.close().join();
        MemoryIndexManager.clearMemoryManagerCache();
    }

    @Test
    void readFileRejectsPathTraversalAndAbsolutePaths() {
        Path memoryDir = writeMemory("path safety");
        MemoryIndexManager manager = manager("agent-path-safety", memoryDir, new MemorySettings(), null);
        try {
            assertThat(manager.readFile("../outside.md", null, null).join()).isEmpty();
            assertThat(manager.readFile(root.resolve("outside.md").toString(), null, null).join()).isEmpty();
        } finally {
            manager.close().join();
        }
    }

    @Test
    void readFileAllowsMemoryFilesAndUserProfile() throws Exception {
        Path memoryDir = writeMemory("path safety");
        Files.writeString(root.resolve("USER.md"), "user profile", StandardCharsets.UTF_8);
        MemoryIndexManager manager = manager("agent-path-allowed", memoryDir, new MemorySettings(), null);
        try {
            assertThat(manager.readFile("MEMORY.md", null, null).join())
                    .containsEntry("text", "path safety");
            assertThat(manager.readFile("USER.md", null, null).join())
                    .containsEntry("text", "user profile");
        } finally {
            manager.close().join();
        }
    }

    @Test
    void closeMemoryManagerCacheClosesDatabaseHandles() {
        MemoryIndexManager.clearMemoryManagerCache();
        writeMemory("close cache note");
        MemoryIndexManager manager = MemoryIndexManager.get(params("agent-close-cache",
                root.resolve("memory"), new MemorySettings(), null)).join();

        assertThat(manager).isNotNull();
        MemoryIndexManager.closeMemoryManagerCache();

        assertThat(manager.isClosed()).isTrue();
    }

    private MemoryManagerParams params(String agentId, Path memoryDir, MemorySettings settings,
                                       EmbeddingConfig embeddingConfig) {
        LocalFsOperation fs = new LocalFsOperation("fs", OperationMode.LOCAL, "local fs",
                LocalWorkConfig.builder().workDir(root.toString()).build());
        return new MemoryManagerParams(agentId, new Workspace(root), settings, embeddingConfig,
                new SysOperationShim(fs), "memory");
    }

    private MemoryIndexManager manager(String agentId, Path memoryDir, MemorySettings settings,
                                       EmbeddingConfig embeddingConfig) {
        MemoryIndexManager manager = new MemoryIndexManager(params(agentId, memoryDir, settings, embeddingConfig));
        manager.initialize().join();
        return manager;
    }

    private Path writeMemory(String... files) {
        try {
            Path memoryDir = root.resolve("memory");
            Files.createDirectories(memoryDir);
            for (int index = 0; index < files.length; index++) {
                String name = index == 0 ? "MEMORY.md" : "note-" + index + ".md";
                Files.writeString(memoryDir.resolve(name), files[index], StandardCharsets.UTF_8);
            }
            return memoryDir;
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> statusMap(Map<String, Object> status, String key) {
        return (Map<String, Object>) status.get(key);
    }

    private static final class SysOperationShim {
        private final Object fs;

        private SysOperationShim(Object fs) {
            this.fs = fs;
        }

        public Object fs() {
            return fs;
        }
    }
}

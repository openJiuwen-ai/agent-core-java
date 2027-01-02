/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.memory.lite;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.harness.workspace.Workspace;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Manages memory indexing and search.
 *
 * <p>Mirrors Python's {@code MemoryIndexManager} in
 * {@code openjiuwen/core/memory/lite/manager.py}.</p>
 */
public class MemoryIndexManager implements LiteMemoryToolContextBase.MemoryIndexManagerView {

    public static final String META_KEY = "memory_index_meta_v1";
    public static final int SNIPPET_MAX_CHARS = 700;
    public static final String VECTOR_TABLE = "chunks_vec";
    public static final String FTS_TABLE = "chunks_fts";
    public static final String EMBEDDING_CACHE_TABLE = "embedding_cache";
    public static final int SESSION_DIRTY_DEBOUNCE_MS = 5000;

    private static final ConcurrentHashMap<String, MemoryIndexManager> INDEX_CACHE = new ConcurrentHashMap<>();
    private static final ReentrantLock CACHE_LOCK = new ReentrantLock();

    private final String agentId;
    private final Workspace workspace;
    private final MemorySettings settings;
    private final String nodeName;
    private final String memoryDir;
    private final ReentrantLock stateLock = new ReentrantLock(true);
    private final Set<ChunkBackendMode> registeredBackends = ConcurrentHashMap.newKeySet();
    private LiteMemoryDatabase database;
    private volatile String fileSnapshot = "";
    private volatile Object embeddingConfig;
    private volatile Object sysOperation;
    private volatile Object llm;
    private volatile boolean isDirty = true;
    private boolean isSessionsDirty;
    private volatile boolean isClosed;

    public MemoryIndexManager(MemoryManagerParams params) {
        this.agentId = params.getAgentId() == null ? "default" : params.getAgentId();
        this.workspace = params.getWorkspace();
        this.settings = params.getSettings() == null ? new MemorySettings() : params.getSettings();
        this.nodeName = params.getNodeName() == null ? "memory" : params.getNodeName();
        Path nodePath = this.workspace == null ? null : this.workspace.getNodePath(this.nodeName);
        this.memoryDir = nodePath == null ? "" : nodePath.toString();
        this.embeddingConfig = params.getEmbeddingConfig();
        this.sysOperation = params.getSysOperation();
    }

    public static CompletableFuture<MemoryIndexManager> get(MemoryManagerParams params) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (params == null || params.getWorkspace() == null) {
                    return null;
                }
                MemorySettings settings = params.getSettings() == null ? new MemorySettings() : params.getSettings();
                String nodeName = params.getNodeName() == null ? "memory" : params.getNodeName();
                Path nodePath = params.getWorkspace().getNodePath(nodeName);
                String memoryDir = nodePath == null ? "" : nodePath.toString();
                MemoryManagerParams effectiveParams = new MemoryManagerParams(
                        params.getAgentId(),
                        params.getWorkspace(),
                        settings,
                        params.getEmbeddingConfig(),
                        params.getSysOperation(),
                        nodeName
                );
                String cacheKey = cacheKey(effectiveParams, memoryDir);
                CACHE_LOCK.lock();
                try {
                    MemoryIndexManager cached = INDEX_CACHE.get(cacheKey);
                    if (cached != null && !cached.isClosed()) {
                        return cached;
                    }
                    if (cached != null) {
                        cached.stateLock.lock();
                        try {
                            cached.closeStateLocked();
                        } finally {
                            cached.stateLock.unlock();
                        }
                    }
                    MemoryIndexManager manager = new MemoryIndexManager(effectiveParams);
                    manager.initialize().join();
                    INDEX_CACHE.put(cacheKey, manager);
                    return manager;
                } finally {
                    CACHE_LOCK.unlock();
                }
            } catch (IllegalArgumentException | IllegalStateException ex) {
                Loggers.MEMORY.error("Failed to initialize memory manager: {}", ex.getMessage(), ex);
                return null;
            }
        });
    }

    public static void clearMemoryManagerCache() {
        CACHE_LOCK.lock();
        try {
            INDEX_CACHE.clear();
        } finally {
            CACHE_LOCK.unlock();
        }
    }

    /**
     * Closes and removes all cached memory index managers.
     */
    public static void closeMemoryManagerCache() {
        CACHE_LOCK.lock();
        try {
            List<MemoryIndexManager> managers = new ArrayList<>(INDEX_CACHE.values());
            INDEX_CACHE.clear();
            for (MemoryIndexManager manager : managers) {
                manager.stateLock.lock();
                try {
                    manager.closeStateLocked();
                } finally {
                    manager.stateLock.unlock();
                }
            }
        } finally {
            CACHE_LOCK.unlock();
        }
    }

    /**
     * Closes the cached manager for one agent, workspace, and settings tuple.
     *
     * @param agentId agent identifier
     * @param workspace workspace that owns the memory node
     * @param settings effective memory settings
     */
    public static void closeManager(
            String agentId,
            Workspace workspace,
            MemorySettings settings
    ) {
        if (workspace == null) {
            return;
        }
        MemorySettings effectiveSettings = settings == null ? new MemorySettings() : settings;
        Path nodePath = workspace.getNodePath("memory");
        String memoryDir = nodePath == null ? "" : nodePath.toString();
        String key = new MemoryIndexCacheKey(
                agentId,
                "memory",
                memoryDir,
                workspace.root().toAbsolutePath().normalize().toString(),
                effectiveSettings,
                null,
                null).value();
        CACHE_LOCK.lock();
        try {
            MemoryIndexManager manager = INDEX_CACHE.remove(key);
            if (manager == null) {
                return;
            }
            manager.stateLock.lock();
            try {
                manager.closeStateLocked();
            } finally {
                manager.stateLock.unlock();
            }
        } finally {
            CACHE_LOCK.unlock();
        }
    }

    private static String settingsFingerprint(MemorySettings settings, Object embeddingConfig) {
        MemorySettings effective = settings == null ? new MemorySettings() : settings;
        return String.join("|",
                String.valueOf(effective.getProvider()),
                String.valueOf(effective.getModel()),
                String.valueOf(effective.getFallback()),
                String.valueOf(effective.getSources()),
                String.valueOf(effective.getExtraPaths()),
                String.valueOf(effective.getChunking()),
                String.valueOf(effective.getStore()),
                String.valueOf(effective.getQuery()),
                String.valueOf(effective.getSync()),
                String.valueOf(effective.getCache()),
                embeddingFingerprint(embeddingConfig));
    }

    private static String embeddingFingerprint(Object embeddingConfig) {
        if (!(embeddingConfig instanceof com.openjiuwen.core.foundation.store.EmbeddingConfig config)) {
            return embeddingConfig == null ? "none" : embeddingConfig.getClass().getName();
        }
        return String.join(":",
                String.valueOf(config.getModelName()),
                String.valueOf(config.getBaseUrl()),
                config.getApiKey() == null || config.getApiKey().isBlank() ? "none" : "configured");
    }

    private static String cacheKey(MemoryManagerParams params, String memoryDir) {
        return new MemoryIndexCacheKey(
                params.getAgentId(),
                params.getNodeName(),
                memoryDir,
                params.getWorkspace().root().toAbsolutePath().normalize().toString(),
                params.getSettings(),
                params.getEmbeddingConfig(),
                params.getSysOperation()).value();
    }

    public static CompletableFuture<MemoryIndexManager> getMemoryManager(
            String agentId,
            Workspace workspace,
            MemorySettings settings
    ) {
        return get(new MemoryManagerParams(agentId, workspace, settings, null, null, "memory"));
    }

    public CompletableFuture<Void> initialize() {
        return CompletableFuture.runAsync(() -> {
            stateLock.lock();
            try {
                MemoryLiteInternalUtils.ensureDir(memoryDir);
                registeredBackends.clear();
                if (booleanSetting(settingMap(settings.getStore(), "fts"), "enabled", true)) {
                    registeredBackends.add(ChunkBackendMode.KEYWORD);
                }
                if (booleanSetting(settingMap(settings.getStore(), "vector"), "enabled", true)) {
                    registeredBackends.add(ChunkBackendMode.VECTOR);
                }
                initializeDatabase();
                isDirty = true;
                Loggers.MEMORY.info("Memory manager initialized for agent: {}", agentId);
            } finally {
                stateLock.unlock();
            }
        });
    }

    public CompletableFuture<List<Map<String, Object>>> search(String query, Map<String, Object> options) {
        return CompletableFuture.supplyAsync(() -> {
            stateLock.lock();
            try {
                if (isClosed) {
                    return List.of();
                }
                return searchLocked(query, options);
            } finally {
                stateLock.unlock();
            }
        });
    }

    private List<Map<String, Object>> searchLocked(String query, Map<String, Object> options) {
        String cleaned = query == null ? "" : query.trim();
        if (cleaned.isEmpty()) {
            return List.of();
        }
        boolean isOnSearch = !Boolean.FALSE.equals(settings.getSync().get("onSearch"));
        if (isOnSearch) {
            refreshPersistentIndex();
        }
        List<IndexedPassage> passages = loadSearchablePassages();
        if (passages.isEmpty()) {
            return List.of();
        }
        Map<String, Object> querySettings = settings.getQuery();
        Map<String, Object> hybrid = settingMap(querySettings, "hybrid");
        int maxResults = Math.max(1, intOption(options, "max_results",
                intSetting(querySettings, "max_results", 10)));
        boolean isHybridEnabled = booleanSetting(hybrid, "enabled", true);
        int candidateLimit = candidateLimit(maxResults, hybrid);
        List<Map<String, Object>> keyword = rankKeywordCandidate(cleaned, passages, candidateLimit);
        List<Map<String, Object>> vector = rankVectorCandidate(passages, cleaned, candidateLimit);
        List<Map<String, Object>> ranked = combineRankedResults(
                keyword, vector, isHybridEnabled, hybrid);
        double minScore = doubleOption(options, "min_score",
                doubleSetting(settings.getQuery(), "min_score", 0.7d));
        double threshold = isHybridEnabled && (vector.isEmpty() || embeddingConfig == null)
                ? doubleSetting(querySettings, "keywordMinScore", 0.1d)
                : minScore;
        return filterResults(ranked, threshold, maxResults);
    }

    private List<Map<String, Object>> rankKeywordCandidate(
            String query, List<IndexedPassage> passages, int candidateLimit) {
        if (!backendAvailable(ChunkBackendMode.KEYWORD)) {
            return List.of();
        }
        return rankKeyword(query, passages).stream().limit(candidateLimit).toList();
    }

    private List<Map<String, Object>> rankVectorCandidate(
            List<IndexedPassage> passages, String query, int candidateLimit) {
        if (!backendAvailable(ChunkBackendMode.VECTOR) || embeddingConfig == null) {
            return List.of();
        }
        return rankVector(passages, embeddingFor(query)).stream().limit(candidateLimit).toList();
    }

    private List<Map<String, Object>> combineRankedResults(
            List<Map<String, Object>> keyword,
            List<Map<String, Object>> vector,
            boolean isHybridEnabled,
            Map<String, Object> hybrid) {
        if (!isHybridEnabled) {
            return embeddingConfig == null ? keyword : vector;
        }
        if (vector.isEmpty() || embeddingConfig == null) {
            return keyword;
        }
        return mergeHybridResults(
                vector,
                keyword,
                doubleSetting(hybrid, "vectorWeight", 0.7d),
                doubleSetting(hybrid, "textWeight", 0.3d));
    }

    private static List<Map<String, Object>> filterResults(
            List<Map<String, Object>> ranked, double threshold, int maxResults) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : ranked) {
            if (asDouble(row.get("score")) >= threshold) {
                rows.add(row);
            }
            if (rows.size() >= maxResults) {
                break;
            }
        }
        return rows;
    }

    private boolean isSearchableMemoryFile(String file) {
        if (file == null || file.isBlank()) {
            return true;
        }
        Path path = Path.of(file);
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        Path memorySummary = Path.of(memoryDir, "MEMORY.md").normalize();
        if (path.toAbsolutePath().normalize().equals(memorySummary.toAbsolutePath().normalize())) {
            return false;
        }
        if (isRecentSessionFile(name, LocalDate.now(ZoneId.of("Asia/Shanghai")))) {
            return false;
        }
        try {
            if (Files.isRegularFile(path) && Files.exists(memorySummary)
                    && memorySummary.toRealPath().equals(path.toRealPath())) {
                return false;
            }
        } catch (IOException ignored) {
            // A path that cannot be resolved is handled as an ordinary unreadable source.
        }
        return true;
    }

    private static int candidateLimit(int maxResults, Map<String, Object> hybrid) {
        BigDecimal multiplier = candidateMultiplier(hybrid);
        BigDecimal requested = BigDecimal.valueOf(maxResults).multiply(multiplier);
        return requested.max(BigDecimal.ONE).min(new BigDecimal("200")).intValue();
    }

    private static BigDecimal candidateMultiplier(Map<String, Object> hybrid) {
        Object configured = hybrid.get("candidateMultiplier");
        if (!(configured instanceof Number number)) {
            return new BigDecimal("2");
        }
        BigDecimal multiplier = new BigDecimal(number.toString());
        return multiplier.signum() > 0 ? multiplier : new BigDecimal("2");
    }

    public CompletableFuture<Map<String, Object>> readFile(String relPath, Integer fromLine, Integer lines) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Path fullPath = resolveReadPath(relPath);
                String content = Files.readString(fullPath, StandardCharsets.UTF_8);
                String[] allLines = content.split("\\n", -1);
                int totalLines = allLines.length;
                int start = fromLine == null ? 0 : Math.max(0, fromLine - 1);
                start = Math.min(start, totalLines);
                int end = lines == null
                        ? totalLines
                        : Math.min(totalLines, (int) Math.max((long) start, (long) start + lines));
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("path", relPath);
                result.put("text", String.join("\n", List.of(allLines).subList(start, end)));
                result.put("totalLines", totalLines);
                result.put("fromLine", fromLine == null ? 1 : fromLine);
                result.put("toLine", (fromLine == null ? 1 : fromLine) + Math.max(0, end - start) - 1);
                return result;
            } catch (IOException ex) {
                Loggers.MEMORY.warning("Memory file read failed: {}", ex.getMessage());
                return new LinkedHashMap<>();
            } catch (IllegalArgumentException ex) {
                Loggers.MEMORY.warning("Rejected memory file read: {}", ex.getMessage());
                return new LinkedHashMap<>();
            }
        });
    }

    public Map<String, Object> status() {
        stateLock.lock();
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("available", !isClosed);
            result.put("provider", settings.getProvider());
            result.put("model", settings.getModel());
            result.put("files", database != null && database.isAvailable()
                    ? database.countFiles()
                    : MemoryLiteInternalUtils.listMemoryFiles(workspace, settings.getExtraPaths(), nodeName).size());
            result.put("chunks", database != null && database.isAvailable() ? database.countChunks() : 0);
            result.put("dirty", isDirty);
            result.put("sessionsDirty", isSessionsDirty);
            Map<String, Object> vectorConfig = settingMap(settings.getStore(), "vector");
            Map<String, Object> ftsConfig = settingMap(settings.getStore(), "fts");
            boolean isFtsEnabled = booleanSetting(ftsConfig, "enabled", true);
            boolean isVectorEnabled = booleanSetting(vectorConfig, "enabled", true);
            result.put("fts", Map.of(
                    "enabled", isFtsEnabled,
                    "available", !isClosed && isFtsEnabled && registeredBackends.contains(ChunkBackendMode.KEYWORD),
                    "backend", database != null && database.isFtsAvailable()
                            ? "sqlite-fts5-trigram"
                            : "in-memory-bm25"
            ));
            result.put("vector", Map.of(
                    "enabled", isVectorEnabled,
                    "available", backendAvailable(ChunkBackendMode.VECTOR),
                    "backend", vectorBackendName(vectorConfig)
            ));
            result.put("cache", Map.of(
                    "enabled", settings.getCache().getOrDefault("enabled", true),
                    "entries", database != null && database.isAvailable() ? database.countEmbeddingCache() : 0));
            if (database != null && database.isAvailable()) {
                result.put("db", Map.of(
                        "path", database.getDbPath().toString(),
                        "ftsAvailable", database.isFtsAvailable(),
                        "vectorAvailable", database.isVectorAvailable()));
            }
            return result;
        } finally {
            stateLock.unlock();
        }
    }

    public CompletableFuture<Void> close() {
        return CompletableFuture.runAsync(this::closeSynchronously);
    }

    private void closeSynchronously() {
        CACHE_LOCK.lock();
        try {
            stateLock.lock();
            try {
                closeStateLocked();
            } finally {
                stateLock.unlock();
            }
        } finally {
            CACHE_LOCK.unlock();
        }
    }

    private void closeStateLocked() {
        if (isClosed) {
            return;
        }
        isClosed = true;
        registeredBackends.clear();
        if (database != null) {
            database.close();
            database = null;
        }
        setEmbeddingConfig(null);
        INDEX_CACHE.entrySet().removeIf(entry -> entry.getValue() == this);
        Loggers.MEMORY.info("Memory manager closed");
    }

    private record MemoryIndexCacheKey(
            String agentId,
            String nodeName,
            String memoryDir,
            String workspaceRoot,
            MemorySettings settings,
            Object embeddingConfig,
            Object sysOperation
    ) {
        private String value() {
            String safeAgent = agentId == null ? "default" : agentId;
            String safeNode = nodeName == null ? "memory" : nodeName;
            String base = String.join("|",
                    safeAgent,
                    safeNode,
                    memoryDir == null ? "" : memoryDir,
                    workspaceRoot == null ? "" : workspaceRoot,
                    settingsFingerprint(settings, embeddingConfig));
            return base + "|" + (sysOperation == null
                    ? "no-sysop" : String.valueOf(System.identityHashCode(sysOperation)));
        }
    }

    @Override
    public boolean isClosed() {
        return isClosed;
    }

    public String getAgentId() {
        return agentId;
    }

    public String getMemoryDir() {
        return memoryDir;
    }

    /**
     * Returns the effective SQLite database path.
     *
     * @return database path
     */
    public String getDatabasePath() {
        stateLock.lock();
        try {
            return database == null ? resolveDatabasePath().toString() : database.getDbPath().toString();
        } finally {
            stateLock.unlock();
        }
    }

    public MemorySettings getSettings() {
        return settings;
    }

    public Object getEmbeddingConfig() {
        return embeddingConfig;
    }

    public void setEmbeddingConfig(Object embeddingConfig) {
        stateLock.lock();
        try {
            this.embeddingConfig = embeddingConfig;
        } finally {
            stateLock.unlock();
        }
    }

    public Object getSysOperation() {
        return sysOperation;
    }

    public void setSysOperation(Object sysOperation) {
        stateLock.lock();
        try {
            this.sysOperation = sysOperation;
        } finally {
            stateLock.unlock();
        }
    }

    public Object getLlm() {
        return llm;
    }

    public void setLlm(Object llm) {
        stateLock.lock();
        try {
            this.llm = llm;
        } finally {
            stateLock.unlock();
        }
    }

    public static byte[] vectorToBlob(List<Float> embedding) {
        ByteBuffer buffer = ByteBuffer.allocate(embedding.size() * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (Float value : embedding) {
            buffer.putFloat(value == null ? 0.0f : value);
        }
        return buffer.array();
    }

    public static List<Float> blobToVector(byte[] blob) {
        ByteBuffer buffer = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        List<Float> values = new ArrayList<>();
        while (buffer.remaining() >= Float.BYTES) {
            values.add(buffer.getFloat());
        }
        return values;
    }

    public static boolean isRecentSessionFile(String filename) {
        return isRecentSessionFile(filename, LocalDate.now(ZoneId.of("Asia/Shanghai")));
    }

    static boolean isRecentSessionFile(String filename, LocalDate today) {
        if (filename == null || !filename.matches("^\\d{4}-\\d{2}-\\d{2}\\.md$")) {
            return false;
        }
        try {
            LocalDate fileDate = LocalDate.parse(filename.substring(0, 10));
            return fileDate.equals(today) || fileDate.equals(today.minusDays(1));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static List<Map<String, Object>> mergeHybridResults(
            List<Map<String, Object>> vectorResults,
            List<Map<String, Object>> keywordResults,
            double vectorWeight,
            double textWeight
    ) {
        Map<Object, Map<String, Object>> byId = new LinkedHashMap<>();
        addVectorScores(byId, vectorResults);
        addKeywordScores(byId, keywordResults);
        List<Map<String, Object>> merged = combineScores(byId, vectorWeight, textWeight);
        sortByScore(merged);
        return merged;
    }

    private static void addVectorScores(
            Map<Object, Map<String, Object>> byId, List<Map<String, Object>> vectorResults) {
        for (Map<String, Object> row : safeRows(vectorResults)) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("_vector_score", copy.get("score"));
            copy.put("_text_score", 0.0d);
            byId.put(copy.get("id"), copy);
        }
    }

    private static void addKeywordScores(
            Map<Object, Map<String, Object>> byId, List<Map<String, Object>> keywordResults) {
        for (Map<String, Object> row : safeRows(keywordResults)) {
            Map<String, Object> copy = byId.computeIfAbsent(row.get("id"), ignored -> new LinkedHashMap<>(row));
            copy.putIfAbsent("_vector_score", 0.0d);
            copy.put("_text_score", row.get("score"));
        }
    }

    private static List<Map<String, Object>> safeRows(List<Map<String, Object>> rows) {
        return rows == null ? List.of() : rows;
    }

    private static List<Map<String, Object>> combineScores(
            Map<Object, Map<String, Object>> byId, double vectorWeight, double textWeight) {
        List<Map<String, Object>> merged = new ArrayList<>();
        for (Map<String, Object> row : byId.values()) {
            double vectorScore = asDouble(row.remove("_vector_score"));
            double textScore = asDouble(row.remove("_text_score"));
            BigDecimal score = weightedFusionScore(
                    BigDecimal.valueOf(vectorScore),
                    BigDecimal.valueOf(textScore),
                    BigDecimal.valueOf(vectorWeight),
                    BigDecimal.valueOf(textWeight));
            row.put("score", score.doubleValue());
            merged.add(row);
        }
        return merged;
    }

    private static void sortByScore(List<Map<String, Object>> rows) {
        rows.sort((left, right) -> Double.compare(asDouble(right.get("score")), asDouble(left.get("score"))));
    }

    private List<Map<String, Object>> rankKeyword(String query, List<IndexedPassage> passages) {
        if (database != null && database.isAvailable() && database.isFtsAvailable()) {
            Map<Long, IndexedPassage> byRowId = new LinkedHashMap<>();
            Map<String, IndexedPassage> byId = new LinkedHashMap<>();
            for (IndexedPassage passage : passages) {
                byRowId.put(passage.rowId(), passage);
                byId.put(passage.id(), passage);
            }
            List<Map<String, Object>> ftsRanked = new ArrayList<>();
            Map<String, Double> ftsScores = new LinkedHashMap<>();
            for (LiteMemoryDatabase.FtsHit hit : database.searchFts(query, passages.size())) {
                IndexedPassage passage = byRowId.get(hit.rowId());
                if (passage != null) {
                    double score = bm25RankToScore(hit.rank());
                    ftsScores.merge(passage.id(), score, Math::max);
                }
            }
            for (Map.Entry<String, Double> entry : ftsScores.entrySet()) {
                IndexedPassage passage = byId.get(entry.getKey());
                if (passage != null) {
                    ftsRanked.add(row(passage, entry.getValue()));
                }
            }
            if (!ftsRanked.isEmpty()) {
                ftsRanked.sort((left, right) ->
                        Double.compare(asDouble(right.get("score")), asDouble(left.get("score"))));
            }
            Set<String> seen = new LinkedHashSet<>();
            List<Map<String, Object>> combined = new ArrayList<>();
            for (Map<String, Object> row : ftsRanked) {
                if (seen.add(String.valueOf(row.get("id")))) {
                    combined.add(row);
                }
            }
            for (Long rowId : database.searchShortTokenRowIds(query, passages.size())) {
                IndexedPassage passage = byRowId.get(rowId);
                if (passage != null && seen.add(passage.id())) {
                    combined.add(row(passage, 0.5d));
                }
            }
            if (combined.isEmpty()) {
                return rankKeywordInMemory(query, passages);
            }
            combined.sort((left, right) ->
                    Double.compare(asDouble(right.get("score")), asDouble(left.get("score"))));
            return combined;
        }
        return rankKeywordInMemory(query, passages);
    }

    private List<Map<String, Object>> rankKeywordInMemory(String query, List<IndexedPassage> passages) {
        Map<String, Integer> documentFrequency = new HashMap<>();
        List<List<String>> passageTerms = new ArrayList<>(passages.size());
        for (IndexedPassage passage : passages) {
            List<String> terms = terms(passage.text());
            passageTerms.add(terms);
            Set<String> uniqueTerms = new LinkedHashSet<>(terms);
            for (String term : uniqueTerms) {
                documentFrequency.merge(term, 1, Integer::sum);
            }
        }
        int totalLength = passageTerms.stream().mapToInt(List::size).sum();
        BigDecimal averageLength = passageTerms.isEmpty()
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(totalLength).divide(
                        BigDecimal.valueOf(passageTerms.size()), java.math.MathContext.DECIMAL128);
        List<String> queryTerms = terms(query);
        List<Map<String, Object>> ranked = new ArrayList<>();
        for (int index = 0; index < passages.size(); index++) {
            BigDecimal bm25 = bm25Score(
                    queryTerms,
                    passageTerms.get(index),
                    passages.size(),
                    averageLength,
                    documentFrequency
            );
            BigDecimal score = normalizedBm25(bm25);
            if (score.signum() <= 0) {
                continue;
            }
            IndexedPassage passage = passages.get(index);
            ranked.add(row(passage, score.doubleValue()));
        }
        ranked.sort((left, right) -> Double.compare(asDouble(right.get("score")), asDouble(left.get("score"))));
        return ranked;
    }

    private static double bm25RankToScore(double rank) {
        // SQLite FTS5 exposes BM25 as a negative rank where more negative is
        // better. The logistic transform is monotonic and keeps [0, 1] bounds.
        return 1.0d / (1.0d + Math.exp(rank));
    }

    private List<Map<String, Object>> rankVector(
            List<IndexedPassage> passages,
            List<Float> queryEmbedding
    ) {
        List<Map<String, Object>> vectorRanked = new ArrayList<>();
        for (IndexedPassage passage : passages) {
            List<Float> passageEmbedding = passage.embedding() == null
                    ? embeddingFor(passage.text())
                    : blobToVector(passage.embedding());
        double similarity = Math.max(0.0d, MemoryLiteInternalUtils.cosineSimilarity(
                queryEmbedding, passageEmbedding));
            if (similarity > 0.0d) {
                vectorRanked.add(row(passage, similarity));
            }
        }
        vectorRanked.sort((left, right) ->
                Double.compare(asDouble(right.get("score")), asDouble(left.get("score"))));
        return vectorRanked;
    }

    private List<Float> embeddingFor(String text) {
        if (embeddingConfig == null) {
            throw new IllegalStateException("Embedding provider is not configured");
        }
        if (!(embeddingConfig instanceof com.openjiuwen.core.foundation.store.EmbeddingConfig config)) {
            throw new IllegalArgumentException("Embedding config has an unsupported type");
        }
        EmbeddingProvider provider = EmbeddingProviders
                .createEmbeddingProvider(
                        settings.getProvider(),
                        settings.getModel(),
                        settings.getFallback(),
                        config
                )
                .join();
        return provider == null ? hashingEmbedding(text) : provider.embedQuery(text).join();
    }

    private static List<Float> hashingEmbedding(String text) {
        List<Float> embedding = new ArrayList<>(64);
        for (int dimension = 0; dimension < 64; dimension++) {
            embedding.add(0.0f);
        }
        String normalized = text == null ? "" : text.toLowerCase(java.util.Locale.ROOT);
        for (String part : normalized.split("[^\\p{L}\\p{N}]+")) {
            if (part.isBlank()) {
                continue;
            }
            int index = Math.floorMod(part.hashCode(), 64);
            float current = embedding.get(index);
            BigDecimal next = BigDecimal.valueOf(current).add(BigDecimal.ONE);
            embedding.set(index, next.floatValue());
        }
        return embedding;
    }

    private static BigDecimal bm25Score(
            List<String> queryTerms,
            List<String> documentTerms,
            int documentCount,
            BigDecimal averageLength,
            Map<String, Integer> documentFrequency
    ) {
        if (queryTerms.isEmpty() || documentTerms.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal k1 = new BigDecimal("1.2");
        BigDecimal b = new BigDecimal("0.75");
        BigDecimal one = BigDecimal.ONE;
        BigDecimal score = BigDecimal.ZERO;
        Map<String, Integer> termFrequency = new HashMap<>();
        for (String term : documentTerms) {
            termFrequency.merge(term, 1, Integer::sum);
        }
        for (String term : queryTerms) {
            int frequency = termFrequency.getOrDefault(term, 0);
            if (frequency == 0) {
                continue;
            }
            int df = documentFrequency.getOrDefault(term, 0);
            BigDecimal ratio = BigDecimal.valueOf(documentCount - df).add(new BigDecimal("0.5"))
                    .divide(BigDecimal.valueOf(df).add(new BigDecimal("0.5")),
                            java.math.MathContext.DECIMAL128);
            BigDecimal idf = naturalLog(one.add(ratio));
            BigDecimal safeLength = averageLength.max(one);
            BigDecimal denominator = BigDecimal.valueOf(frequency).add(k1.multiply(
                    one.subtract(b).add(b.multiply(BigDecimal.valueOf(documentTerms.size()))
                            .divide(safeLength, java.math.MathContext.DECIMAL128))));
            score = score.add(idf.multiply(BigDecimal.valueOf(frequency).multiply(k1.add(one)))
                    .divide(denominator, java.math.MathContext.DECIMAL128));
        }
        return score;
    }

    private static List<String> terms(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        String normalized = text.toLowerCase(java.util.Locale.ROOT);
        for (String part : normalized.split("[^\\p{L}\\p{N}]+")) {
            if (!part.isBlank()) {
                addPartTerms(result, part);
            }
        }
        return result;
    }

    private static void addPartTerms(List<String> result, String part) {
        boolean isContainsCjk = part.codePoints().anyMatch(MemoryIndexManager::isCjk);
        if (!isContainsCjk) {
            result.add(part);
            return;
        }

        StringBuilder cjkRun = new StringBuilder();
        StringBuilder otherRun = new StringBuilder();
        for (int index = 0; index < part.length(); index++) {
            char current = part.charAt(index);
            if (isCjk(current)) {
                flushTerm(result, otherRun);
                cjkRun.append(current);
            } else {
                flushTerm(result, cjkRun);
                otherRun.append(current);
            }
        }
        flushTerm(result, otherRun);
        String cjk = cjkRun.toString();
        if (cjk.isEmpty()) {
            return;
        }
        if (cjk.codePointCount(0, cjk.length()) == 1) {
            result.add(cjk);
            return;
        }
        result.add(cjk);
        for (int index = 0; index < cjk.length() - 1; index++) {
            result.add(cjk.substring(index, index + 2));
        }
    }

    private static void flushTerm(List<String> result, StringBuilder builder) {
        if (builder.length() > 0) {
            result.add(builder.toString());
            builder.setLength(0);
        }
    }

    private static boolean isCjk(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN
                || Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HIRAGANA
                || Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.KATAKANA
                || Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HANGUL;
    }

    private static BigDecimal normalizedBm25(BigDecimal bm25) {
        if (bm25.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return bm25.divide(BigDecimal.ONE.add(bm25), java.math.MathContext.DECIMAL128)
                .min(BigDecimal.ONE);
    }

    private static BigDecimal weightedFusionScore(
            BigDecimal vectorScore,
            BigDecimal textScore,
            BigDecimal vectorWeight,
            BigDecimal textWeight
    ) {
        // Keep the Python contract: weights are applied as configured, not
        // re-normalized when their sum is greater than one.
        return vectorWeight.multiply(vectorScore).add(textWeight.multiply(textScore));
    }

    private static BigDecimal naturalLog(BigDecimal value) {
        BigDecimal normalized = value;
        int power = 0;
        while (normalized.compareTo(new BigDecimal("2")) >= 0) {
            normalized = normalized.divide(new BigDecimal("2"), java.math.MathContext.DECIMAL128);
            power++;
        }
        return naturalLogSeries(normalized)
                .add(naturalLogSeries(new BigDecimal("2")).multiply(BigDecimal.valueOf(power)));
    }

    private static BigDecimal naturalLogSeries(BigDecimal value) {
        BigDecimal one = BigDecimal.ONE;
        BigDecimal y = value.subtract(one).divide(value.add(one), java.math.MathContext.DECIMAL128);
        BigDecimal ySquared = y.multiply(y);
        BigDecimal term = y;
        BigDecimal result = BigDecimal.ZERO;
        for (int index = 1; index <= 199; index += 2) {
            result = result.add(term.divide(BigDecimal.valueOf(index), java.math.MathContext.DECIMAL128));
            term = term.multiply(ySquared);
        }
        return result.multiply(BigDecimal.valueOf(2L));
    }

    private static Map<String, Object> row(IndexedPassage passage, double score) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", passage.id());
        row.put("path", passage.path());
        row.put("source", "memory");
        row.put("start_line", passage.startLine());
        row.put("end_line", passage.endLine());
        row.put("snippet", passage.text().substring(0, Math.min(passage.text().length(), SNIPPET_MAX_CHARS)));
        row.put("score", score);
        return row;
    }

    private static Map<String, Object> settingMap(Map<String, Object> source, String key) {
        Object value = source == null ? null : source.get(key);
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((entryKey, entryValue) -> result.put(String.valueOf(entryKey), entryValue));
        return result;
    }

    private static boolean booleanSetting(Map<String, Object> source, String key, boolean isDefaultValue) {
        Object value = source == null ? null : source.get(key);
        return value instanceof Boolean isFlag ? isFlag : isDefaultValue;
    }

    private boolean sourceEnabled(String source) {
        List<String> sources = settings.getSources();
        return sources != null && sources.contains(source);
    }

    private boolean backendAvailable(ChunkBackendMode mode) {
        if (isClosed || !registeredBackends.contains(mode)) {
            return false;
        }
        if (mode == ChunkBackendMode.VECTOR && embeddingConfig == null) {
            return false;
        }
        return true;
    }

    private void initializeDatabase() {
        if (database != null) {
            database.close();
            database = null;
        }
        try {
            LiteMemoryDatabase candidate = new LiteMemoryDatabase(resolveDatabasePath());
            candidate.initialize();
            database = candidate;
            Optional<String> persistedFingerprint = database.metaValue(META_KEY);
            if (persistedFingerprint.isEmpty()
                    || !persistedFingerprint.get().contains(configFingerprint())) {
                persistIndex();
            } else {
                fileSnapshot = currentFileSnapshot();
            }
        } catch (IllegalArgumentException | IllegalStateException | LinkageError exception) {
            if (database != null) {
                database.close();
            }
            database = null;
            Loggers.MEMORY.warning("Lite memory database unavailable; using filesystem fallback: {}",
                    exception.getMessage());
        }
    }

    private Path resolveDatabasePath() {
        Object configured = settings.getStore().get("path");
        String value = configured == null || String.valueOf(configured).isBlank()
                ? "memory.db"
                : String.valueOf(configured);
        Path candidate = Path.of(value);
        if (candidate.isAbsolute()) {
            return candidate.normalize();
        }
        String directoryName = directoryName();
        if (!directoryName.isEmpty()
                && (value.startsWith(directoryName + "/") || value.startsWith(directoryName + "\\"))) {
            value = value.substring(directoryName.length() + 1);
        }
        return Path.of(memoryDir).resolve(value).normalize();
    }

    private String directoryName() {
        if (memoryDir == null || memoryDir.isBlank()) {
            return "";
        }
        Path fileName = Path.of(memoryDir).getFileName();
        return fileName == null ? "" : fileName.toString();
    }

    private List<IndexedPassage> loadSearchablePassages() {
        List<IndexedPassage> searchable = loadPersistedPassages();
        if (!searchable.isEmpty()) {
            return searchable;
        }
        return loadFilesystemSearchPassages();
    }

    private List<IndexedPassage> loadPersistedPassages() {
        if (database == null || !database.isAvailable()) {
            return List.of();
        }
        List<LiteMemoryDatabase.PersistedChunk> persistedChunks = database.chunks();
        if (persistedChunks.isEmpty()) {
            return List.of();
        }
        List<IndexedPassage> persistedPassages = new ArrayList<>();
        for (LiteMemoryDatabase.PersistedChunk chunk : persistedChunks) {
            if (sourceEnabled(chunk.source()) && isPersistedChunkSearchable(chunk)) {
                persistedPassages.add(indexedPassage(chunk));
            }
        }
        return persistedPassages;
    }

    private boolean isPersistedChunkSearchable(LiteMemoryDatabase.PersistedChunk chunk) {
        return isSearchableMemoryFile(Path.of(memoryDir).resolve(chunk.path()).toString());
    }

    private IndexedPassage indexedPassage(LiteMemoryDatabase.PersistedChunk chunk) {
        byte[] embedding = chunk.embedding();
        if (embedding != null && chunk.model() != null && !chunk.model().isBlank()
                && !chunk.model().equals(settings.getModel())) {
            embedding = null;
        }
        return new IndexedPassage(
                chunk.rowId(),
                chunk.id(),
                chunk.path(),
                chunk.startLine(),
                chunk.endLine(),
                chunk.text(),
                embedding);
    }

    private List<IndexedPassage> loadFilesystemSearchPassages() {
        List<IndexedPassage> filesystemPassages = new ArrayList<>();
        for (String file : MemoryLiteInternalUtils.listMemoryFiles(workspace, settings.getExtraPaths(), nodeName)) {
            if (!isSearchableMemoryFile(file) || !sourceEnabled("memory")) {
                continue;
            }
            try {
                filesystemPassages.addAll(loadFilePassages(file));
            } catch (IOException | IllegalArgumentException ignored) {
                // Python search skips unreadable files and continues.
            }
        }
        return filesystemPassages;
    }

    private List<IndexedPassage> loadFilePassages(String file) throws IOException {
        String text = Files.readString(Path.of(file), StandardCharsets.UTF_8);
        List<MemoryChunk> chunks = MemoryLiteInternalUtils.chunkMarkdown(
                text, new LinkedHashMap<>(settings.getChunking()));
        List<IndexedPassage> passages = new ArrayList<>();
        for (MemoryChunk chunk : chunks) {
            String passageId = file + ":" + chunk.getStartLine() + ":" + chunk.getEndLine();
            passages.add(new IndexedPassage(
                    -1L,
                    passageId,
                    Path.of(memoryDir).relativize(Path.of(file)).toString().replace('\\', '/'),
                    chunk.getStartLine(),
                    chunk.getEndLine(),
                    chunk.getText(),
                    null));
        }
        return passages;
    }

    private void persistIndex() {
        if (database == null || !database.isAvailable()) {
            return;
        }
        try {
            List<IndexedPassage> passages = loadFilesystemPassages();
            List<LiteMemoryDatabase.PersistedFile> files = new ArrayList<>();
            List<LiteMemoryDatabase.PersistedChunk> chunks = new ArrayList<>();
            Set<String> seenFiles = new LinkedHashSet<>();
            for (IndexedPassage passage : passages) {
                Path path = Path.of(memoryDir).resolve(passage.path());
                if (seenFiles.add(passage.path())) {
                    try {
                        String text = Files.readString(path, StandardCharsets.UTF_8);
                        files.add(new LiteMemoryDatabase.PersistedFile(
                                passage.path(),
                                MemoryLiteInternalUtils.hashText(text),
                                Files.getLastModifiedTime(path).toMillis(),
                                Files.size(path)
                        ));
                    } catch (IOException ignored) {
                        // The chunk still carries the text; file metadata is best effort.
                    }
                }
                chunks.add(new LiteMemoryDatabase.PersistedChunk(
                        0L,
                        passage.id(),
                        passage.path(),
                        "memory",
                        passage.startLine(),
                        passage.endLine(),
                        passage.text(),
                        passage.embedding(),
                        MemoryLiteInternalUtils.hashText(passage.text()),
                        settings.getModel()
                ));
            }
            database.replaceFilesAndChunksAndMeta("memory", files, chunks, Map.of(
                    "provider", settings.getProvider(),
                    "model", settings.getModel(),
                    "configFingerprint", configFingerprint(),
                    "chunkTokens", settings.getChunking().getOrDefault("tokens", 256),
                    "chunkOverlap", settings.getChunking().getOrDefault("overlap", 32),
                    "ftsAvailable", database.isFtsAvailable(),
                    "vectorAvailable", database.isVectorAvailable()
            ));
            fileSnapshot = currentFileSnapshot();
        } catch (IllegalArgumentException | IllegalStateException exception) {
            fileSnapshot = "";
            Loggers.MEMORY.warning("Failed to materialize lite memory index: {}", exception.getMessage());
        }
    }

    private void refreshPersistentIndex() {
        if (database == null || !database.isAvailable()) {
            return;
        }
        String snapshot = currentFileSnapshot();
        if (!snapshot.equals(fileSnapshot)) {
            persistIndex();
        }
    }

    private String currentFileSnapshot() {
        StringBuilder builder = new StringBuilder();
        for (String file : MemoryLiteInternalUtils.listMemoryFiles(workspace, settings.getExtraPaths(), nodeName)) {
            if (!isSearchableMemoryFile(file) || !sourceEnabled("memory")) {
                continue;
            }
            try {
                Path path = Path.of(file);
                String content = Files.readString(path, StandardCharsets.UTF_8);
                builder.append(path.toAbsolutePath().normalize()).append('|')
                        .append(Files.getLastModifiedTime(path).toMillis()).append('|')
                        .append(Files.size(path)).append('|')
                        .append(MemoryLiteInternalUtils.hashText(content)).append('\n');
            } catch (IOException ignored) {
                // Unreadable files are skipped by the indexing pass.
            }
        }
        return builder.toString();
    }

    private String configFingerprint() {
        return String.join("|",
                String.valueOf(settings.getProvider()),
                String.valueOf(settings.getModel()),
                String.valueOf(settings.getChunking().get("tokens")),
                String.valueOf(settings.getChunking().get("overlap")),
                String.valueOf(settings.getSources()),
                embeddingFingerprint(embeddingConfig)
        );
    }

    private List<IndexedPassage> loadFilesystemPassages() {
        List<IndexedPassage> passages = new ArrayList<>();
        for (String file : MemoryLiteInternalUtils.listMemoryFiles(workspace, settings.getExtraPaths(), nodeName)) {
            if (!isSearchableMemoryFile(file) || !sourceEnabled("memory")) {
                continue;
            }
            try {
                passages.addAll(loadIndexedFilePassages(file));
            } catch (IOException | IllegalArgumentException | IllegalStateException ignored) {
                // Search remains available through the other readable files.
            }
        }
        return passages;
    }

    private List<IndexedPassage> loadIndexedFilePassages(String file) throws IOException {
        String text = Files.readString(Path.of(file), StandardCharsets.UTF_8);
        List<MemoryChunk> chunks = MemoryLiteInternalUtils.chunkMarkdown(
                text, new LinkedHashMap<>(settings.getChunking()));
        List<IndexedPassage> passages = new ArrayList<>();
        for (MemoryChunk chunk : chunks) {
            List<Float> embedding = embeddingForChunk(chunk.getText());
            cacheEmbedding(chunk.getText(), embedding);
            passages.add(new IndexedPassage(
                    -1L,
                    file + ":" + chunk.getStartLine() + ":" + chunk.getEndLine(),
                    Path.of(memoryDir).relativize(Path.of(file)).toString().replace('\\', '/'),
                    chunk.getStartLine(),
                    chunk.getEndLine(),
                    chunk.getText(),
                    embedding.isEmpty() ? null : vectorToBlob(embedding)));
        }
        return passages;
    }

    private List<Float> embeddingForChunk(String text) {
        Object vector = settings.getStore().get("vector");
        boolean isVectorDisabled = vector instanceof Map<?, ?> vectorConfig
                && Boolean.FALSE.equals(vectorConfig.get("enabled"));
        return isVectorDisabled || embeddingConfig == null ? List.of() : embeddingFor(text);
    }

    private void cacheEmbedding(String text, List<Float> embedding) {
        if (embedding.isEmpty() || database == null || !database.isAvailable()) {
            return;
        }
        LiteMemoryDatabase.EmbeddingCacheEntry entry = new LiteMemoryDatabase.EmbeddingCacheEntry(
                settings.getProvider(),
                settings.getModel(),
                embeddingConfig == null ? "none:no-embedding" : embeddingConfig.toString(),
                MemoryLiteInternalUtils.hashText(text),
                vectorToBlob(embedding),
                embedding.size());
        database.upsertEmbeddingCache(entry);
    }

    private String vectorBackendName(Map<String, Object> vectorConfig) {
        String configuredBackend = String.valueOf(vectorConfig.getOrDefault("backend", "")).trim();
        if (!configuredBackend.isEmpty() && !"auto".equalsIgnoreCase(configuredBackend)) {
            return configuredBackend;
        }
        if (embeddingConfig != null) {
            try {
                if (!(embeddingConfig instanceof com.openjiuwen.core.foundation.store.EmbeddingConfig config)) {
                    return "unavailable";
                }
                EmbeddingProvider provider = EmbeddingProviders.createEmbeddingProvider(
                        settings.getProvider(),
                        settings.getModel(),
                        settings.getFallback(),
                        config
                ).join();
                return provider == null ? "hashing" : provider.getId();
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                return "unavailable";
            }
        }
        return "none";
    }

    private Path resolveReadPath(String relPath) {
        if (relPath == null || relPath.isBlank()) {
            throw new IllegalArgumentException("memory file path must not be blank");
        }
        Path candidate = Path.of(relPath);
        Path memoryRoot = memoryDir == null || memoryDir.isBlank()
                ? null
                : Path.of(memoryDir).toAbsolutePath().normalize();
        if (memoryRoot == null) {
            throw new IllegalArgumentException("memory directory is not configured");
        }
        if (relPath.contains("..")) {
            throw new IllegalArgumentException("memory file path contains traversal segments");
        }
        Path resolved;
        if ("USER.md".equals(relPath) && workspace != null) {
            Path user = workspace.getNodePath("USER.md");
            resolved = user == null ? candidate : user;
        } else {
            resolved = memoryRoot.resolve(candidate).normalize();
        }
        Path allowedRoot = resolved.toAbsolutePath().normalize();
        Path userPath = workspace == null ? null : workspace.getNodePath("USER.md");
        Path normalizedUserPath = userPath == null ? null : userPath.toAbsolutePath().normalize();
        if (!allowedRoot.startsWith(memoryRoot)
                && !(normalizedUserPath != null && allowedRoot.equals(normalizedUserPath))) {
            throw new IllegalArgumentException("memory file path escapes memory directory");
        }
        try {
            Path realRoot = memoryRoot.toRealPath();
            Path realTarget = allowedRoot.toRealPath();
            if (!realTarget.startsWith(realRoot)
                    && !(normalizedUserPath != null && "USER.md".equals(relPath)
                    && realTarget.equals(normalizedUserPath.toRealPath()))) {
                throw new IllegalArgumentException("memory file path escapes memory directory");
            }
        } catch (IOException exception) {
            // Missing files are reported by the caller as an empty result; do not
            // turn an unreadable target into a path outside the workspace.
            if (!Files.exists(allowedRoot)) {
                return allowedRoot;
            }
            throw new IllegalArgumentException("memory file path cannot be resolved safely", exception);
        }
        return allowedRoot;
    }

    private static int intOption(Map<String, Object> options, String key, int defaultValue) {
        Object value = options == null ? null : options.get(key);
        return value instanceof Number number ? number.intValue() : defaultValue;
    }

    private static double doubleOption(Map<String, Object> options, String key, double defaultValue) {
        Object value = options == null ? null : options.get(key);
        return value instanceof Number number ? number.doubleValue() : defaultValue;
    }

    private static int intSetting(Map<String, Object> options, String key, int defaultValue) {
        Object value = options == null ? null : options.get(key);
        return value instanceof Number number ? number.intValue() : defaultValue;
    }

    private static double doubleSetting(Map<String, Object> options, String key, double defaultValue) {
        Object value = options == null ? null : options.get(key);
        return value instanceof Number number ? number.doubleValue() : defaultValue;
    }

    private static double asDouble(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0d;
    }

    private record IndexedPassage(
            long rowId,
            String id,
            String path,
            int startLine,
            int endLine,
            String text,
            byte[] embedding
    ) {
    }

    private enum ChunkBackendMode {
        KEYWORD,
        VECTOR
    }

    /**
     * Tracks incremental changes to a session file.
     *
     * <p>Mirrors Python's {@code SessionDeltaState} in
     * {@code openjiuwen/core/memory/lite/manager.py}.</p>
     */
    public record SessionDeltaState(int lastSize, int pendingBytes, int pendingMessages) {
    }
}

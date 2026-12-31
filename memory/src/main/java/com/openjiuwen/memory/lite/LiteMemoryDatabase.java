/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.memory.lite;

import com.openjiuwen.core.common.logging.Loggers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite-backed persistence for the Core lite memory index.
 *
 * <p>The schema follows Python's {@code MemoryIndexManager} tables
 * ({@code meta}, {@code files}, {@code chunks}, {@code embedding_cache}) and
 * keeps the existing Java search implementation as the fallback when SQLite or
 * SQLite FTS5 is unavailable. The separate enterprise
 * {@code agent-memory shadow.db} protocol is intentionally not represented by
 * this class.</p>
 */
final class LiteMemoryDatabase {
    private final Path dbPath;
    private final ReentrantLock lock = new ReentrantLock();
    private Connection connection;
    private boolean isFtsAvailable;
    private boolean isVectorAvailable;

    LiteMemoryDatabase(Path dbPath) {
        this.dbPath = dbPath.toAbsolutePath().normalize();
    }

    void initialize() {
        lock.lock();
        try {
            Files.createDirectories(dbPath.getParent());
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=10000");
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA foreign_keys=ON");
            }
            ensureSchema();
        } catch (SQLException | IOException | LinkageError exception) {
            close();
            throw new IllegalStateException("Failed to initialize lite memory database", exception);
        } finally {
            lock.unlock();
        }
    }

    boolean isAvailable() {
        lock.lock();
        try {
            return connection != null && !isClosed();
        } finally {
            lock.unlock();
        }
    }

    boolean isFtsAvailable() {
        return isFtsAvailable;
    }

    boolean isVectorAvailable() {
        return isVectorAvailable;
    }

    List<FtsHit> searchFts(String query, int limit) {
        lock.lock();
        try {
            if (!isFtsAvailable || !isAvailable()) {
                return List.of();
            }
            List<FtsHit> hits = new ArrayList<>();
            for (String term : ftsTerms(query)) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT rowid, rank FROM chunks_fts WHERE chunks_fts MATCH ? ORDER BY rank LIMIT ?")) {
                    statement.setString(1, "\"" + term.replace("\"", "\"\"") + "\"");
                    statement.setInt(2, Math.max(1, limit));
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) {
                            hits.add(new FtsHit(rows.getLong("rowid"), rows.getDouble("rank")));
                        }
                    }
                } catch (SQLException exception) {
                    Loggers.MEMORY.debug("SQLite FTS term search skipped: {}", exception.getMessage());
                }
            }
            return hits;
        } finally {
            lock.unlock();
        }
    }

    boolean upsertEmbeddingCache(EmbeddingCacheEntry entry) {
        lock.lock();
        try {
            if (!isAvailable()) {
                return false;
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT OR REPLACE INTO embedding_cache "
                            + "(provider, model, provider_key, hash, embedding, dims, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, entry.provider());
                insert.setString(2, entry.model());
                insert.setString(3, entry.providerKey());
                insert.setString(4, entry.hash());
                insert.setBytes(5, entry.embedding());
                insert.setInt(6, entry.dimensions());
                insert.setLong(7, Instant.now().toEpochMilli());
                insert.executeUpdate();
                return true;
            } catch (SQLException exception) {
                Loggers.MEMORY.debug("Embedding cache persistence skipped: {}", exception.getMessage());
                return false;
            }
        } finally {
            lock.unlock();
        }
    }

    Path getDbPath() {
        return dbPath;
    }

    long countFiles() {
        return count("files");
    }

    long countChunks() {
        return count("chunks");
    }

    long countEmbeddingCache() {
        return count("embedding_cache");
    }

    List<PersistedChunk> chunks() {
        lock.lock();
        try {
            List<PersistedChunk> result = new ArrayList<>();
            if (!isAvailable()) {
                return result;
            }
            String sql = "SELECT rowid, id, path, source, start_line, end_line, text, embedding, hash, model "
                    + "FROM chunks ORDER BY rowid";
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(sql)) {
                while (rows.next()) {
                    result.add(new PersistedChunk(
                            rows.getLong("rowid"),
                            rows.getString("id"),
                            rows.getString("path"),
                            rows.getString("source"),
                            rows.getInt("start_line"),
                            rows.getInt("end_line"),
                            rows.getString("text"),
                            rows.getBytes("embedding"),
                            rows.getString("hash"),
                            rows.getString("model")
                    ));
                }
            } catch (SQLException exception) {
                Loggers.MEMORY.warning("Failed to read lite memory chunks: {}", exception.getMessage());
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    Optional<String> metaValue(String key) {
        lock.lock();
        try {
            if (!isAvailable() || key == null) {
                return Optional.empty();
            }
            return readMeta(key);
        } finally {
            lock.unlock();
        }
    }

    private Optional<String> readMeta(String key) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT value FROM meta WHERE key = ?")) {
            statement.setString(1, key);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
            }
        } catch (SQLException exception) {
            Loggers.MEMORY.debug("SQLite metadata read skipped: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    void replaceChunks(String source, List<PersistedChunk> chunks) {
        replaceChunksInternal(source, chunks, null);
    }

    void replaceChunksAndMeta(String source, List<PersistedChunk> chunks, Map<String, Object> meta) {
        replaceChunksInternal(source, chunks, meta);
    }

    private void replaceChunksInternal(String source, List<PersistedChunk> chunks, Map<String, Object> meta) {
        lock.lock();
        try {
            if (!isAvailable()) {
                return;
            }
            connection.setAutoCommit(false);
            List<Long> previousFtsRowIds = sourceRowIds(source);
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM chunks WHERE source = ?")) {
                delete.setString(1, source);
                delete.executeUpdate();
            }
            deleteFtsRecords(previousFtsRowIds);
            insertChunksInTransaction(source, chunks);
            if (meta != null) {
                writeMetaInTransaction(meta);
            }
            connection.commit();
        } catch (SQLException exception) {
            rollbackQuietly();
            Loggers.MEMORY.warning("Failed to persist lite memory chunks: {}", exception.getMessage());
        } finally {
            resetAutoCommit();
            lock.unlock();
        }
    }

    private void writeMetaInTransaction(Map<String, Object> meta) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)")) {
            insert.setString(1, MemoryIndexManager.META_KEY);
            insert.setString(2, toJson(meta));
            insert.executeUpdate();
        }
    }

    private void insertChunksInTransaction(String source, List<PersistedChunk> chunks) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO chunks "
                        + "(id, path, source, start_line, end_line, hash, model, text, embedding, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            long now = Instant.now().toEpochMilli();
            for (PersistedChunk chunk : chunks) {
                insert.setString(1, chunk.id());
                insert.setString(2, chunk.path());
                insert.setString(3, source);
                insert.setInt(4, chunk.startLine());
                insert.setInt(5, chunk.endLine());
                insert.setString(6, chunk.hash());
                insert.setString(7, chunk.model());
                insert.setString(8, chunk.text());
                if (chunk.embedding() == null) {
                    insert.setNull(9, java.sql.Types.BLOB);
                } else {
                    insert.setBytes(9, chunk.embedding());
                }
                insert.setLong(10, now);
                insert.executeUpdate();
                if (isFtsAvailable) {
                    insertFtsRecord(chunk, source);
                }
            }
        }
    }

    private List<Long> sourceRowIds(String source) throws SQLException {
        List<Long> rowIds = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT rowid FROM chunks WHERE source = ?")) {
            select.setString(1, source);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    rowIds.add(rows.getLong(1));
                }
            }
        }
        return rowIds;
    }

    private void deleteFtsRecords(List<Long> rowIds) {
        if (!isFtsAvailable) {
            return;
        }
        if (rowIds.isEmpty()) {
            return;
        }
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM chunks_fts WHERE rowid = ?")) {
            for (Long rowId : rowIds) {
                delete.setLong(1, rowId);
                delete.addBatch();
            }
            delete.executeBatch();
        } catch (SQLException exception) {
            Loggers.MEMORY.debug("SQLite FTS delete skipped: {}", exception.getMessage());
        }
    }

    void replaceFiles(String source, List<PersistedFile> files) {
        replaceFilesAndChunksAndMeta(source, files, null, null);
    }

    void replaceFilesAndChunksAndMeta(
            String source,
            List<PersistedFile> files,
            List<PersistedChunk> chunks,
            Map<String, Object> meta
    ) {
        lock.lock();
        try {
            if (!isAvailable()) {
                return;
            }
            connection.setAutoCommit(false);
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM files WHERE source = ?")) {
                delete.setString(1, source);
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT OR REPLACE INTO files (path, source, hash, mtime, size) VALUES (?, ?, ?, ?, ?)")) {
                for (PersistedFile file : files) {
                    insert.setString(1, file.path());
                    insert.setString(2, source);
                    insert.setString(3, file.hash());
                    insert.setLong(4, file.mtime());
                    insert.setLong(5, file.size());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            if (chunks != null) {
                replaceChunksInTransaction(source, chunks, meta);
            } else if (meta != null) {
                writeMetaInTransaction(meta);
            } else {
                // No chunk or metadata replacement was requested for this file set.
            }
            connection.commit();
        } catch (SQLException exception) {
            rollbackQuietly();
            Loggers.MEMORY.warning("Failed to persist lite memory files: {}", exception.getMessage());
        } finally {
            resetAutoCommit();
            lock.unlock();
        }
    }

    private void replaceChunksInTransaction(
            String source,
            List<PersistedChunk> chunks,
            Map<String, Object> meta
    ) throws SQLException {
        List<Long> previousFtsRowIds = sourceRowIds(source);
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM chunks WHERE source = ?")) {
            delete.setString(1, source);
            delete.executeUpdate();
        }
        deleteFtsRecords(previousFtsRowIds);
        insertChunksInTransaction(source, chunks);
        if (meta != null) {
            writeMetaInTransaction(meta);
        }
    }

    void writeMeta(Map<String, Object> meta) {
        lock.lock();
        try {
            if (!isAvailable()) {
                return;
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)")) {
                insert.setString(1, MemoryIndexManager.META_KEY);
                insert.setString(2, toJson(meta));
                insert.executeUpdate();
            }
        } catch (SQLException exception) {
            Loggers.MEMORY.warning("Failed to persist lite memory metadata: {}", exception.getMessage());
        } finally {
            lock.unlock();
        }
    }

    void close() {
        lock.lock();
        try {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException exception) {
                    Loggers.MEMORY.warning("Failed to close lite memory database: {}", exception.getMessage());
                } finally {
                    connection = null;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private void ensureSchema() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            createBaseSchema(statement);
            createFtsSchema(statement);
        }
    }

    private void createBaseSchema(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE IF NOT EXISTS meta (
                    key TEXT PRIMARY KEY,
                    value TEXT
                )
                """);
        statement.execute("""
                CREATE TABLE IF NOT EXISTS files (
                    path TEXT PRIMARY KEY,
                    source TEXT,
                    hash TEXT,
                    mtime INTEGER,
                    size INTEGER
                )
                """);
        statement.execute("""
                CREATE TABLE IF NOT EXISTS chunks (
                    id TEXT PRIMARY KEY,
                    path TEXT,
                    source TEXT,
                    start_line INTEGER,
                    end_line INTEGER,
                    hash TEXT,
                    model TEXT,
                    text TEXT,
                    embedding BLOB,
                    updated_at INTEGER
                )
                """);
        statement.execute("""
                CREATE TABLE IF NOT EXISTS embedding_cache (
                    provider TEXT,
                    model TEXT,
                    provider_key TEXT,
                    hash TEXT PRIMARY KEY,
                    embedding BLOB,
                    dims INTEGER,
                    updated_at INTEGER
                )
                """);
        isVectorAvailable = false;
    }

    private void createFtsSchema(Statement statement) {
        try {
            statement.execute("""
                    CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts5(
                        id UNINDEXED,
                        path UNINDEXED,
                        source UNINDEXED,
                        text,
                        content='',
                        contentless_delete=1,
                        tokenize='trigram'
                    )
                    """);
            isFtsAvailable = true;
        } catch (SQLException exception) {
            isFtsAvailable = false;
            Loggers.MEMORY.warning("SQLite FTS5 is unavailable; using in-memory keyword fallback: {}",
                    exception.getMessage());
        }
    }

    private long count(String table) {
        lock.lock();
        try {
            if (!isAvailable()) {
                return 0;
            }
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                return result.next() ? result.getLong(1) : 0;
            } catch (SQLException exception) {
                return 0;
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean isClosed() {
        try {
            return connection == null || connection.isClosed();
        } catch (SQLException exception) {
            return true;
        }
    }

    private void rollbackQuietly() {
        try {
            if (connection != null) {
                connection.rollback();
            }
        } catch (SQLException ignored) {
            // Preserve the original persistence warning.
        }
    }

    private void resetAutoCommit() {
        try {
            if (connection != null) {
                connection.setAutoCommit(true);
            }
        } catch (SQLException ignored) {
            // The next operation will surface a broken connection.
        }
    }

    private static String toJson(Map<String, Object> values) {
        StringBuilder builder = new StringBuilder("{");
        boolean isFirst = true;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (!isFirst) {
                builder.append(',');
            }
            isFirst = false;
            builder.append('"').append(escape(entry.getKey())).append("\":");
            Object value = entry.getValue();
            if (value == null) {
                builder.append("null");
            } else if (value instanceof Number || value instanceof Boolean) {
                builder.append(value);
            } else {
                builder.append('"').append(escape(String.valueOf(value))).append('"');
            }
        }
        return builder.append('}').toString();
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private void insertFtsRecord(PersistedChunk chunk, String source) {
        try (PreparedStatement selectRowId = connection.prepareStatement(
                "SELECT rowid FROM chunks WHERE id = ?")) {
            selectRowId.setString(1, chunk.id());
            try (ResultSet row = selectRowId.executeQuery()) {
                if (!row.next()) {
                    return;
                }
                long rowId = row.getLong(1);
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO chunks_fts (rowid, text) VALUES (?, ?)")) {
                    insert.setLong(1, rowId);
                    insert.setString(2, chunk.text());
                    insert.executeUpdate();
                }
            }
        } catch (SQLException exception) {
            Loggers.MEMORY.debug("SQLite FTS insert skipped: {}", exception.getMessage());
        }
    }

    private static List<String> ftsTerms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        for (String token : query.toLowerCase(java.util.Locale.ROOT)
                .split("[^\\p{L}\\p{N}]+")) {
            if (token.codePointCount(0, token.length()) >= 3) {
                terms.add(token);
            }
        }
        return terms;
    }

    List<Long> searchShortTokenRowIds(String query, int limit) {
        lock.lock();
        try {
            if (!isAvailable() || query == null || query.isBlank()) {
                return List.of();
            }
            List<String> tokens = new ArrayList<>();
            for (String token : query.toLowerCase(java.util.Locale.ROOT)
                    .split("[^\\p{L}\\p{N}]+")) {
                if (!token.isBlank() && token.codePointCount(0, token.length()) < 3) {
                    tokens.add(token);
                }
            }
            if (tokens.isEmpty()) {
                return List.of();
            }
            StringBuilder sql = new StringBuilder("SELECT rowid FROM chunks WHERE ");
            for (int index = 0; index < tokens.size(); index++) {
                if (index > 0) {
                    sql.append(" OR ");
                }
                sql.append("text LIKE ? ESCAPE '\\'");
            }
            sql.append(" LIMIT ?");
            try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
                for (int index = 0; index < tokens.size(); index++) {
                    String escaped = tokens.get(index).replace("\\", "\\\\")
                            .replace("%", "\\%").replace("_", "\\_");
                    statement.setString(index + 1, "%" + escaped + "%");
                }
                statement.setInt(tokens.size() + 1, Math.max(1, limit));
                List<Long> rowIds = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        rowIds.add(rows.getLong(1));
                    }
                }
                return rowIds;
            } catch (SQLException exception) {
                Loggers.MEMORY.debug("SQLite short-token search skipped: {}", exception.getMessage());
                return List.of();
            }
        } finally {
            lock.unlock();
        }
    }

    record PersistedChunk(
            long rowId,
            String id,
            String path,
            String source,
            int startLine,
            int endLine,
            String text,
            byte[] embedding,
            String hash,
            String model
    ) {
    }

    record PersistedFile(String path, String hash, long mtime, long size) {
    }

    record FtsHit(long rowId, double rank) {
    }

    record EmbeddingCacheEntry(
            String provider,
            String model,
            String providerKey,
            String hash,
            byte[] embedding,
            int dimensions
    ) {
    }
}

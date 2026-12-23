/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.local.LocalFsOperation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-level cache of parsed skill documents, keyed by the real path of a SKILL.md file.
 *
 * <p>Agents are created per task and each agent builds its own skill registry, so without a
 * process-level cache every task re-reads every SKILL.md through the file-system channel. Only
 * the parsed front matter is cached, never the document text, and an entry is served only while
 * the modification time, size and file key of the file still match the cached revision.</p>
 *
 * <p>Contract: only reads performed through {@link LocalFsOperation} on absolute paths are
 * cacheable, because entries are validated against host file attributes. A subclass that
 * overrides {@code readFile} with different semantics is validated the same way, so such a
 * subclass must not serve content that differs from the host file.</p>
 *
 * @since 0.1.19
 */
final class SkillDocumentCache {
    static final String MAX_ENTRIES_PROPERTY = "openjiuwen.skills.document-cache.max-entries";

    private static final int DEFAULT_MAX_ENTRIES = 512;

    private static final int MAX_CACHED_DESCRIPTION_CHARS = 64 * 1024;

    private static final ConcurrentHashMap<String, Entry> ENTRIES = new ConcurrentHashMap<>();

    private static final AtomicBoolean HAS_WARNED_INVALID_CAP = new AtomicBoolean();

    private static final AtomicBoolean HAS_WARNED_CACHE_FULL = new AtomicBoolean();

    private SkillDocumentCache() {
    }

    /**
     * Resolves the cache key of a document read, or empty when the read must not be cached.
     *
     * <p>Only local file-system reads of absolute paths are cacheable: a relative path is
     * resolved against a per-thread working directory, and a sandbox channel may address a path
     * that coincidentally exists on the host.</p>
     *
     * @param fs file-system channel performing the read
     * @param path SKILL.md path as passed to the channel
     * @return the real-path cache key, or empty when the read is not cacheable
     * @since 0.1.19
     */
    static Optional<String> cacheKeyFor(BaseFsOperation fs, Path path) {
        if (!(fs instanceof LocalFsOperation) || path == null || !path.isAbsolute()) {
            return Optional.empty();
        }
        try {
            return Optional.of(path.toRealPath().toString());
        } catch (IOException error) {
            return Optional.empty();
        }
    }

    /**
     * Reads the current revision stamp of a file.
     *
     * @param path path of the file to stamp
     * @return the stamp, or empty when the path is not a readable regular file
     * @since 0.1.19
     */
    static Optional<Stamp> stampOf(Path path) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                return Optional.empty();
            }
            return Optional.of(new Stamp(attributes.lastModifiedTime().toMillis(),
                    attributes.size(), attributes.fileKey()));
        } catch (IOException error) {
            return Optional.empty();
        }
    }

    /**
     * Returns the cached document when the file still matches the cached revision.
     *
     * @param key real-path cache key
     * @return the cached document, or empty on a miss or a revision change
     * @since 0.1.19
     */
    static Optional<CachedDocument> lookup(String key) {
        Entry entry = ENTRIES.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        Optional<Stamp> current = stampOf(Path.of(key));
        if (current.isEmpty() || !entry.stamp().isSameAs(current.get())) {
            ENTRIES.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry.document());
    }

    /**
     * Admits a parsed document, degrading to no caching when the bound is reached.
     *
     * <p>Uses get-then-put on purpose: {@code computeIfAbsent} would hold a bin lock across the
     * blocking read that fills the entry.</p>
     *
     * @param key real-path cache key
     * @param stamp revision stamp observed for the parsed content
     * @param document parsed front matter to cache
     * @since 0.1.19
     */
    static void store(String key, Stamp stamp, CachedDocument document) {
        int maxEntries = maxEntries();
        if (maxEntries <= 0 || document.description().length() > MAX_CACHED_DESCRIPTION_CHARS) {
            return;
        }
        if (ENTRIES.size() >= maxEntries && !ENTRIES.containsKey(key)) {
            if (HAS_WARNED_CACHE_FULL.compareAndSet(false, true)) {
                Loggers.AGENT.warning("Skill document cache is full ({}); parsing SKILL.md without caching",
                        maxEntries);
            }
            return;
        }
        ENTRIES.put(key, new Entry(stamp, document));
    }

    /**
     * Clears the cache and its warning latches so tests start from a known state.
     *
     * @since 0.1.19
     */
    static void clearForTesting() {
        ENTRIES.clear();
        HAS_WARNED_CACHE_FULL.set(false);
        HAS_WARNED_INVALID_CAP.set(false);
    }

    /**
     * Returns the number of cached documents.
     *
     * @return cached entry count
     * @since 0.1.19
     */
    static int sizeForTesting() {
        return ENTRIES.size();
    }

    private static int maxEntries() {
        String configured = System.getProperty(MAX_ENTRIES_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return DEFAULT_MAX_ENTRIES;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(configured.trim());
        } catch (NumberFormatException error) {
            return warnInvalidCap(configured);
        }
        if (parsed >= 0) {
            return parsed;
        }
        return warnInvalidCap(configured);
    }

    private static int warnInvalidCap(String configured) {
        if (HAS_WARNED_INVALID_CAP.compareAndSet(false, true)) {
            Loggers.AGENT.warning("Invalid {} value '{}'; using default {}", MAX_ENTRIES_PROPERTY,
                    configured, DEFAULT_MAX_ENTRIES);
        }
        return DEFAULT_MAX_ENTRIES;
    }

    /**
     * Parsed front matter of one SKILL.md file.
     *
     * @param description front-matter description
     * @param metadataName front-matter name, or null when absent or blank
     * @since 0.1.19
     */
    record CachedDocument(String description, String metadataName) {
    }

    /**
     * Identity of one file revision; a null file key degrades the comparison to time and size.
     *
     * @param lastModifiedMillis last modification time in milliseconds
     * @param sizeBytes file size in bytes
     * @param fileKey platform file key, may be null
     * @since 0.1.19
     */
    record Stamp(long lastModifiedMillis, long sizeBytes, Object fileKey) {
        /**
         * Whether another stamp describes the same file revision.
         *
         * @param other stamp to compare with
         * @return true when time, size and file key all match
         */
        boolean isSameAs(Stamp other) {
            return other != null
                    && lastModifiedMillis == other.lastModifiedMillis
                    && sizeBytes == other.sizeBytes
                    && Objects.equals(fileKey, other.fileKey);
        }
    }

    private record Entry(Stamp stamp, CachedDocument document) {
    }
}

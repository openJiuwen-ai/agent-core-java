/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Extracts a plugin artifact into a directory without ever writing outside it.
 *
 * <p>Extraction is the step where a path-escape vulnerability becomes real damage, so every entry path
 * is re-normalised against the target root at write time rather than trusting the earlier inspection.
 * The inspection in {@link PluginSecurityChecker} has already rejected dangerous artifacts; this class
 * assumes a hostile archive anyway, because defence in depth is cheap here and a missed check is
 * unrecoverable.</p>
 *
 * @since 2026-12-17
 */
public final class SafeExtractor {
    private static final Logger LOG = LoggerFactory.getLogger(SafeExtractor.class);

    private final SecurityLimits limits;

    /**
     * Creates an extractor with the default limits.
     */
    public SafeExtractor() {
        this(SecurityLimits.DEFAULT);
    }

    /**
     * Creates an extractor with explicit limits.
     *
     * @param limits the extraction limits
     */
    public SafeExtractor(SecurityLimits limits) {
        this.limits = limits;
    }

    /**
     * Extracts every entry of {@code artifact} below {@code targetDir}.
     *
     * <p>The target directory is created when absent. Entries are written with
     * {@link StandardCopyOption#REPLACE_EXISTING} so re-installing the same version is idempotent.</p>
     *
     * @param artifact  the plugin jar or zip
     * @param targetDir directory that becomes the plugin's root
     * @return the number of regular files written
     * @throws IOException when an entry cannot be written or escapes the target
     */
    public int extract(Path artifact, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        Path root = targetDir.toRealPath();

        int files = 0;
        long totalWritten = 0L;
        int entryCount = 0;

        try (ZipFile zip = new ZipFile(artifact.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                entryCount++;
                if (entryCount > limits.maxEntryCount()) {
                    throw new IOException("archive declares more than " + limits.maxEntryCount()
                            + " entries");
                }

                String normalized = PluginSecurityChecker.normalizeEntryName(entry.getName())
                        .orElseThrow(() -> new IOException(
                                "entry escapes the plugin directory: " + entry.getName()));

                Path destination = root.resolve(normalized).normalize();
                if (!destination.startsWith(root)) {
                    throw new IOException("entry resolves outside the plugin directory: "
                            + entry.getName());
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }

                Path parent = destination.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }

                try (InputStream input = zip.getInputStream(entry)) {
                    long written = copyBounded(input, destination, totalWritten);
                    totalWritten += written;
                    if (totalWritten > limits.maxTotalSize()) {
                        throw new IOException("archive exceeds " + limits.maxTotalSize()
                                + " bytes when extracted");
                    }
                    files++;
                }
            }
        }

        LOG.debug("extracted {} file(s) from {} into {}", files, artifact.getFileName(), root);
        return files;
    }

    /**
     * Streams one entry to disk, enforcing the per-entry and running totals.
     *
     * @param input          the entry content stream
     * @param destination    the file to write
     * @param alreadyWritten bytes already written across previous entries
     * @return the number of bytes written for this entry
     * @throws IOException when reading or writing fails
     */
    private long copyBounded(InputStream input, Path destination, long alreadyWritten) throws IOException {
        byte[] buffer = new byte[8192];
        long written = 0L;
        try (var output = Files.newOutputStream(destination)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                written += read;
                if (written > limits.maxEntrySize()) {
                    throw new IOException("entry '" + destination.getFileName() + "' exceeds "
                            + limits.maxEntrySize() + " bytes");
                }
                if (alreadyWritten + written > limits.maxTotalSize()) {
                    throw new IOException("archive exceeds " + limits.maxTotalSize()
                            + " bytes when extracted");
                }
                output.write(buffer, 0, read);
            }
        }
        return written;
    }
}

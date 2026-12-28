/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Inspects a plugin artifact before it is extracted.
 *
 * <h2>Threat model</h2>
 *
 * <p>An artifact is attacker-controlled until proven otherwise. Four failure modes matter:</p>
 *
 * <ol>
 *   <li><b>Decompression bomb</b> — a tiny archive that expands to gigabytes and exhausts the heap or
 *       the disk. Detected by bounding entry count, per-entry size, total size and compression ratio
 *       from the entry headers, which are readable without decompressing.</li>
 *   <li><b>Path escape</b> — an entry named {@code ../../etc/passwd} that would write outside the
 *       plugin directory. Detected by normalising every entry name and rejecting absolute paths,
 *       parent traversal and drive letters.</li>
 *   <li><b>Symlink</b> — an entry that, once extracted, points elsewhere on the filesystem. Rejected
 *       outright; the platform has no legitimate need for symlinked plugin content.</li>
 *   <li><b>Duplicate entry</b> — two entries writing the same target, where the winner depends on
 *       extraction order. Rejected because it makes an artifact's content ambiguous.</li>
 * </ol>
 *
 * <p>Signature verification is intentionally reported as a finding rather than enforced here: the
 * policy of which trust levels require a signature belongs to the caller, not to the inspector.</p>
 *
 * @since 2026-12-17
 */
public final class PluginSecurityChecker {
    private static final Logger LOG = LoggerFactory.getLogger(PluginSecurityChecker.class);

    /** Prefixes that mark a symlink entry in a zip archive. */
    private static final int SYMLINK_UNIX_MODE_MASK = 0xF000;
    private static final int SYMLINK_UNIX_MODE = 0xA000;

    private final SecurityLimits limits;

    /**
     * Creates a checker with the default limits.
     */
    public PluginSecurityChecker() {
        this(SecurityLimits.DEFAULT);
    }

    /**
     * Creates a checker with explicit limits.
     *
     * @param limits the inspection limits
     */
    public PluginSecurityChecker(SecurityLimits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /**
     * Inspects an artifact.
     *
     * @param artifact the plugin jar or zip
     * @return the verdict, containing every finding rather than only the first
     */
    public SecurityVerdict inspect(Path artifact) {
        Objects.requireNonNull(artifact, "artifact");

        List<String> findings = new ArrayList<>();

        if (!Files.exists(artifact)) {
            return SecurityVerdict.reject("artifact does not exist: " + artifact);
        }
        if (Files.isSymbolicLink(artifact)) {
            // A symlinked artifact is a classic trick to point the platform at a file it should not read.
            return SecurityVerdict.reject("artifact is a symbolic link: " + artifact);
        }
        if (!Files.isRegularFile(artifact)) {
            return SecurityVerdict.reject("artifact is not a regular file: " + artifact);
        }

        try (ZipFile zip = new ZipFile(artifact.toFile())) {
            inspectEntries(zip, readUnixModes(artifact), findings);
        } catch (IOException unreadable) {
            return SecurityVerdict.reject("artifact is not a readable zip archive: "
                    + unreadable.getMessage());
        }

        if (findings.isEmpty()) {
            return SecurityVerdict.accept();
        }
        LOG.warn("artifact {} rejected with {} finding(s)", artifact, findings.size());
        return SecurityVerdict.reject(findings);
    }

    private void inspectEntries(ZipFile zip, Map<String, Integer> unixModes, List<String> findings) {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        int count = 0;
        long totalUncompressed = 0L;
        Set<String> seenNames = new HashSet<>();

        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            count++;
            if (count > limits.maxEntryCount()) {
                findings.add("archive declares more than " + limits.maxEntryCount() + " entries");
                // No point continuing: the remaining entries cannot change the verdict.
                return;
            }

            String name = entry.getName();
            Optional<String> normalizedName = normalizeEntryName(name);
            if (normalizedName.isEmpty()) {
                findings.add("entry escapes the plugin directory: " + name);
                continue;
            }
            String normalized = normalizedName.get();
            if (!seenNames.add(normalized)) {
                findings.add("duplicate entry target: " + normalized);
            }

            long depth = normalized.chars().filter(c -> c == '/').count();
            if (depth > limits.maxPathDepth()) {
                findings.add("entry nests deeper than " + limits.maxPathDepth()
                        + " directories: " + normalized);
            }

            if (isSymlink(entry, unixModes)) {
                findings.add("symlink entries are not allowed: " + normalized);
            }

            long declaredSize = entry.getSize();
            if (declaredSize > limits.maxEntrySize()) {
                findings.add("entry exceeds " + limits.maxEntrySize() + " bytes: " + normalized);
            }
            if (declaredSize > 0) {
                totalUncompressed += declaredSize;
                if (totalUncompressed > limits.maxTotalSize()) {
                    findings.add("archive expands beyond " + limits.maxTotalSize() + " bytes");
                    return;
                }
                long compressed = entry.getCompressedSize();
                if (compressed > 0 && (double) declaredSize / compressed > limits.maxCompressRatio()) {
                    findings.add("entry compression ratio exceeds " + limits.maxCompressRatio()
                            + ": " + normalized);
                }
            }
        }

        if (count == 0) {
            findings.add("archive contains no entries");
        }
    }

    /**
     * Normalises an archive entry name, rejecting anything that would land outside the target
     * directory.
     *
     * @param rawName the name as declared in the archive
     * @return the normalised relative path, or an empty {@code Optional} when the name is unsafe
     */
    static Optional<String> normalizeEntryName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return Optional.empty();
        }
        // Backslashes are not path separators in a zip, but some tools emit them; treat them as one so
        // a Windows-authored traversal cannot slip through.
        String name = rawName.replace('\\', '/');

        if (name.startsWith("/")) {
            return Optional.empty();
        }
        if (name.length() >= 2 && name.charAt(1) == ':') {
            // Windows drive-qualified path.
            return Optional.empty();
        }

        List<String> resolved = new ArrayList<>();
        for (String segment : name.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (resolved.isEmpty()) {
                    return Optional.empty();
                }
                resolved.remove(resolved.size() - 1);
                continue;
            }
            resolved.add(segment);
        }
        return resolved.isEmpty() ? Optional.empty() : Optional.of(String.join("/", resolved));
    }

    /**
     * Reads Unix mode bits from the archive central directory.
     *
     * <p>Unix modes live in the upper 16 bits of the central directory external attributes, which
     * {@link ZipEntry} does not expose, so the directory is scanned directly. The ASi extra field is
     * also honoured as a fallback for archives that encode the mode there instead.</p>
     *
     * @param artifact the archive to scan
     * @return entry name to Unix mode, empty when none could be read
     */
    private static Map<String, Integer> readUnixModes(Path artifact) {
        Map<String, Integer> modes = new HashMap<>();
        try (RandomAccessFile file = new RandomAccessFile(artifact.toFile(), "r")) {
            long centralOffset = findCentralDirectoryOffset(file);
            if (centralOffset < 0) {
                return modes;
            }
            long length = file.length();
            long position = centralOffset;
            byte[] header = new byte[46];
            while (position + 46 <= length) {
                file.seek(position);
                file.readFully(header);
                int signature = (header[0] & 0xFF) | ((header[1] & 0xFF) << 8)
                        | ((header[2] & 0xFF) << 16) | ((header[3] & 0xFF) << 24);
                if (signature != 0x02014b50) {
                    break;
                }
                int nameLength = (header[28] & 0xFF) | ((header[29] & 0xFF) << 8);
                int extraLength = (header[30] & 0xFF) | ((header[31] & 0xFF) << 8);
                int external = (header[38] & 0xFF) | ((header[39] & 0xFF) << 8)
                        | ((header[40] & 0xFF) << 16) | ((header[41] & 0xFF) << 24);
                byte[] nameBytes = new byte[nameLength];
                file.readFully(nameBytes);
                String name = new String(nameBytes, StandardCharsets.UTF_8);
                byte[] extra = new byte[extraLength];
                if (extraLength > 0) {
                    file.readFully(extra);
                }
                int mode = (external >>> 16) & 0xFFFF;
                if (mode == 0) {
                    mode = readUnixMode(extra);
                }
                if (mode != 0) {
                    modes.put(name, mode);
                }
                int commentLength = (header[32] & 0xFF) | ((header[33] & 0xFF) << 8);
                position += 46L + nameLength + extraLength + commentLength;
            }
        } catch (IOException unreadable) {
            LOG.debug("could not scan central directory of {}: {}", artifact, unreadable.getMessage());
        }
        return modes;
    }

    /**
     * Locates the central directory by reading the end-of-central-directory record.
     *
     * @param file the archive stream
     * @return the central directory offset, or {@code -1} when no record was found
     * @throws IOException when the archive cannot be read
     */
    private static long findCentralDirectoryOffset(RandomAccessFile file) throws IOException {
        long length = file.length();
        int scanWindow = (int) Math.min(length, 22 + 0xFFFF);
        byte[] tail = new byte[scanWindow];
        file.seek(length - scanWindow);
        file.readFully(tail);
        for (int offset = scanWindow - 22; offset >= 0; offset--) {
            if ((tail[offset] & 0xFF) == 0x50 && (tail[offset + 1] & 0xFF) == 0x4B
                    && (tail[offset + 2] & 0xFF) == 0x05 && (tail[offset + 3] & 0xFF) == 0x06) {
                return (tail[offset + 16] & 0xFFL)
                        | ((tail[offset + 17] & 0xFFL) << 8)
                        | ((tail[offset + 18] & 0xFFL) << 16)
                        | ((tail[offset + 19] & 0xFFL) << 24);
            }
        }
        return -1;
    }

    /**
     * Detects a symlink entry from its Unix mode bits.
     *
     * @param entry     the archive entry
     * @param unixModes modes resolved from the central directory
     * @return {@code true} when the entry declares {@code S_IFLNK}
     */
    private static boolean isSymlink(ZipEntry entry, Map<String, Integer> unixModes) {
        Integer mode = unixModes.get(entry.getName());
        if (mode == null) {
            byte[] extra = entry.getExtra();
            if (extra == null || extra.length < 4) {
                return false;
            }
            // Bounds-checked: a malformed extra field yields mode 0 and is not proof of a symlink.
            mode = readUnixMode(extra);
        }
        return (mode & SYMLINK_UNIX_MODE_MASK) == SYMLINK_UNIX_MODE;
    }

    /**
     * Extracts the Unix mode from a zip extra field when present.
     *
     * <p>Info-ZIP stores it in the "Unix1" extra block (tag {@code 0x7875} is uid/gid, tag
     * {@code 0x000d} is the ASi Unix block); the mode also appears in the central directory external
     * attributes which {@code ZipEntry} does not surface. This reads the ASi block when present.</p>
     *
     * @param extra the extra field bytes
     * @return the Unix mode, or {@code 0} when not encoded
     */
    private static int readUnixMode(byte[] extra) {
        int offset = 0;
        while (offset + 4 <= extra.length) {
            int tag = (extra[offset] & 0xFF) | ((extra[offset + 1] & 0xFF) << 8);
            int size = (extra[offset + 2] & 0xFF) | ((extra[offset + 3] & 0xFF) << 8);
            int dataStart = offset + 4;
            if (dataStart + size > extra.length) {
                return 0;
            }
            if (tag == 0x000d && size >= 9) {
                // ASi Unix block: version (1 byte), uid (2 bytes), gid (2 bytes) precede the mode.
                int modeStart = dataStart + 5;
                return (extra[modeStart] & 0xFF)
                        | ((extra[modeStart + 1] & 0xFF) << 8)
                        | ((extra[modeStart + 2] & 0xFF) << 16)
                        | ((extra[modeStart + 3] & 0xFF) << 24);
            }
            offset = dataStart + size;
        }
        return 0;
    }

    /**
     * Reads an entry's content, bounded by the per-entry limit.
     *
     * <p>Used during extraction so a lying header cannot stream more bytes than declared.</p>
     *
     * @param zip  the open archive
     * @param entry the entry to read
     * @return the entry content
     * @throws IOException when reading fails or the entry exceeds the limit
     */
    public byte[] readEntryBounded(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream input = zip.getInputStream(entry)) {
            return readBounded(input, limits.maxEntrySize(), entry.getName());
        }
    }

    /**
     * Reads a stream, refusing to exceed a byte budget.
     *
     * @param input    the stream to drain
     * @param limit    maximum bytes accepted
     * @param label    name used in the failure message
     * @return the bytes read
     * @throws IOException when the stream exceeds {@code limit}
     */
    public static byte[] readBounded(InputStream input, long limit, String label) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0L;
        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > limit) {
                throw new IOException("entry '" + label + "' exceeds " + limit + " bytes");
            }
            sink.write(buffer, 0, read);
        }
        return sink.toByteArray();
    }
}

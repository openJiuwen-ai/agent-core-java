package com.openjiuwen.core.extension.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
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
 */
public final class PluginSecurityChecker {

    private static final Logger LOG = LoggerFactory.getLogger(PluginSecurityChecker.class);

    /** Prefixes that mark a symlink entry in a zip archive. */
    private static final int SYMLINK_UNIX_MODE_MASK = 0xF000;
    private static final int SYMLINK_UNIX_MODE = 0xA000;

    private final SecurityLimits limits;

    /** Creates a checker with the default limits. */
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
            inspectEntries(zip, findings);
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

    private void inspectEntries(ZipFile zip, List<String> findings) {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        int count = 0;
        long totalUncompressed = 0L;
        List<String> seenNames = new ArrayList<>();

        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            count++;
            if (count > limits.maxEntryCount()) {
                findings.add("archive declares more than " + limits.maxEntryCount() + " entries");
                // No point continuing: the remaining entries cannot change the verdict.
                return;
            }

            String name = entry.getName();
            String normalized = normalizeEntryName(name);
            if (normalized == null) {
                findings.add("entry escapes the plugin directory: " + name);
                continue;
            }
            if (seenNames.contains(normalized)) {
                findings.add("duplicate entry target: " + normalized);
            } else {
                seenNames.add(normalized);
            }

            long depth = normalized.chars().filter(c -> c == '/').count();
            if (depth > limits.maxPathDepth()) {
                findings.add("entry nests deeper than " + limits.maxPathDepth()
                        + " directories: " + normalized);
            }

            if (isSymlink(entry)) {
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
     * @return the normalised relative path, or {@code null} when the name is unsafe
     */
    static String normalizeEntryName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return null;
        }
        // Backslashes are not path separators in a zip, but some tools emit them; treat them as one so
        // a Windows-authored traversal cannot slip through.
        String name = rawName.replace('\\', '/');

        if (name.startsWith("/")) {
            return null;
        }
        if (name.length() >= 2 && name.charAt(1) == ':') {
            // Windows drive-qualified path.
            return null;
        }

        List<String> resolved = new ArrayList<>();
        for (String segment : name.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (resolved.isEmpty()) {
                    return null;
                }
                resolved.remove(resolved.size() - 1);
                continue;
            }
            resolved.add(segment);
        }
        return resolved.isEmpty() ? null : String.join("/", resolved);
    }

    /**
     * Detects a symlink entry from its Unix mode bits.
     *
     * @param entry the archive entry
     * @return {@code true} when the entry declares {@code S_IFLNK}
     */
    private static boolean isSymlink(ZipEntry entry) {
        // ZipEntry exposes the external attributes only through the platform-specific field. Java's
        // ZipEntry has no direct accessor, so the check is done via the extra field convention used by
        // zip implementations that preserve Unix modes.
        byte[] extra = entry.getExtra();
        if (extra == null || extra.length < 4) {
            return false;
        }
        try {
            int mode = readUnixMode(extra);
            return (mode & SYMLINK_UNIX_MODE_MASK) == SYMLINK_UNIX_MODE;
        } catch (RuntimeException malformedExtra) {
            // A malformed extra field is not itself proof of a symlink; the other checks still apply.
            return false;
        }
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
            if (tag == 0x000d && size >= 4) {
                // ASi Unix: mode is the first 4 bytes little-endian.
                return (extra[dataStart] & 0xFF)
                        | ((extra[dataStart + 1] & 0xFF) << 8)
                        | ((extra[dataStart + 2] & 0xFF) << 16)
                        | ((extra[dataStart + 3] & 0xFF) << 24);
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

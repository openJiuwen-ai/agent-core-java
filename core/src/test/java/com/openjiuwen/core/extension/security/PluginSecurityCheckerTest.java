package com.openjiuwen.core.extension.security;

import com.openjiuwen.core.extension.testsupport.TestPluginBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link PluginSecurityChecker} and {@link SafeExtractor}.
 *
 * <p>Every case here corresponds to a real attack shape: a traversal entry, an absolute path, a zip
 * bomb, a symlinked artifact. The assertions check both that dangerous artifacts are rejected and that
 * the rejection happens before anything lands on disk.</p>
 */
class PluginSecurityCheckerTest {

    private final PluginSecurityChecker checker = new PluginSecurityChecker();

    @Test
    @DisplayName("accepts a well-formed plugin artifact")
    void acceptsWellFormedArtifact(@TempDir Path dir) throws Exception {
        Path jar = new TestPluginBuilder("com.example.ok", "1.0.0").build(dir);

        SecurityVerdict verdict = checker.inspect(jar);

        assertThat(verdict.isSafe()).isTrue();
        assertThat(verdict.findings()).isEmpty();
    }

    @Test
    @DisplayName("rejects a missing artifact")
    void rejectsMissingArtifact(@TempDir Path dir) {
        SecurityVerdict verdict = checker.inspect(dir.resolve("nope.jar"));

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("does not exist");
    }

    @Test
    @DisplayName("rejects a non-zip file")
    void rejectsNonZip(@TempDir Path dir) throws Exception {
        Path text = dir.resolve("notes.txt");
        Files.writeString(text, "this is not a zip", StandardCharsets.UTF_8);

        SecurityVerdict verdict = checker.inspect(text);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("not a readable zip");
    }

    @Test
    @DisplayName("rejects an entry escaping via parent traversal")
    void rejectsParentTraversal(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("evil.jar");
        writeZip(jar, "../escaped.txt", "payload");

        SecurityVerdict verdict = checker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("escapes the plugin directory");
    }

    @Test
    @DisplayName("rejects an absolute entry path")
    void rejectsAbsolutePath(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("absolute.jar");
        writeZip(jar, "/etc/passwd", "payload");

        SecurityVerdict verdict = checker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("escapes the plugin directory");
    }

    @Test
    @DisplayName("rejects a drive-qualified entry path")
    void rejectsDriveQualifiedPath(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("drive.jar");
        writeZip(jar, "C:/Windows/System32/evil.dll", "payload");

        SecurityVerdict verdict = checker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
    }

    @Test
    @DisplayName("rejects an archive with too many entries")
    void rejectsEntryCountOverLimit(@TempDir Path dir) throws Exception {
        SecurityLimits tight = new SecurityLimits(3, 1024, 4096, 8, 1000.0);
        PluginSecurityChecker strictChecker = new PluginSecurityChecker(tight);

        Path jar = dir.resolve("many.jar");
        try (OutputStream file = Files.newOutputStream(jar);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            for (int index = 0; index < 10; index++) {
                zip.putNextEntry(new ZipEntry("f" + index + ".txt"));
                zip.write(("content" + index).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }

        SecurityVerdict verdict = strictChecker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("more than 3 entries");
    }

    @Test
    @DisplayName("rejects a single entry over the per-entry limit")
    void rejectsOversizedEntry(@TempDir Path dir) throws Exception {
        SecurityLimits tight = new SecurityLimits(100, 64, 4096, 8, 1000.0);
        PluginSecurityChecker strictChecker = new PluginSecurityChecker(tight);

        Path jar = dir.resolve("big.jar");
        writeZip(jar, "big.bin", "x".repeat(1024));

        SecurityVerdict verdict = strictChecker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("exceeds 64 bytes");
    }

    @Test
    @DisplayName("rejects an archive exceeding the total size limit")
    void rejectsTotalSizeOverLimit(@TempDir Path dir) throws Exception {
        SecurityLimits tight = new SecurityLimits(100, 1024, 100, 8, 100000.0);
        PluginSecurityChecker strictChecker = new PluginSecurityChecker(tight);

        Path jar = dir.resolve("total.jar");
        try (OutputStream file = Files.newOutputStream(jar);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            for (int index = 0; index < 5; index++) {
                zip.putNextEntry(new ZipEntry("f" + index + ".txt"));
                zip.write("y".repeat(50).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }

        SecurityVerdict verdict = strictChecker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("expands beyond");
    }

    @Test
    @DisplayName("rejects duplicate entry targets")
    void rejectsDuplicateEntries(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("dup.jar");
        try (OutputStream file = Files.newOutputStream(jar);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            // ZipOutputStream refuses exact duplicates, so normalise-equivalent names are used: the
            // checker collapses "./a.txt" and "a.txt" to the same target.
            zip.putNextEntry(new ZipEntry("a.txt"));
            zip.write("first".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("./a.txt"));
            zip.write("second".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        SecurityVerdict verdict = checker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("duplicate entry target");
    }

    @Test
    @DisplayName("rejects an empty archive")
    void rejectsEmptyArchive(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("empty.jar");
        try (OutputStream file = Files.newOutputStream(jar);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            // No entries at all.
        }

        SecurityVerdict verdict = checker.inspect(jar);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("no entries");
    }

    @Test
    @DisplayName("rejects a symlinked artifact")
    void rejectsSymlinkedArtifact(@TempDir Path dir) throws Exception {
        Path real = dir.resolve("real.jar");
        Files.writeString(real, "content", StandardCharsets.UTF_8);
        Path link = dir.resolve("link.jar");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | IOException unsupported) {
            // Windows without the symlink privilege cannot create one; the case is unreachable there.
            return;
        }

        SecurityVerdict verdict = checker.inspect(link);

        assertThat(verdict.isSafe()).isFalse();
        assertThat(verdict.summary()).contains("symbolic link");
    }

    // ---------------------------------------------------------------- normalisation

    @Test
    @DisplayName("normalises harmless redundant segments")
    void normalisesRedundantSegments() {
        assertThat(PluginSecurityChecker.normalizeEntryName("./a/./b.txt")).contains("a/b.txt");
        assertThat(PluginSecurityChecker.normalizeEntryName("a//b.txt")).contains("a/b.txt");
        assertThat(PluginSecurityChecker.normalizeEntryName("a/b/../c.txt")).contains("a/c.txt");
    }

    @Test
    @DisplayName("rejects traversal that climbs above the root")
    void rejectsClimbingTraversal() {
        assertThat(PluginSecurityChecker.normalizeEntryName("../a.txt")).isEmpty();
        assertThat(PluginSecurityChecker.normalizeEntryName("a/../../b.txt")).isEmpty();
        assertThat(PluginSecurityChecker.normalizeEntryName("a\\..\\..\\b.txt")).isEmpty();
    }

    // ---------------------------------------------------------------- extractor

    @Test
    @DisplayName("extracts a valid artifact below the target directory")
    void extractsValidArtifact(@TempDir Path dir) throws Exception {
        Path jar = new TestPluginBuilder("com.example.extract", "1.0.0")
                .entry("classes/Marker.txt", "hello")
                .build(dir);
        Path target = dir.resolve("out");

        int files = new SafeExtractor().extract(jar, target);

        assertThat(files).isGreaterThanOrEqualTo(2);
        assertThat(target.resolve("META-INF/jiuwen-plugin.yaml")).exists();
        assertThat(target.resolve("classes/Marker.txt")).exists();
    }

    @Test
    @DisplayName("refuses to write an escaping entry even if inspection was skipped")
    void extractorRefusesEscapingEntry(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("escape.jar");
        writeZip(jar, "../../outside.txt", "payload");
        Path target = dir.resolve("out");

        assertThatThrownBy(() -> new SafeExtractor().extract(jar, target))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("escapes");

        // Nothing may have been written above the target.
        assertThat(dir.resolve("outside.txt")).doesNotExist();
        assertThat(dir.resolve("../outside.txt")).doesNotExist();
    }

    @Test
    @DisplayName("enforces the per-entry limit while streaming")
    void extractorEnforcesEntryLimit(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("big.jar");
        writeZip(jar, "big.bin", "z".repeat(2048));
        SecurityLimits tight = new SecurityLimits(100, 128, 4096, 8, 100000.0);
        Path target = dir.resolve("out");

        assertThatThrownBy(() -> new SafeExtractor(tight).extract(jar, target))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("exceeds 128 bytes");
    }

    private static void writeZip(Path jar, String entryName, String content) throws Exception {
        try (OutputStream file = Files.newOutputStream(jar);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}

package com.openjiuwen.core.extension.manifest;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link PluginManifestParser}.
 *
 * <p>Focus areas: the happy path, every required field, and the security-relevant defaults — an absent
 * trust level must never become {@code PLATFORM}.</p>
 */
class PluginManifestParserTest {

    private final PluginManifestParser parser = new PluginManifestParser();

    private static final String VALID = """
            schemaVersion: 1
            plugin:
              id: "com.example.search"
              version: "1.0.0"
              domain: "search"
              requires:
                packages: ["com.example.base"]
                java: "17"
              enable: true
              isBundle: false
              members: []
              extensions:
                - id: "search-tool"
                  runtime: "TOOL"
                  module: "com.example.SearchExtensionFactory"
                  requires: []
            classloader:
              mode: "PARENT_FIRST_WHITELIST"
              whitelist: ["com.openjiuwen.core.extension.", "java."]
            security:
              trustLevel: "PARTNER"
              permissions: ["FILE_READ:./data"]
            """;

    @Test
    @DisplayName("parses a complete descriptor")
    void parsesValidManifest() throws Exception {
        PluginDescriptor descriptor = parser.parse(stream(VALID));

        assertThat(descriptor.id()).isEqualTo("com.example.search");
        assertThat(descriptor.version()).isEqualTo("1.0.0");
        assertThat(descriptor.domain()).isEqualTo("search");
        assertThat(descriptor.requiresPackages()).containsExactly("com.example.base");
        assertThat(descriptor.minJavaVersion()).isEqualTo("17");
        assertThat(descriptor.isEnabled()).isTrue();
        assertThat(descriptor.isBundle()).isFalse();
        assertThat(descriptor.extensions()).hasSize(1);
        assertThat(descriptor.extensions().get(0).module())
                .isEqualTo("com.example.SearchExtensionFactory");
        assertThat(descriptor.classloaderConfig().isParentFirstWhitelist()).isTrue();
        assertThat(descriptor.securityConfig().trustLevel()).isEqualTo("PARTNER");
    }

    @Test
    @DisplayName("defaults trust level to UNTRUSTED when the section is absent")
    void defaultsTrustLevelToUntrusted() throws Exception {
        String manifest = """
                schemaVersion: 1
                plugin:
                  id: "com.example.minimal"
                  version: "0.1"
                  extensions:
                    - id: "main"
                      runtime: "TOOL"
                      module: "com.example.Factory"
                """;

        PluginDescriptor descriptor = parser.parse(stream(manifest));

        // A descriptor that forgets to state its trust posture must not be granted privileges.
        assertThat(descriptor.securityConfig().trustLevel()).isEqualTo("UNTRUSTED");
        assertThat(descriptor.securityConfig().permissions()).isEmpty();
    }

    @Test
    @DisplayName("rejects an unknown schema version")
    void rejectsUnknownSchemaVersion() {
        String manifest = VALID.replace("schemaVersion: 1", "schemaVersion: 99");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("unsupported schema version");
    }

    @Test
    @DisplayName("rejects a missing plugin id")
    void rejectsMissingPluginId() {
        String manifest = VALID.replace("  id: \"com.example.search\"\n", "");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("plugin.id");
    }

    @Test
    @DisplayName("rejects an id containing path traversal")
    void rejectsTraversalInPluginId() {
        String manifest = VALID.replace("com.example.search", "../../etc/evil");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("plugin.id");
    }

    @Test
    @DisplayName("rejects a non-semantic version")
    void rejectsBadVersion() {
        String manifest = VALID.replace("version: \"1.0.0\"", "version: \"latest\"");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("plugin.version");
    }

    @Test
    @DisplayName("rejects duplicate extension ids")
    void rejectsDuplicateExtensionIds() {
        String manifest = """
                schemaVersion: 1
                plugin:
                  id: "com.example.dup"
                  version: "1.0.0"
                  extensions:
                    - id: "search-tool"
                      runtime: "TOOL"
                      module: "com.example.A"
                    - id: "search-tool"
                      runtime: "TOOL"
                      module: "com.example.B"
                """;

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("duplicate extension id");
    }

    @Test
    @DisplayName("rejects a non-qualified extension module")
    void rejectsUnqualifiedModule() {
        String manifest = VALID.replace("com.example.SearchExtensionFactory", "Factory");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("fully-qualified");
    }

    @Test
    @DisplayName("rejects an unknown class loader mode")
    void rejectsUnknownClassLoaderMode() {
        String manifest = VALID.replace("PARENT_FIRST_WHITELIST", "MAGIC_MODE");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("classloader.mode");
    }

    @Test
    @DisplayName("rejects an unknown trust level")
    void rejectsUnknownTrustLevel() {
        String manifest = VALID.replace("\"PARTNER\"", "\"ROOT\"");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("security.trustLevel");
    }

    @Test
    @DisplayName("rejects a bundle with no members")
    void rejectsBundleWithoutMembers() {
        String manifest = VALID.replace("isBundle: false", "isBundle: true");

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("bundle");
    }

    @Test
    @DisplayName("rejects malformed YAML")
    void rejectsMalformedYaml() {
        assertThatThrownBy(() -> parser.parse(stream("plugin: [unclosed")))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("not valid YAML");
    }

    @Test
    @DisplayName("rejects an empty document")
    void rejectsEmptyDocument() {
        assertThatThrownBy(() -> parser.parse(stream("")))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("empty");
    }

    @Test
    @DisplayName("rejects duplicate mapping keys")
    void rejectsDuplicateKeys() {
        String manifest = """
                schemaVersion: 1
                schemaVersion: 1
                plugin:
                  id: "com.example.dup"
                  version: "1.0"
                """;

        assertThatThrownBy(() -> parser.parse(stream(manifest)))
                .isInstanceOf(PluginManifestException.class);
    }

    @Test
    @DisplayName("parses from a file")
    void parsesFromFile(@TempDir Path dir) throws Exception {
        Path manifest = dir.resolve("jiuwen-plugin.yaml");
        java.nio.file.Files.writeString(manifest, VALID, StandardCharsets.UTF_8);

        PluginDescriptor descriptor = parser.parse(manifest);

        assertThat(descriptor.id()).isEqualTo("com.example.search");
    }

    @Test
    @DisplayName("reports a missing file clearly")
    void reportsMissingFile(@TempDir Path dir) {
        Path missing = dir.resolve("absent.yaml");

        assertThatThrownBy(() -> parser.parse(missing))
                .isInstanceOf(PluginManifestException.class)
                .hasMessageContaining("does not exist");
    }

    private static ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}

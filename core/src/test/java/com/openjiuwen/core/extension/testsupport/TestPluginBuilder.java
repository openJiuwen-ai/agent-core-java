package com.openjiuwen.core.extension.testsupport;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds plugin artifacts on disk for tests.
 *
 * <p>Produces a real zip with a real {@code META-INF/jiuwen-plugin.yaml}, because the manager's install
 * path is exactly what these tests need to exercise: security inspection, extraction, manifest parsing
 * and dependency verification all run against genuine bytes rather than mocks.</p>
 */
public final class TestPluginBuilder {

    /** Descriptor path used by the platform. */
    private static final String MANIFEST = "META-INF/jiuwen-plugin.yaml";

    private final String pluginId;
    private final String version;
    private String moduleClass = EchoPlugin.class.getName();
    private String trustLevel = "PARTNER";
    private String requiresPlugins = "[]";
    private boolean includeManifest = true;
    private String manifestOverride;
    private final Map<String, byte[]> entries = new LinkedHashMap<>();

    /**
     * Creates a builder for a plugin id and version.
     *
     * @param pluginId the plugin id
     * @param version  the version
     */
    public TestPluginBuilder(String pluginId, String version) {
        this.pluginId = pluginId;
        this.version = version;
    }

    /**
     * Sets the {@code ExtensionFactory} implementation class named in the descriptor.
     *
     * @param className fully-qualified class name
     * @return this builder
     */
    public TestPluginBuilder moduleClass(String className) {
        this.moduleClass = className;
        return this;
    }

    /**
     * Sets the declared trust level.
     *
     * @param level one of {@code PLATFORM}, {@code PARTNER}, {@code UNTRUSTED}
     * @return this builder
     */
    public TestPluginBuilder trustLevel(String level) {
        this.trustLevel = level;
        return this;
    }

    /**
     * Declares plugin ids this plugin depends on.
     *
     * @param ids required plugin ids
     * @return this builder
     */
    public TestPluginBuilder requires(String... ids) {
        StringBuilder builder = new StringBuilder("[");
        for (int index = 0; index < ids.length; index++) {
            if (index > 0) {
                builder.append(", ");
            }
            builder.append('"').append(ids[index]).append('"');
        }
        this.requiresPlugins = builder.append(']').toString();
        return this;
    }

    /**
     * Omits the descriptor so install can be tested against a malformed artifact.
     *
     * @return this builder
     */
    public TestPluginBuilder withoutManifest() {
        this.includeManifest = false;
        return this;
    }

    /**
     * Replaces the whole descriptor with raw text.
     *
     * @param yaml the descriptor content
     * @return this builder
     */
    public TestPluginBuilder manifestText(String yaml) {
        this.manifestOverride = yaml;
        return this;
    }

    /**
     * Adds an extra file to the artifact.
     *
     * @param name    entry name relative to the archive root
     * @param content file content
     * @return this builder
     */
    public TestPluginBuilder entry(String name, String content) {
        entries.put(name, content.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    /**
     * Adds a raw byte entry, used for path-escape and bomb tests.
     *
     * @param name    entry name
     * @param content raw bytes
     * @return this builder
     */
    public TestPluginBuilder rawEntry(String name, byte[] content) {
        entries.put(name, content);
        return this;
    }

    /**
     * Writes the artifact.
     *
     * @param directory directory to write into, created when absent
     * @return the generated jar path
     * @throws IOException when writing fails
     */
    public Path build(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path jar = directory.resolve(pluginId + "-" + version + ".jar");
        try (OutputStream file = Files.newOutputStream(jar);
             ZipOutputStream zip = new ZipOutputStream(file)) {

            if (includeManifest) {
                String yaml = manifestOverride != null ? manifestOverride : defaultManifest();
                zip.putNextEntry(new ZipEntry(MANIFEST));
                zip.write(yaml.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }

            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }

            // A marker file keeps the archive from being empty when no extra entries were requested.
            if (!includeManifest && entries.isEmpty()) {
                zip.putNextEntry(new ZipEntry("README.txt"));
                zip.write("placeholder".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return jar;
    }

    /**
     * The default descriptor for this builder's configuration.
     *
     * @return YAML text
     */
    public String defaultManifest() {
        return """
                schemaVersion: 1
                plugin:
                  id: "%s"
                  version: "%s"
                  domain: "test"
                  requires:
                    packages: %s
                    java: "17"
                  enable: true
                  isBundle: false
                  members: []
                  extensions:
                    - id: "main"
                      runtime: "TOOL"
                      module: "%s"
                      requires: []
                classloader:
                  mode: "PARENT_FIRST_WHITELIST"
                  whitelist:
                    - "com.openjiuwen.core.extension."
                    - "java."
                    - "org.slf4j."
                security:
                  trustLevel: "%s"
                  permissions: []
                """.formatted(pluginId, version, requiresPlugins, moduleClass, trustLevel);
    }
}

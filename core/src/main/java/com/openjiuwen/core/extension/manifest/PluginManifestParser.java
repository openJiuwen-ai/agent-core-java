package com.openjiuwen.core.extension.manifest;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses {@code META-INF/jiuwen-plugin.yaml} into a {@link PluginDescriptor}.
 *
 * <h2>Validation philosophy</h2>
 *
 * <p>The descriptor is the only thing the platform trusts before running plugin code, so validation is
 * strict and eager: unknown structure, missing required fields, duplicate extension ids and illegal
 * identifiers all fail here rather than surfacing later as a {@code NullPointerException} deep inside
 * the loader. Every message names the offending field path so a plugin author can fix the artifact
 * without reading platform source.</p>
 *
 * <p>YAML is loaded through {@link SafeConstructor}, so an artifact cannot instantiate arbitrary
 * classes through tags. Nesting depth and document size are bounded by {@link LoaderOptions} to keep a
 * hostile descriptor from exhausting the stack or the heap.</p>
 */
public final class PluginManifestParser {

    /** Canonical descriptor path inside a plugin artifact. */
    public static final String MANIFEST_PATH = "META-INF/jiuwen-plugin.yaml";

    /** Schema revisions this parser understands. */
    static final Set<Integer> SUPPORTED_SCHEMA_VERSIONS = Set.of(1);

    /** Plugin ids become directory names, so the character set is deliberately narrow. */
    private static final Pattern PLUGIN_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    /** Loose semantic version shape; the platform does not order versions, only records them. */
    private static final Pattern VERSION = Pattern.compile("[0-9]+(\\.[0-9]+)*(-[A-Za-z0-9.]+)?");

    /** Guards against a descriptor that expands into an unreasonably large object graph. */
    private static final int MAX_CODEPOINTS = 512 * 1024;

    /** Guards against deeply nested YAML. */
    private static final int MAX_NESTING_DEPTH = 32;

    /**
     * Parses a descriptor file from disk.
     *
     * @param manifest the manifest file
     * @return the parsed descriptor
     * @throws PluginManifestException when the file is missing, unreadable or invalid
     */
    public PluginDescriptor parse(Path manifest) throws PluginManifestException {
        if (manifest == null) {
            throw new PluginManifestException(null, MANIFEST_PATH, "manifest path is null");
        }
        if (!Files.isRegularFile(manifest)) {
            throw new PluginManifestException(null, manifest.toString(), "manifest file does not exist");
        }
        try (InputStream input = Files.newInputStream(manifest)) {
            return parse(input);
        } catch (IOException failure) {
            throw new PluginManifestException(null, manifest.toString(),
                    "cannot read manifest", failure);
        }
    }

    /**
     * Parses a descriptor from a stream. The stream is not closed by this method.
     *
     * @param input descriptor content
     * @return the parsed descriptor
     * @throws PluginManifestException when the content is invalid
     */
    public PluginDescriptor parse(InputStream input) throws PluginManifestException {
        if (input == null) {
            throw new PluginManifestException(null, MANIFEST_PATH, "manifest stream is null");
        }
        Object document;
        try {
            document = newYaml().load(input);
        } catch (RuntimeException parseFailure) {
            throw new PluginManifestException(null, MANIFEST_PATH,
                    "not valid YAML: " + parseFailure.getMessage(), parseFailure);
        }
        if (document == null) {
            throw new PluginManifestException(null, MANIFEST_PATH, "manifest is empty");
        }
        Map<String, Object> root = asMap(document, "root");
        return fromMap(root);
    }

    /**
     * Parses a descriptor from an already-loaded YAML map.
     *
     * <p>Exposed so tests and embedding hosts can build descriptors programmatically without touching
     * the filesystem.</p>
     *
     * @param root the top-level mapping
     * @return the parsed descriptor
     * @throws PluginManifestException when the content is invalid
     */
    public PluginDescriptor fromMap(Map<String, Object> root) throws PluginManifestException {
        int schemaVersion = requireInt(root, "schemaVersion");
        if (!SUPPORTED_SCHEMA_VERSIONS.contains(schemaVersion)) {
            throw new PluginManifestException(null, "schemaVersion",
                    "unsupported schema version " + schemaVersion
                            + "; this platform understands " + SUPPORTED_SCHEMA_VERSIONS);
        }

        Map<String, Object> plugin = requireMap(root, "plugin");
        String id = requireString(plugin, "id", "plugin.id");
        if (!PLUGIN_ID.matcher(id).matches()) {
            throw new PluginManifestException(id, "plugin.id",
                    "must match " + PLUGIN_ID.pattern() + ", got '" + id + "'");
        }
        String version = requireString(plugin, "version", "plugin.version");
        if (!VERSION.matcher(version).matches()) {
            throw new PluginManifestException(id, "plugin.version",
                    "must look like a semantic version, got '" + version + "'");
        }
        String domain = optionalString(plugin, "domain", "");
        boolean enabled = optionalBoolean(plugin, "enable", true);
        boolean isBundle = optionalBoolean(plugin, "isBundle", false);
        List<String> members = optionalStringList(plugin, "members", "plugin.members");

        Map<String, Object> requires = optionalMap(plugin, "requires");
        List<String> requiresPackages = optionalStringList(requires, "packages", "plugin.requires.packages");
        String minJava = optionalString(requires, "java", "17");

        List<PluginDescriptor.ExtensionDescriptor> extensions =
                parseExtensions(id, plugin.get("extensions"));

        PluginDescriptor.ClassLoaderConfig classLoaderConfig =
                parseClassLoader(id, optionalMap(root, "classloader"));
        PluginDescriptor.SecurityConfig securityConfig =
                parseSecurity(id, optionalMap(root, "security"));

        if (isBundle && members.isEmpty()) {
            throw new PluginManifestException(id, "plugin.members",
                    "a bundle plugin must list at least one member");
        }

        return new PluginDescriptor(
                id,
                version,
                domain,
                requiresPackages,
                minJava,
                enabled,
                isBundle,
                members,
                extensions,
                classLoaderConfig,
                securityConfig);
    }

    private List<PluginDescriptor.ExtensionDescriptor> parseExtensions(String pluginId, Object raw)
            throws PluginManifestException {
        if (raw == null) {
            return List.of();
        }
        List<Object> entries = asList(raw, "plugin.extensions");
        List<PluginDescriptor.ExtensionDescriptor> extensions = new ArrayList<>(entries.size());
        Set<String> seenIds = new LinkedHashSet<>();
        for (int index = 0; index < entries.size(); index++) {
            String path = "plugin.extensions[" + index + "]";
            Map<String, Object> entry = asMap(entries.get(index), path);
            String extensionId = requireString(entry, "id", path + ".id");
            if (!seenIds.add(extensionId)) {
                throw new PluginManifestException(pluginId, path + ".id",
                        "duplicate extension id '" + extensionId + "'");
            }
            String runtime = requireString(entry, "runtime", path + ".runtime");
            String module = requireString(entry, "module", path + ".module");
            if (!module.contains(".")) {
                throw new PluginManifestException(pluginId, path + ".module",
                        "must be a fully-qualified class name, got '" + module + "'");
            }
            List<String> requires = optionalStringList(entry, "requires", path + ".requires");
            extensions.add(new PluginDescriptor.ExtensionDescriptor(extensionId, runtime, module, requires));
        }
        return List.copyOf(extensions);
    }

    private PluginDescriptor.ClassLoaderConfig parseClassLoader(String pluginId, Map<String, Object> node)
            throws PluginManifestException {
        String mode = optionalString(node, "mode", PluginDescriptor.ClassLoaderConfig.PARENT_FIRST_WHITELIST);
        if (!PluginDescriptor.ClassLoaderConfig.PARENT_FIRST_WHITELIST.equals(mode)
                && !PluginDescriptor.ClassLoaderConfig.CHILD_FIRST.equals(mode)) {
            throw new PluginManifestException(pluginId, "classloader.mode",
                    "must be " + PluginDescriptor.ClassLoaderConfig.PARENT_FIRST_WHITELIST
                            + " or " + PluginDescriptor.ClassLoaderConfig.CHILD_FIRST + ", got '" + mode + "'");
        }
        return new PluginDescriptor.ClassLoaderConfig(
                mode, optionalStringList(node, "whitelist", "classloader.whitelist"));
    }

    private PluginDescriptor.SecurityConfig parseSecurity(String pluginId, Map<String, Object> node)
            throws PluginManifestException {
        String trustLevel = optionalString(node, "trustLevel", "UNTRUSTED");
        if (!"PLATFORM".equals(trustLevel) && !"PARTNER".equals(trustLevel) && !"UNTRUSTED".equals(trustLevel)) {
            throw new PluginManifestException(pluginId, "security.trustLevel",
                    "must be PLATFORM, PARTNER or UNTRUSTED, got '" + trustLevel + "'");
        }
        // An absent trust level defaults to UNTRUSTED: a descriptor that forgets to declare its trust
        // posture must not be silently granted platform privileges.
        return new PluginDescriptor.SecurityConfig(
                trustLevel, optionalStringList(node, "permissions", "security.permissions"));
    }

    private static Yaml newYaml() {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(MAX_CODEPOINTS);
        options.setNestingDepthLimit(MAX_NESTING_DEPTH);
        options.setAllowDuplicateKeys(false);
        return new Yaml(new SafeConstructor(options));
    }

    // ---------------------------------------------------------------- typed accessors

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String path) throws PluginManifestException {
        if (!(value instanceof Map<?, ?> map)) {
            throw new PluginManifestException(null, path, "expected a mapping, got "
                    + describe(value));
        }
        for (Object key : map.keySet()) {
            if (!(key instanceof String)) {
                throw new PluginManifestException(null, path, "mapping keys must be strings, found "
                        + describe(key));
            }
        }
        return (Map<String, Object>) map;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object value, String path) throws PluginManifestException {
        if (!(value instanceof List<?> list)) {
            throw new PluginManifestException(null, path, "expected a sequence, got " + describe(value));
        }
        return (List<Object>) list;
    }

    private static Map<String, Object> requireMap(Map<String, Object> parent, String key)
            throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            throw new PluginManifestException(null, key, "required section is missing");
        }
        return asMap(value, key);
    }

    private static Map<String, Object> optionalMap(Map<String, Object> parent, String key)
            throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            return Map.of();
        }
        return asMap(value, key);
    }

    private static String requireString(Map<String, Object> parent, String key, String path)
            throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            throw new PluginManifestException(null, path, "required field is missing");
        }
        if (!(value instanceof String text)) {
            throw new PluginManifestException(null, path, "expected a string, got " + describe(value));
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            throw new PluginManifestException(null, path, "must not be blank");
        }
        return trimmed;
    }

    private static String optionalString(Map<String, Object> parent, String key, String fallback)
            throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof String text)) {
            throw new PluginManifestException(null, key, "expected a string, got " + describe(value));
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    private static boolean optionalBoolean(Map<String, Object> parent, String key, boolean fallback)
            throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text) {
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
        }
        throw new PluginManifestException(null, key, "expected a boolean, got " + describe(value));
    }

    private static int requireInt(Map<String, Object> parent, String key) throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            throw new PluginManifestException(null, key, "required field is missing");
        }
        if (value instanceof Integer number) {
            return number;
        }
        if (value instanceof Number number) {
            // A fractional number must be rejected rather than silently truncated: 1.9 is not 1.
            if (number instanceof Double || number instanceof Float
                    || number instanceof java.math.BigDecimal) {
                double asDouble = number.doubleValue();
                if (asDouble != Math.rint(asDouble)
                        || asDouble < Integer.MIN_VALUE || asDouble > Integer.MAX_VALUE) {
                    throw new PluginManifestException(null, key,
                            "expected an integer, got " + describe(value));
                }
            }
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException malformed) {
                throw new PluginManifestException(null, key, "expected an integer, got '" + text + "'");
            }
        }
        throw new PluginManifestException(null, key, "expected an integer, got " + describe(value));
    }

    private static List<String> optionalStringList(Map<String, Object> parent, String key, String path)
            throws PluginManifestException {
        Object value = parent.get(key);
        if (value == null) {
            return List.of();
        }
        List<Object> entries = asList(value, path);
        List<String> result = new ArrayList<>(entries.size());
        for (Object entry : entries) {
            if (!(entry instanceof String text)) {
                throw new PluginManifestException(null, path + "[]", "expected a string, got "
                        + describe(entry));
            }
            String trimmed = text.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return List.copyOf(result);
    }

    private static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        return value.getClass().getSimpleName() + " (" + value + ")";
    }
}

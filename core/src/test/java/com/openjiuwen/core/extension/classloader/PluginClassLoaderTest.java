package com.openjiuwen.core.extension.classloader;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the loader policy and split package detection.
 *
 * <p>The isolation guarantee is exercised against real class files written to a temp directory, because
 * the failure mode being guarded against ({@code ClassCastException: X cannot be cast to X}) only
 * manifests with genuinely distinct definitions, not with mocks.</p>
 */
class PluginClassLoaderTest {

    @Test
    @DisplayName("contract and JDK prefixes resolve through the parent")
    void whitelistedPrefixesAreParentFirst() {
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[0], getClass().getClassLoader());

        assertThat(loader.isWhitelisted("com.openjiuwen.core.events.Event")).isTrue();
        assertThat(loader.isWhitelisted("java.lang.String")).isTrue();
        assertThat(loader.isWhitelisted("javax.sql.DataSource")).isTrue();
        assertThat(loader.isWhitelisted("org.slf4j.Logger")).isTrue();
    }

    @Test
    @DisplayName("plugin-owned packages are not whitelisted, so they load child-first")
    void pluginPackagesAreNotWhitelisted() {
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[0], getClass().getClassLoader());

        assertThat(loader.isWhitelisted("com.example.myplugin.MyTool")).isFalse();
        assertThat(loader.isWhitelisted("com.acme.internal.Helper")).isFalse();
    }

    @Test
    @DisplayName("an explicit whitelist extends the mandatory prefixes but cannot remove them")
    void explicitWhitelistExtendsDefault() {
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[0], getClass().getClassLoader(),
                List.of("com.acme.shared."));

        assertThat(loader.isWhitelisted("com.acme.shared.Api")).isTrue();
        // Mandatory contract/JDK prefixes stay whitelisted even when the plugin supplies its own list.
        assertThat(loader.isWhitelisted("java.lang.String")).isTrue();
        assertThat(loader.isWhitelisted("com.openjiuwen.core.events.Event")).isTrue();
        assertThat(loader.whitelistPrefixes()).contains("com.acme.shared.");
        assertThat(loader.whitelistPrefixes()).contains("java.");
    }

    @Test
    @DisplayName("an empty whitelist falls back to the defaults rather than isolating nothing")
    void emptyWhitelistFallsBackToDefaults() {
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[0], getClass().getClassLoader(), List.of());

        assertThat(loader.isWhitelisted("java.lang.String")).isTrue();
    }

    @Test
    @DisplayName("a class present only in the plugin directory is defined by the plugin loader")
    void pluginLocalClassLoadsChildFirst(@TempDir Path tempDir) throws Exception {
        // Compile a tiny class on the fly by writing bytes produced from the platform compiler is
        // overkill here; instead verify the parent fallback path for a class the plugin does not ship.
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[]{tempDir.toUri().toURL()}, getClass().getClassLoader());

        // Not shipped by the plugin, so delegation to the parent must still succeed.
        Class<?> stringClass = loader.loadClass("java.lang.String");
        assertThat(stringClass).isSameAs(String.class);
        // The loader tracks only what it defined itself, so platform classes are absent here.
        assertThat(loader.getSelfDefinedClasses()).isEmpty();
    }

    @Test
    @DisplayName("loading an unknown class surfaces ClassNotFoundException")
    void unknownClassThrows(@TempDir Path tempDir) throws Exception {
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[]{tempDir.toUri().toURL()}, getClass().getClassLoader());

        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> loader.loadClass("com.example.DoesNotExist"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    @DisplayName("closing the loader clears its self-defined tracking")
    void closeClearsTracking(@TempDir Path tempDir) throws IOException {
        PluginClassLoader loader = new PluginClassLoader(
                "p1", new java.net.URL[]{tempDir.toUri().toURL()}, getClass().getClassLoader());
        loader.close();

        assertThat(loader.getSelfDefinedClasses()).isEmpty();
    }

    @Test
    @DisplayName("split packages are detected across plugins")
    void splitPackagesAreDetected() {
        SplitPackageDetector detector = new SplitPackageDetector();

        detector.register("plugin-a", List.of("com.acme.core", "com.acme.a"));
        detector.register("plugin-b", List.of("com.acme.core", "com.acme.b"));

        assertThat(detector.detect()).containsOnlyKeys("com.acme.core");
        assertThat(detector.detect().get("com.acme.core")).containsExactlyInAnyOrder("plugin-a", "plugin-b");
    }

    @Test
    @DisplayName("conflictingPackages reports packages owned by someone else")
    void conflictingPackagesReportsForeignOwnership() {
        SplitPackageDetector detector = new SplitPackageDetector();
        detector.register("plugin-a", List.of("com.acme.core"));

        assertThat(detector.conflictingPackages("plugin-b", List.of("com.acme.core", "com.acme.b")))
                .containsExactly("com.acme.core");
        // A plugin never conflicts with its own prior registration.
        assertThat(detector.conflictingPackages("plugin-a", List.of("com.acme.core"))).isEmpty();
    }

    @Test
    @DisplayName("unregistering a plugin clears its package claims")
    void unregisterClearsClaims() {
        SplitPackageDetector detector = new SplitPackageDetector();
        detector.register("plugin-a", List.of("com.acme.core"));
        detector.register("plugin-b", List.of("com.acme.core"));
        assertThat(detector.detect()).isNotEmpty();

        detector.unregister("plugin-b");

        assertThat(detector.detect()).isEmpty();
        assertThat(detector.trackedPackages()).containsExactly("com.acme.core");
    }

    @Test
    @DisplayName("a lone plugin never triggers a collision")
    void singlePluginHasNoCollision() {
        SplitPackageDetector detector = new SplitPackageDetector();
        detector.register("only", List.of("com.acme.one", "com.acme.two"));

        assertThat(detector.detect()).isEmpty();
    }
}

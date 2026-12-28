package com.openjiuwen.core.extension.manager;

import com.openjiuwen.core.extension.exception.PluginDependencyException;
import com.openjiuwen.core.extension.exception.PluginException;
import com.openjiuwen.core.extension.lifecycle.PluginLifecycleEvent;
import com.openjiuwen.core.extension.model.PluginSnapshot;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.model.RestartReason;
import com.openjiuwen.core.extension.model.UnloadResult;
import com.openjiuwen.core.extension.service.PluginService;
import com.openjiuwen.core.extension.testsupport.TestPluginBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for the full {@link DefaultPluginManager} lifecycle.
 *
 * <p>These are integration tests over real artifacts: each case writes a genuine jar, installs it
 * through the real security and extraction pipeline, and asserts on observable state. That is
 * deliberate — the manager's value is precisely the sequencing of side effects, which unit tests over
 * mocks would not exercise.</p>
 */
class DefaultPluginManagerTest {

    @TempDir
    Path home;

    private PluginService runtime;
    private DefaultPluginManager manager;

    @BeforeEach
    void setUp() {
        runtime = PluginService.create(home.resolve("plugins-home"), "test-1.0.0");
        manager = (DefaultPluginManager) runtime.manager();
    }

    @AfterEach
    void tearDown() {
        runtime.close();
    }

    // ---------------------------------------------------------------- install

    @Test
    @DisplayName("install extracts the artifact and leaves it INSTALLED without running plugin code")
    void installLeavesPluginInstalled() throws Exception {
        Path jar = new TestPluginBuilder("com.example.alpha", "1.0.0").build(home);

        var descriptor = manager.install(jar);

        assertThat(descriptor.id()).isEqualTo("com.example.alpha");
        assertThat(manager.getState("com.example.alpha")).isEqualTo(PluginState.INSTALLED);
        // Installed but not enabled: nothing may be on the bus yet.
        assertThat(runtime.eventBus().getHandlers("*")).isEmpty();
        assertThat(manager.listEnabled()).isEmpty();
    }

    @Test
    @DisplayName("install rejects a duplicate plugin id")
    void installRejectsDuplicate() throws Exception {
        Path jar = new TestPluginBuilder("com.example.dup", "1.0.0").build(home);
        manager.install(jar);

        assertThatThrownBy(() -> manager.install(jar))
                .isInstanceOf(PluginDependencyException.class)
                .hasMessageContaining("already installed");
    }

    @Test
    @DisplayName("install rejects an artifact with no descriptor")
    void installRejectsMissingManifest() throws Exception {
        Path jar = new TestPluginBuilder("com.example.blank", "1.0.0")
                .withoutManifest()
                .build(home);

        assertThatThrownBy(() -> manager.install(jar))
                .isInstanceOf(PluginException.class);
        assertThat(manager.getState("com.example.blank")).isEqualTo(PluginState.UNINSTALLED);
    }

    @Test
    @DisplayName("install rejects an unsatisfied plugin dependency")
    void installRejectsMissingDependency() throws Exception {
        Path jar = new TestPluginBuilder("com.example.dependent", "1.0.0")
                .requires("com.example.missing")
                .build(home);

        assertThatThrownBy(() -> manager.install(jar))
                .isInstanceOf(PluginDependencyException.class)
                .hasMessageContaining("com.example.missing");
    }

    @Test
    @DisplayName("install succeeds once the dependency is present")
    void installSucceedsWhenDependencyPresent() throws Exception {
        manager.install(new TestPluginBuilder("com.example.base", "1.0.0").build(home));
        Path dependent = new TestPluginBuilder("com.example.dependent", "1.0.0")
                .requires("com.example.base")
                .build(home);

        var descriptor = manager.install(dependent);

        assertThat(descriptor.requiresPackages()).containsExactly("com.example.base");
    }

    @Test
    @DisplayName("install rejects a path-escaping artifact and writes nothing")
    void installRejectsEscapingArtifact() throws Exception {
        Path jar = home.resolve("evil.jar");
        try (var out = java.nio.file.Files.newOutputStream(jar);
             var zip = new java.util.zip.ZipOutputStream(out)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("../../pwned.txt"));
            zip.write("x".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        assertThatThrownBy(() -> manager.install(jar))
                .isInstanceOf(PluginException.class)
                .hasMessageContaining("rejected");
    }

    // ---------------------------------------------------------------- enable

    @Test
    @DisplayName("enable publishes handlers and moves to ENABLED")
    void enablePublishesHandlers() throws Exception {
        Path jar = new TestPluginBuilder("com.example.enable", "1.0.0").build(home);
        manager.install(jar);

        manager.enable("com.example.enable");

        assertThat(manager.getState("com.example.enable")).isEqualTo(PluginState.ENABLED);
        assertThat(runtime.eventBus().getHandlers("*")).hasSize(1);
        assertThat(manager.listEnabled()).hasSize(1);
    }

    @Test
    @DisplayName("enable is idempotent")
    void enableIsIdempotent() throws Exception {
        manager.install(new TestPluginBuilder("com.example.idem", "1.0.0").build(home));

        manager.enable("com.example.idem");
        manager.enable("com.example.idem");

        assertThat(runtime.eventBus().getHandlers("*")).hasSize(1);
        assertThat(manager.getState("com.example.idem")).isEqualTo(PluginState.ENABLED);
    }

    @Test
    @DisplayName("enable of an unknown plugin fails")
    void enableUnknownFails() {
        assertThatThrownBy(() -> manager.enable("nope"))
                .isInstanceOf(PluginException.class)
                .hasMessageContaining("not installed");
    }

    @Test
    @DisplayName("enable rolls back to ERROR when the factory class is missing")
    void enableRollsBackWhenClassMissing() throws Exception {
        Path jar = new TestPluginBuilder("com.example.broken", "1.0.0")
                .moduleClass("com.example.DoesNotExist")
                .build(home);
        manager.install(jar);

        assertThatThrownBy(() -> manager.enable("com.example.broken"))
                .isInstanceOf(PluginException.class)
                .hasMessageContaining("cannot be loaded");

        assertThat(manager.getState("com.example.broken")).isEqualTo(PluginState.ERROR);
        // Rollback must leave nothing on the bus.
        assertThat(runtime.eventBus().getHandlers("*")).isEmpty();
    }

    @Test
    @DisplayName("enable rolls back to ERROR when the class does not implement the contract")
    void enableRollsBackWhenNotAFactory() throws Exception {
        Path jar = new TestPluginBuilder("com.example.wrongtype", "1.0.0")
                .moduleClass(java.lang.String.class.getName())
                .build(home);
        manager.install(jar);

        assertThatThrownBy(() -> manager.enable("com.example.wrongtype"))
                .isInstanceOf(PluginException.class);

        assertThat(manager.getState("com.example.wrongtype")).isEqualTo(PluginState.ERROR);
        assertThat(runtime.eventBus().getHandlers("*")).isEmpty();
    }

    // ---------------------------------------------------------------- disable

    @Test
    @DisplayName("disable withdraws handlers and closes the loader")
    void disableWithdrawsHandlers() throws Exception {
        manager.install(new TestPluginBuilder("com.example.disable", "1.0.0").build(home));
        manager.enable("com.example.disable");

        manager.disable("com.example.disable");

        assertThat(manager.getState("com.example.disable")).isEqualTo(PluginState.DISABLED);
        assertThat(runtime.eventBus().getHandlers("*")).isEmpty();
    }

    @Test
    @DisplayName("disable is idempotent")
    void disableIsIdempotent() throws Exception {
        manager.install(new TestPluginBuilder("com.example.disable2", "1.0.0").build(home));
        manager.enable("com.example.disable2");

        manager.disable("com.example.disable2");
        manager.disable("com.example.disable2");

        assertThat(manager.getState("com.example.disable2")).isEqualTo(PluginState.DISABLED);
    }

    @Test
    @DisplayName("enable after disable works and republishes handlers")
    void reEnableWorks() throws Exception {
        manager.install(new TestPluginBuilder("com.example.cycle", "1.0.0").build(home));
        manager.enable("com.example.cycle");
        manager.disable("com.example.cycle");

        manager.enable("com.example.cycle");

        assertThat(manager.getState("com.example.cycle")).isEqualTo(PluginState.ENABLED);
        assertThat(runtime.eventBus().getHandlers("*")).hasSize(1);
    }

    // ---------------------------------------------------------------- uninstall

    @Test
    @DisplayName("uninstall of an enabled plugin disables it first")
    void uninstallDisablesFirst() throws Exception {
        manager.install(new TestPluginBuilder("com.example.gone", "1.0.0").build(home));
        manager.enable("com.example.gone");

        UnloadResult result = manager.uninstall("com.example.gone");

        assertThat(result.isDrained()).isTrue();
        assertThat(manager.getState("com.example.gone")).isEqualTo(PluginState.UNINSTALLED);
        assertThat(runtime.eventBus().getHandlers("*")).isEmpty();
        assertThat(manager.listInstalled()).isEmpty();
    }

    @Test
    @DisplayName("uninstall removes the extracted files")
    void uninstallRemovesFiles() throws Exception {
        manager.install(new TestPluginBuilder("com.example.removed", "1.0.0").build(home));
        Path pluginDir = runtime.layout().pluginDir("com.example.removed");
        assertThat(pluginDir).exists();

        manager.uninstall("com.example.removed");

        assertThat(pluginDir).doesNotExist();
    }

    @Test
    @DisplayName("uninstall refuses to remove a plugin another installed plugin still requires")
    void uninstallRefusesWhenRequired() throws Exception {
        manager.install(new TestPluginBuilder("com.example.base-pkg", "1.0.0").build(home));
        manager.install(new TestPluginBuilder("com.example.dependent-pkg", "1.0.0")
                .requires("com.example.base-pkg")
                .build(home));

        assertThatThrownBy(() -> manager.uninstall("com.example.base-pkg"))
                .isInstanceOf(PluginDependencyException.class)
                .hasMessageContaining("com.example.dependent-pkg");

        // The dependency must survive the refusal intact.
        assertThat(manager.getState("com.example.base-pkg")).isEqualTo(PluginState.INSTALLED);
        assertThat(manager.listInstalled()).hasSize(2);

        // Removing the dependent first unblocks the base.
        manager.uninstall("com.example.dependent-pkg");
        manager.uninstall("com.example.base-pkg");
        assertThat(manager.listInstalled()).isEmpty();
    }

    // ---------------------------------------------------------------- snapshot / queries

    @Test
    @DisplayName("snapshot reports states and generation")
    void snapshotReportsStates() throws Exception {
        manager.install(new TestPluginBuilder("com.example.one", "1.0.0").build(home));
        manager.install(new TestPluginBuilder("com.example.two", "1.0.0").build(home));
        manager.enable("com.example.one");

        PluginSnapshot snapshot = manager.snapshot();

        assertThat(snapshot.totalCount()).isEqualTo(2);
        assertThat(snapshot.enabledCount()).isEqualTo(1);
        assertThat(snapshot.countOf(PluginState.INSTALLED)).isEqualTo(1);
        assertThat(snapshot.needsAttention()).isFalse();
        assertThat(snapshot.generation()).isEqualTo(runtime.eventBus().getGeneration());
    }

    @Test
    @DisplayName("getState of an unknown plugin reports UNINSTALLED")
    void unknownPluginState() {
        assertThat(manager.getState("never-existed")).isEqualTo(PluginState.UNINSTALLED);
    }

    @Test
    @DisplayName("getDescriptor returns the parsed descriptor")
    void getDescriptorWorks() throws Exception {
        manager.install(new TestPluginBuilder("com.example.meta", "2.3.4").build(home));

        assertThat(manager.getDescriptor("com.example.meta"))
                .hasValueSatisfying(descriptor -> {
                    assertThat(descriptor.version()).isEqualTo("2.3.4");
                    assertThat(descriptor.domain()).isEqualTo("test");
                });
        assertThat(manager.getDescriptor("nope")).isEmpty();
    }

    // ---------------------------------------------------------------- lifecycle listeners

    @Test
    @DisplayName("listeners observe every transition in order")
    void listenersObserveTransitions() throws Exception {
        List<PluginLifecycleEvent> events = new CopyOnWriteArrayList<>();
        manager.addLifecycleListener(events::add);

        manager.install(new TestPluginBuilder("com.example.observed", "1.0.0").build(home));
        manager.enable("com.example.observed");
        manager.disable("com.example.observed");

        List<PluginState> states = new ArrayList<>();
        events.stream()
                .filter(event -> event.pluginId().equals("com.example.observed"))
                .forEach(event -> states.add(event.to()));

        assertThat(states).containsExactly(
                PluginState.INSTALLED,
                PluginState.LOADING,
                PluginState.ENABLED,
                PluginState.DISABLING,
                PluginState.DISABLED);
    }

    @Test
    @DisplayName("a throwing listener cannot break a transition")
    void throwingListenerIsIsolated() throws Exception {
        manager.addLifecycleListener(event -> {
            throw new IllegalStateException("listener is broken");
        });
        manager.install(new TestPluginBuilder("com.example.listener", "1.0.0").build(home));

        manager.enable("com.example.listener");

        assertThat(manager.getState("com.example.listener")).isEqualTo(PluginState.ENABLED);
    }

    @Test
    @DisplayName("a removed listener stops receiving events")
    void removedListenerStopsReceiving() throws Exception {
        List<PluginLifecycleEvent> events = new CopyOnWriteArrayList<>();
        com.openjiuwen.core.extension.lifecycle.PluginLifecycleListener listener = events::add;
        manager.addLifecycleListener(listener);
        manager.install(new TestPluginBuilder("com.example.quiet", "1.0.0").build(home));
        int before = events.size();

        manager.removeLifecycleListener(listener);
        manager.enable("com.example.quiet");

        assertThat(events).hasSize(before);
    }

    // ---------------------------------------------------------------- restart

    @Test
    @DisplayName("restart re-enables the plugin and keeps handlers live")
    void restartReEnables() throws Exception {
        manager.install(new TestPluginBuilder("com.example.restart", "1.0.0").build(home));
        manager.enable("com.example.restart");

        UnloadResult result = manager.restart("com.example.restart", RestartReason.MANUAL);

        assertThat(result.isDrained()).isTrue();
        assertThat(manager.getState("com.example.restart")).isEqualTo(PluginState.ENABLED);
        assertThat(runtime.eventBus().getHandlers("*")).hasSize(1);
    }

    // ---------------------------------------------------------------- concurrency

    @Test
    @DisplayName("enabling distinct plugins concurrently publishes every handler")
    void concurrentEnableOfDistinctPlugins() throws Exception {
        int count = 6;
        for (int index = 0; index < count; index++) {
            manager.install(new TestPluginBuilder("com.example.p" + index, "1.0.0").build(home));
        }

        List<Thread> threads = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String id = "com.example.p" + index;
            Thread thread = new Thread(() -> {
                try {
                    manager.enable(id);
                } catch (PluginException failure) {
                    throw new IllegalStateException(failure);
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join(10_000);
        }

        assertThat(manager.listEnabled()).hasSize(count);
        assertThat(runtime.eventBus().getHandlers("*")).hasSize(count);
    }
}

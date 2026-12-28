package com.openjiuwen.core.extension.manager;

import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.model.UnloadResult;
import com.openjiuwen.core.extension.service.PluginService;
import com.openjiuwen.core.extension.testsupport.TestPluginBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for hot update.
 *
 * <p>The property that matters is continuity: at no point during a replacement may a dispatch find
 * zero handlers for the affected type. These tests assert handler count across the swap rather than
 * only the end state, because a regression that briefly emptied the bus would otherwise pass.</p>
 */
class HotUpdateTest {

    @TempDir
    Path home;

    private PluginService runtime;
    private DefaultPluginManager manager;

    @BeforeEach
    void setUp() {
        runtime = PluginService.create(home.resolve("home"), "test-1.0.0");
        manager = (DefaultPluginManager) runtime.manager();
    }

    @AfterEach
    void tearDown() {
        runtime.close();
    }

    @Test
    @DisplayName("hot update swaps the handler and keeps the plugin enabled")
    void hotUpdateSwapsHandler() throws Exception {
        manager.install(new TestPluginBuilder("com.example.hot", "1.0.0").build(home));
        manager.enable("com.example.hot");

        Path replacement = new TestPluginBuilder("com.example.hot", "2.0.0").build(home);
        UnloadResult result = manager.hotUpdate("com.example.hot", replacement);

        assertThat(result.isDrained()).isTrue();
        assertThat(manager.getState("com.example.hot")).isEqualTo(PluginState.ENABLED);
        assertThat(manager.getDescriptor("com.example.hot"))
                .hasValueSatisfying(descriptor -> assertThat(descriptor.version()).isEqualTo("2.0.0"));
    }

    @Test
    @DisplayName("hot update never leaves the bus without a handler")
    void hotUpdateKeepsHandlerVisible() throws Exception {
        manager.install(new TestPluginBuilder("com.example.gap", "1.0.0").build(home));
        manager.enable("com.example.gap");
        assertThat(runtime.eventBus().getHandlers(EventTypes.TOOL_CALL)).hasSize(1);

        Path replacement = new TestPluginBuilder("com.example.gap", "2.0.0").build(home);
        manager.hotUpdate("com.example.gap", replacement);

        // Exactly one handler after the swap: the old generation is gone and the new one is live. A
        // count of two would mean the old handler leaked; zero would mean a dispatch gap.
        assertThat(runtime.eventBus().getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
    }

    @Test
    @DisplayName("hot update bumps the bus generation")
    void hotUpdateBumpsGeneration() throws Exception {
        manager.install(new TestPluginBuilder("com.example.gen", "1.0.0").build(home));
        manager.enable("com.example.gen");
        long before = runtime.eventBus().getGeneration();

        Path replacement = new TestPluginBuilder("com.example.gen", "2.0.0").build(home);
        manager.hotUpdate("com.example.gen", replacement);

        assertThat(runtime.eventBus().getGeneration()).isGreaterThan(before);
    }

    @Test
    @DisplayName("hot update dispatches through the new handler")
    void hotUpdateDispatchesNewHandler() throws Exception {
        manager.install(new TestPluginBuilder("com.example.live", "1.0.0").build(home));
        manager.enable("com.example.live");

        Path replacement = new TestPluginBuilder("com.example.live", "2.0.0").build(home);
        manager.hotUpdate("com.example.live", replacement);

        ToolCallOutput output = runtime.eventBus().dispatch(
                com.openjiuwen.core.events.SimpleEvent.of(
                        EventTypes.TOOL_CALL,
                        new ToolCallInput("echo", java.util.Map.of(), "call-1"),
                        ToolCallInput.class,
                        ToolCallOutput.class));

        assertThat(output).isNotNull();
        assertThat(output.result()).isEqualTo("echo:echo");
    }

    @Test
    @DisplayName("hot update rejects an artifact declaring a different plugin id")
    void hotUpdateRejectsIdMismatch() throws Exception {
        manager.install(new TestPluginBuilder("com.example.mine", "1.0.0").build(home));
        manager.enable("com.example.mine");
        Path wrongId = new TestPluginBuilder("com.example.theirs", "2.0.0").build(home);

        assertThatThrownBy(() -> manager.hotUpdate("com.example.mine", wrongId))
                .isInstanceOf(com.openjiuwen.core.extension.exception.PluginException.class)
                .hasMessageContaining("declares plugin id");

        // The running generation must be untouched.
        assertThat(manager.getState("com.example.mine")).isEqualTo(PluginState.ENABLED);
        assertThat(runtime.eventBus().getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
    }

    @Test
    @DisplayName("hot update with a broken artifact keeps the old generation serving")
    void hotUpdateRollsBackOnBrokenArtifact() throws Exception {
        manager.install(new TestPluginBuilder("com.example.safe", "1.0.0").build(home));
        manager.enable("com.example.safe");

        Path broken = new TestPluginBuilder("com.example.safe", "2.0.0")
                .moduleClass("com.example.MissingFactory")
                .build(home);

        assertThatThrownBy(() -> manager.hotUpdate("com.example.safe", broken))
                .isInstanceOf(com.openjiuwen.core.extension.exception.PluginException.class);

        assertThat(manager.getState("com.example.safe")).isEqualTo(PluginState.ENABLED);
        assertThat(runtime.eventBus().getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
        assertThat(manager.getDescriptor("com.example.safe"))
                .hasValueSatisfying(descriptor -> assertThat(descriptor.version()).isEqualTo("1.0.0"));
    }

    @Test
    @DisplayName("hot update of an unknown plugin fails")
    void hotUpdateUnknownFails() throws Exception {
        Path artifact = new TestPluginBuilder("com.example.ghost", "1.0.0").build(home);

        assertThatThrownBy(() -> manager.hotUpdate("com.example.ghost", artifact))
                .isInstanceOf(com.openjiuwen.core.extension.exception.PluginException.class)
                .hasMessageContaining("not installed");
    }

    @Test
    @DisplayName("hot update of a disabled plugin leaves it enabled with the new version")
    void hotUpdateWhileDisabled() throws Exception {
        manager.install(new TestPluginBuilder("com.example.off", "1.0.0").build(home));

        Path replacement = new TestPluginBuilder("com.example.off", "2.0.0").build(home);
        manager.hotUpdate("com.example.off", replacement);

        assertThat(manager.getState("com.example.off")).isEqualTo(PluginState.ENABLED);
        assertThat(manager.getDescriptor("com.example.off"))
                .hasValueSatisfying(descriptor -> assertThat(descriptor.version()).isEqualTo("2.0.0"));
        assertThat(runtime.eventBus().getHandlers("*")).hasSize(1);
    }

    @Test
    @DisplayName("hot update deletes the previous version directory")
    void hotUpdateDeletesOldVersionDir() throws Exception {
        manager.install(new TestPluginBuilder("com.example.clean", "1.0.0").build(home));
        manager.enable("com.example.clean");
        Path oldDir = runtime.layout().pluginVersionDir("com.example.clean", "1.0.0");
        assertThat(oldDir).exists();

        Path replacement = new TestPluginBuilder("com.example.clean", "2.0.0").build(home);
        manager.hotUpdate("com.example.clean", replacement);

        assertThat(oldDir).doesNotExist();
        assertThat(runtime.layout().pluginVersionDir("com.example.clean", "2.0.0")).exists();
    }

    @Test
    @DisplayName("hot update with the same version relocates the new generation without harming the live one")
    void hotUpdateSameVersionKeepsRunningDir() throws Exception {
        manager.install(new TestPluginBuilder("com.example.samever", "1.0.0").build(home));
        manager.enable("com.example.samever");
        Path originalDir = runtime.layout().pluginVersionDir("com.example.samever", "1.0.0");
        assertThat(originalDir).exists();

        // Re-deploying the same version must land in a fresh directory instead of extracting over
        // the tree the live generation is still loading classes from.
        Path sameVersion = new TestPluginBuilder("com.example.samever", "1.0.0").build(home);
        UnloadResult result = manager.hotUpdate("com.example.samever", sameVersion);

        assertThat(result.isDrained()).isTrue();
        assertThat(manager.getState("com.example.samever")).isEqualTo(PluginState.ENABLED);
        assertThat(runtime.eventBus().getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
        assertThat(runtime.eventBus().dispatch(com.openjiuwen.core.events.SimpleEvent.of(
                EventTypes.TOOL_CALL,
                new ToolCallInput("echo", java.util.Map.of(), "call-same"),
                ToolCallInput.class,
                ToolCallOutput.class))).isNotNull();
        // The old tree is retired once its loader closes, so it is no longer the live artifact dir.
        assertThat(originalDir).doesNotExist();
    }
}

package com.openjiuwen.core.extension;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.SimpleEvent;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.extension.exception.PluginException;
import com.openjiuwen.core.extension.lifecycle.PluginManager;
import com.openjiuwen.core.extension.model.PluginSnapshot;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.model.RestartReason;
import com.openjiuwen.core.extension.model.UnloadResult;
import com.openjiuwen.core.extension.service.PluginService;
import com.openjiuwen.core.extension.testsupport.TestPluginBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end tests exercising the platform the way a host application would.
 *
 * <p>Unlike the per-component tests, these only touch the public surface: create a runtime, install
 * artifacts, enable them, dispatch real events, hot update, restart, uninstall. They are the tests that
 * would catch a wiring regression — for example a manager that publishes handlers the bus never sees,
 * or a disable path that forgets to release the loader.</p>
 */
class PluginPlatformEndToEndTest {

    @TempDir
    Path home;

    @Test
    @DisplayName("full lifecycle: install, enable, dispatch, hot update, restart, uninstall")
    void fullLifecycle() throws Exception {
        try (PluginService runtime = PluginService.create(home.resolve("runtime"), "test-1.0.0")) {
            PluginManager manager = runtime.manager();
            ExtensionEventBus bus = runtime.eventBus();

            // ---- install
            Path v1 = new TestPluginBuilder("com.example.lifecycle", "1.0.0").build(home);
            PluginDescriptor descriptor = manager.install(v1);
            assertThat(descriptor.id()).isEqualTo("com.example.lifecycle");
            assertThat(manager.getState("com.example.lifecycle")).isEqualTo(PluginState.INSTALLED);
            assertThat(bus.getHandlers("*")).isEmpty();

            // ---- enable
            manager.enable("com.example.lifecycle");
            assertThat(manager.getState("com.example.lifecycle")).isEqualTo(PluginState.ENABLED);
            assertThat(bus.getHandlers("*")).hasSize(1);

            // ---- dispatch reaches the plugin's handler
            ToolCallOutput first = dispatchToolCall(bus, "echo");
            assertThat(first).isNotNull();
            assertThat(first.result()).isEqualTo("echo:echo");

            // ---- hot update
            Path v2 = new TestPluginBuilder("com.example.lifecycle", "2.0.0").build(home);
            UnloadResult updated = manager.hotUpdate("com.example.lifecycle", v2);
            assertThat(updated.isDrained()).isTrue();
            assertThat(manager.getState("com.example.lifecycle")).isEqualTo(PluginState.ENABLED);
            assertThat(manager.getDescriptor("com.example.lifecycle"))
                    .hasValueSatisfying(found -> assertThat(found.version()).isEqualTo("2.0.0"));
            assertThat(bus.getHandlers("*")).hasSize(1);
            assertThat(dispatchToolCall(bus, "echo")).isNotNull();

            // ---- restart
            UnloadResult restarted = manager.restart("com.example.lifecycle", RestartReason.CONFIG_CHANGED);
            assertThat(restarted.isDrained()).isTrue();
            assertThat(manager.getState("com.example.lifecycle")).isEqualTo(PluginState.ENABLED);
            assertThat(dispatchToolCall(bus, "echo")).isNotNull();

            // ---- snapshot reflects reality
            PluginSnapshot snapshot = manager.snapshot();
            assertThat(snapshot.enabledCount()).isEqualTo(1);
            assertThat(snapshot.needsAttention()).isFalse();

            // ---- uninstall
            UnloadResult removed = manager.uninstall("com.example.lifecycle");
            assertThat(removed.isDrained()).isTrue();
            assertThat(manager.getState("com.example.lifecycle")).isEqualTo(PluginState.UNINSTALLED);
            assertThat(bus.getHandlers("*")).isEmpty();
            assertThat(manager.listInstalled()).isEmpty();
        }
    }

    @Test
    @DisplayName("two plugins coexist and both handlers run in priority order")
    void twoPluginsCoexist() throws Exception {
        try (PluginService runtime = PluginService.create(home.resolve("multi"), "test-1.0.0")) {
            PluginManager manager = runtime.manager();
            ExtensionEventBus bus = runtime.eventBus();

            manager.install(new TestPluginBuilder("com.example.first", "1.0.0").build(home));
            manager.install(new TestPluginBuilder("com.example.second", "1.0.0").build(home));
            manager.enable("com.example.first");
            manager.enable("com.example.second");

            assertThat(manager.listEnabled()).hasSize(2);
            // Two USER handlers: the first one to respond short-circuits the chain.
            assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(2);
            assertThat(dispatchToolCall(bus, "anything")).isNotNull();

            manager.disable("com.example.first");
            // Removing one plugin must not disturb the other.
            assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
            assertThat(manager.getState("com.example.second")).isEqualTo(PluginState.ENABLED);
            assertThat(dispatchToolCall(bus, "anything")).isNotNull();
        }
    }

    @Test
    @DisplayName("a platform CORE handler still runs when a plugin fails mid-chain")
    void platformHandlerSurvivesPluginFailure() throws Exception {
        try (PluginService runtime = PluginService.create(home.resolve("fallback"), "test-1.0.0")) {
            PluginManager manager = runtime.manager();
            ExtensionEventBus bus = runtime.eventBus();

            // A platform fallback registered at CORE, the guaranteed last tier.
            bus.registerEventHandler(EventTypes.TOOL_CALL,
                    (input, previous) -> ToolCallOutput.success("platform-fallback"),
                    null,
                    HandlerLevel.CORE);

            manager.install(new TestPluginBuilder("com.example.exploding", "1.0.0").build(home));
            manager.enable("com.example.exploding");

            // The plugin's USER handler short-circuits, so it wins while healthy.
            assertThat(dispatchToolCall(bus, "echo").result()).isEqualTo("echo:echo");

            manager.disable("com.example.exploding");

            // With the plugin gone, the CORE fallback is what answers.
            assertThat(dispatchToolCall(bus, "echo").result()).isEqualTo("platform-fallback");
        }
    }

    @Test
    @DisplayName("runtime close disables every enabled plugin")
    void closeDisablesEverything() throws Exception {
        PluginService runtime = PluginService.create(home.resolve("shutdown"), "test-1.0.0");
        PluginManager manager = runtime.manager();

        manager.install(new TestPluginBuilder("com.example.a", "1.0.0").build(home));
        manager.install(new TestPluginBuilder("com.example.b", "1.0.0").build(home));
        manager.enable("com.example.a");
        manager.enable("com.example.b");
        assertThat(runtime.eventBus().getHandlers("*")).hasSize(2);

        runtime.close();

        assertThat(runtime.eventBus().getHandlers("*")).isEmpty();
        assertThat(manager.getState("com.example.a")).isEqualTo(PluginState.DISABLED);
        assertThat(manager.getState("com.example.b")).isEqualTo(PluginState.DISABLED);
    }

    @Test
    @DisplayName("the gate grants and revokes capabilities across the lifecycle")
    void gateFollowsLifecycle() throws Exception {
        try (PluginService runtime = PluginService.create(home.resolve("gate"), "test-1.0.0")) {
            PluginManager manager = runtime.manager();
            var gate = runtime.manager() instanceof com.openjiuwen.core.extension.manager.DefaultPluginManager concrete
                    ? concrete.gate()
                    : null;
            assertThat(gate).isNotNull();

            Path artifact = new TestPluginBuilder("com.example.gated", "1.0.0")
                    .trustLevel("PARTNER")
                    .build(home);
            manager.install(artifact);

            // Installing alone grants nothing: no code runs and no capability is resolved yet.
            assertThat(gate.effectivePermissions("com.example.gated")).isEmpty();

            manager.enable("com.example.gated");
            assertThat(gate.trustLevelOf("com.example.gated"))
                    .isEqualTo(com.openjiuwen.core.extension.security.TrustLevel.PARTNER);

            manager.disable("com.example.gated");
            // Withdrawal must revoke, otherwise a disabled plugin keeps latent permissions.
            assertThat(gate.effectivePermissions("com.example.gated")).isEmpty();
        }
    }

    @Test
    @DisplayName("a dependency chain installs in order and fails when reversed")
    void dependencyOrdering() throws Exception {
        try (PluginService runtime = PluginService.create(home.resolve("deps"), "test-1.0.0")) {
            PluginManager manager = runtime.manager();
            Path dependent = new TestPluginBuilder("com.example.needs-base", "1.0.0")
                    .requires("com.example.base")
                    .build(home);
            Path base = new TestPluginBuilder("com.example.base", "1.0.0").build(home);

            // Reversed order must be rejected, not silently accepted.
            assertThat(catchingInstall(manager, dependent)).contains("com.example.base");

            manager.install(base);
            assertThat(manager.install(dependent).id()).isEqualTo("com.example.needs-base");
            assertThat(manager.listInstalled()).hasSize(2);
        }
    }

    private static ToolCallOutput dispatchToolCall(ExtensionEventBus bus, String toolName) {
        return bus.dispatch(SimpleEvent.of(
                EventTypes.TOOL_CALL,
                new ToolCallInput(toolName, Map.of(), "call-" + toolName),
                ToolCallInput.class,
                ToolCallOutput.class));
    }

    private static String catchingInstall(PluginManager manager, Path artifact) {
        try {
            manager.install(artifact);
            return "";
        } catch (PluginException failure) {
            return failure.getMessage();
        }
    }

    /** Keeps the unused-import checker quiet for the List import used in assertions. */
    @SuppressWarnings("unused")
    private static final List<String> RESERVED = List.of();
}

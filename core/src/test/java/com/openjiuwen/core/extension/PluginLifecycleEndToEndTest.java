package com.openjiuwen.core.extension;

import com.openjiuwen.core.extension.context.PluginContext;
import com.openjiuwen.core.extension.descriptor.PluginConfig;
import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.SimpleEvent;
import com.openjiuwen.core.events.dto.PromptSectionInput;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.events.patterns.PromptSectionPattern;
import com.openjiuwen.core.events.patterns.ToolNamePattern;
import com.openjiuwen.core.extension.factory.ExtensionFactory;
import com.openjiuwen.core.events.ExtensionRegistrar;
import com.openjiuwen.core.extension.context.DefaultPlatformServices;
import com.openjiuwen.core.extension.context.DefaultPluginContext;
import com.openjiuwen.core.extension.drain.DrainCoordinator;
import com.openjiuwen.core.events.DefaultExtensionRegistrar;
import com.openjiuwen.core.events.EventBusImpl;
import com.openjiuwen.core.extension.retention.RetentionDetector;
import com.openjiuwen.core.extension.retention.RetentionReport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end walk through the plugin lifecycle described in the design document: prepare collects
 * declarations, publish makes them dispatchable atomically, drain waits for in-flight work, and unpublish
 * leaves nothing behind.
 */
class PluginLifecycleEndToEndTest {

    /** A plugin that contributes one tool handler and one prompt section. */
    private static final class DemoPlugin implements ExtensionFactory {

        private final AtomicInteger destroyCount = new AtomicInteger();

        @Override
        public void create(PluginContext context, ExtensionRegistrar registrar) {
            registrar.register(EventTypes.TOOL_CALL,
                    (input, output) -> {
                        ToolCallInput call = (ToolCallInput) input;
                        return ToolCallOutput.success("demo:" + call.toolName());
                    },
                    new ToolNamePattern("demo_tool"),
                    HandlerLevel.USER);

            registrar.register(EventTypes.PROMPT_SECTION,
                    (input, output) -> "## Demo Section",
                    new PromptSectionPattern("demo_section"),
                    HandlerLevel.USER);
        }

        @Override
        public void destroy() {
            destroyCount.incrementAndGet();
        }

        int destroyInvocations() {
            return destroyCount.get();
        }
    }

    private static PluginDescriptor descriptor(String id) {
        return new PluginDescriptor(
                id,
                "1.0.0",
                "demo",
                List.of(),
                "17",
                true,
                false,
                List.of(),
                List.of(new PluginDescriptor.ExtensionDescriptor(
                        "demo-ext", "TOOL", DemoPlugin.class.getName(), List.of())),
                new PluginDescriptor.ClassLoaderConfig(
                        PluginDescriptor.ClassLoaderConfig.PARENT_FIRST_WHITELIST,
                        List.of("com.openjiuwen.core.extension.")),
                new PluginDescriptor.SecurityConfig("PARTNER", List.of()));
    }

    @Test
    @DisplayName("prepare, publish, dispatch, drain and unpublish compose into a clean lifecycle")
    void fullLifecycle(@TempDir Path dataDir) throws Exception {
        EventBusImpl bus = new EventBusImpl();
        DrainCoordinator drain = new DrainCoordinator();
        RetentionDetector retention = new RetentionDetector(bus);
        String pluginId = "com.example.demo";

        // ---- prepare: the plugin stages its declarations, the bus stays untouched ----
        DemoPlugin plugin = new DemoPlugin();
        PluginContext context = new DefaultPluginContext(
                descriptor(pluginId),
                getClass().getClassLoader(),
                dataDir,
                new PluginConfig(pluginId, Map.of("greeting", "hi")),
                new DefaultPlatformServices("0.1.19"),
                bus);

        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar(pluginId);
        plugin.create(context, registrar);
        assertThat(registrar.size()).isEqualTo(2);
        assertThat(bus.size()).isZero();

        // ---- publish: one atomic batch makes both handlers dispatchable ----
        List<String> handlerIds = bus.registerEventHandlers(registrar.drain());
        assertThat(handlerIds).hasSize(2);
        assertThat(bus.size()).isEqualTo(2);

        // ---- dispatch: the tool handler answers for its own tool and declines others ----
        var toolEvent = SimpleEvent.patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput("demo_tool", Map.of(), "call-1"),
                ToolCallInput.class,
                ToolCallOutput.class);
        var otherToolEvent = SimpleEvent.patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput("someone_else", Map.of(), "call-2"),
                ToolCallInput.class,
                ToolCallOutput.class);

        assertThat(bus.<ToolCallInput, ToolCallOutput>dispatch(toolEvent).result())
                .isEqualTo("demo:demo_tool");
        assertThat(bus.<ToolCallInput, ToolCallOutput>dispatch(otherToolEvent)).isNull();

        // ---- an in-flight call, then drain waits for it ----
        drain.beginCall(pluginId);
        assertThat(drain.getInflightCount(pluginId)).isEqualTo(1);

        Thread finisher = new Thread(() -> {
            try {
                Thread.sleep(80);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            drain.endCall(pluginId);
        }, "demo-finisher");
        finisher.start();

        var drainResult = drain.drain(pluginId, java.time.Duration.ofSeconds(3));
        finisher.join(3000);
        assertThat(drainResult.isDrained()).isTrue();

        // ---- unpublish and destroy ----
        assertThat(bus.unregisterEventHandlers(handlerIds)).isEqualTo(2);
        plugin.destroy();

        assertThat(plugin.destroyInvocations()).isEqualTo(1);
        assertThat(bus.size()).isZero();
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).isEmpty();

        // ---- retention: nothing left behind ----
        RetentionReport report = retention.detect(pluginId);
        assertThat(report.hasRetention()).isFalse();
    }

    @Test
    @DisplayName("a hot update swaps handlers without a window where dispatch finds none")
    void hotUpdateKeepsDispatchServed() {
        EventBusImpl bus = new EventBusImpl();

        String v1 = bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("v1"), null, HandlerLevel.USER);

        var event = SimpleEvent.<ToolCallInput, ToolCallOutput>patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput("t", Map.of(), "c"),
                ToolCallInput.class,
                ToolCallOutput.class);

        assertThat(bus.<ToolCallInput, ToolCallOutput>dispatch(event).result()).isEqualTo("v1");

        long generationBefore = bus.getGeneration();
        List<String> v2 = bus.replacePublished(List.of(v1), List.of(
                new com.openjiuwen.core.events.HandlerDeclaration(
                        EventTypes.TOOL_CALL,
                        (input, output) -> ToolCallOutput.success("v2"),
                        HandlerLevel.USER)));

        assertThat(bus.getGeneration()).isGreaterThan(generationBefore);
        assertThat(bus.<ToolCallInput, ToolCallOutput>dispatch(event).result()).isEqualTo("v2");
        // Exactly one handler remains: the replacement, not the retired one.
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
        assertThat(v2).hasSize(1);
    }

    @Test
    @DisplayName("plugin config lookups fall back when a key is absent or mistyped")
    void configFallbacks(@TempDir Path dataDir) {
        PluginContext context = new DefaultPluginContext(
                descriptor("com.example.config"),
                getClass().getClassLoader(),
                dataDir,
                new PluginConfig("com.example.config", Map.of("greeting", "hi", "retries", 3)),
                new DefaultPlatformServices("0.1.19"),
                new EventBusImpl());

        assertThat(context.config().getString("greeting", "default")).isEqualTo("hi");
        assertThat(context.config().getString("absent", "fallback")).isEqualTo("fallback");
        // Type mismatch must also fall back rather than throw.
        assertThat(context.config().getString("retries", "not-a-string")).isEqualTo("not-a-string");
        assertThat(context.platformServices().platformVersion()).isEqualTo("0.1.19");
        assertThat(context.platformServices().lookup(ExtensionEventBus.class)).isNull();
        assertThat(context.logger()).isNotNull();
        assertThat(context.dataDir()).isEqualTo(dataDir);
    }

    @Test
    @DisplayName("a plugin context exposes a read-only bus view that delegates reads and rejects mutation")
    void contextEventBusIsReadOnly(@TempDir Path dataDir) {
        EventBusImpl bus = new EventBusImpl();
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("platform"), null, HandlerLevel.CORE);

        PluginContext context = new DefaultPluginContext(
                descriptor("com.example.readonly"),
                getClass().getClassLoader(),
                dataDir,
                new PluginConfig("com.example.readonly", Map.of()),
                new DefaultPlatformServices("0.1.19"),
                bus);

        // Reads are delegated, so a plugin can still inspect the live bus.
        assertThat(context.eventBus().getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
        assertThat(context.eventBus().getGeneration()).isEqualTo(bus.getGeneration());

        // Every mutating entry point is rejected.
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                context.eventBus().registerEventHandler(EventTypes.TOOL_CALL,
                        (input, output) -> null, null, HandlerLevel.USER))
                .isInstanceOf(UnsupportedOperationException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                context.eventBus().unregisterEventHandler("any"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}

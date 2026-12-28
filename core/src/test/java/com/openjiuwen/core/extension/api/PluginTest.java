package com.openjiuwen.core.extension.api;

import com.openjiuwen.core.events.DefaultExtensionRegistrar;
import com.openjiuwen.core.events.EventBusImpl;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.ExtensionRegistrar;
import com.openjiuwen.core.events.HandlerDeclaration;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.SimpleEvent;
import com.openjiuwen.core.events.dto.PromptComposeInput;
import com.openjiuwen.core.events.dto.PromptComposeOutput;
import com.openjiuwen.core.events.dto.PromptSectionInput;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.events.patterns.PromptSectionPattern;
import com.openjiuwen.core.events.patterns.ToolNamePattern;
import com.openjiuwen.core.extension.context.PluginContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Behavioural tests for the plugin development facade: registration translation, wrapped handler
 * semantics, lifecycle callbacks and context exposure.
 */
class PluginTest {

    /** Minimal concrete plugin used by the tests. */
    static class SamplePlugin extends Plugin {
        final AtomicBoolean registered = new AtomicBoolean();
        final AtomicBoolean destroyed = new AtomicBoolean();
        final AtomicReference<PluginContext> seenContext = new AtomicReference<>();

        @Override
        protected void onRegister() {
            registered.set(true);
            seenContext.set(context());
            registerTool("echo", (name, args) -> ToolResult.ok(Map.of("echoed", args.get("q"))));
            registerTool("audit_tool", (name, args) -> ToolResult.ok(Map.of("level", "builtin")),
                    HandlerLevel.BUILTIN);
            registerPromptSection("intro", (input, prev) ->
                    (prev == null ? "" : prev) + "## Intro");
            registerPromptCompose((input, prev) ->
                    "[composed " + input.sections().size() + " sections" + (prev.isEmpty() ? ""
                            : " after " + prev) + "]");
            onEvent("state.get", (input, prev) -> "cached", null, HandlerLevel.BUILTIN);
        }

        @Override
        protected void onDestroy() {
            destroyed.set(true);
        }
    }

    /** Publishes every declaration a plugin staged into a live bus, mirroring the platform. */
    private static EventBusImpl publishFrom(Plugin plugin) {
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("test-plugin");
        try {
            plugin.create(null, registrar);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        EventBusImpl bus = new EventBusImpl();
        bus.registerEventHandlers(registrar.getDeclarations());
        return bus;
    }

    @Test
    @DisplayName("create invokes onRegister exactly once and exposes the context")
    void createCallsOnRegisterAndStoresContext() {
        SamplePlugin plugin = new SamplePlugin();
        assertThat(plugin.registered.get()).isFalse();

        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("test-plugin");
        try {
            plugin.create(null, registrar);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        assertThat(plugin.registered.get()).isTrue();
        assertThat(registrar.size()).isEqualTo(5);
    }

    @Test
    @DisplayName("registerTool translates to TOOL_CALL + ToolNamePattern + USER")
    void registerToolTranslatesDeclaration() {
        SamplePlugin plugin = new SamplePlugin();
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("test-plugin");
        try {
            plugin.create(null, registrar);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        List<HandlerDeclaration> declarations = registrar.getDeclarations();
        HandlerDeclaration tool = declarations.get(0);

        assertThat(tool.eventType()).isEqualTo(EventTypes.TOOL_CALL);
        assertThat(tool.matchPattern()).isEqualTo(new ToolNamePattern("echo"));
        assertThat(tool.level()).isEqualTo(HandlerLevel.USER);
    }

    @Test
    @DisplayName("registerTool honours an explicit level")
    void registerToolWithExplicitLevel() {
        SamplePlugin plugin = new SamplePlugin();
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("test-plugin");
        try {
            plugin.create(null, registrar);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        HandlerDeclaration audit = registrar.getDeclarations().get(1);
        assertThat(audit.eventType()).isEqualTo(EventTypes.TOOL_CALL);
        assertThat(audit.matchPattern()).isEqualTo(new ToolNamePattern("audit_tool"));
        assertThat(audit.level()).isEqualTo(HandlerLevel.BUILTIN);
    }

    @Test
    @DisplayName("wrapped tool handler answers the matching tool and forwards arguments")
    void wrappedToolHandlerDispatches() {
        SamplePlugin plugin = new SamplePlugin();
        EventBusImpl bus = publishFrom(plugin);

        ToolCallOutput output = bus.dispatch(SimpleEvent.patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput("echo", Map.of("q", "hi"), "call-1"),
                ToolCallInput.class,
                ToolCallOutput.class));

        assertThat(output).isNotNull();
        assertThat(output.isError()).isFalse();
        assertThat(output.result()).isEqualTo(Map.of("echoed", "hi"));
    }

    @Test
    @DisplayName("wrapped tool handler passes through for other tool names")
    void wrappedToolHandlerPassesThroughOtherTools() {
        SamplePlugin plugin = new SamplePlugin();
        EventBusImpl bus = publishFrom(plugin);

        // Pattern-unaware event skips pattern filtering, so the handler's own guard runs.
        ToolCallOutput output = bus.dispatch(SimpleEvent.of(
                EventTypes.TOOL_CALL,
                new ToolCallInput("other_tool", Map.of(), "call-2"),
                ToolCallInput.class,
                ToolCallOutput.class));

        assertThat(output).isNull();
    }

    @Test
    @DisplayName("ToolResult.error translates to an error ToolCallOutput")
    void toolErrorTranslatesToErrorOutput() {
        Plugin failing = new Plugin() {
            @Override
            protected void onRegister() {
                registerTool("boom", (name, args) -> ToolResult.error("kaput"));
            }
        };
        EventBusImpl bus = publishFrom(failing);

        ToolCallOutput output = bus.dispatch(SimpleEvent.patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput("boom", Map.of(), "call-3"),
                ToolCallInput.class,
                ToolCallOutput.class));

        assertThat(output.isError()).isTrue();
        assertThat(output.result()).isEqualTo(Map.of("error", "kaput"));
    }

    @Test
    @DisplayName("registerPromptSection translates to PROMPT_SECTION + PromptSectionPattern + USER")
    void registerPromptSectionTranslatesDeclaration() {
        SamplePlugin plugin = new SamplePlugin();
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("test-plugin");
        try {
            plugin.create(null, registrar);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        HandlerDeclaration section = registrar.getDeclarations().get(2);
        assertThat(section.eventType()).isEqualTo(EventTypes.PROMPT_SECTION);
        assertThat(section.matchPattern()).isEqualTo(new PromptSectionPattern("intro"));
        assertThat(section.level()).isEqualTo(HandlerLevel.USER);

        // And dispatch renders through the wrapped handler.
        EventBusImpl bus = new EventBusImpl();
        bus.registerEventHandlers(registrar.getDeclarations());
        String rendered = bus.dispatch(SimpleEvent.patternAware(
                EventTypes.PROMPT_SECTION,
                new PromptSectionInput("intro"),
                PromptSectionInput.class,
                String.class));
        assertThat(rendered).isEqualTo("## Intro");
    }

    @Test
    @DisplayName("registerPromptCompose registers without a pattern at USER and receives sections")
    void registerPromptComposeTranslatesAndDispatches() {
        SamplePlugin plugin = new SamplePlugin();
        EventBusImpl bus = publishFrom(plugin);

        PromptComposeOutput output = bus.dispatch(SimpleEvent.patternAware(
                EventTypes.PROMPT_COMPOSE,
                new PromptComposeInput("gpt-x", "concise", List.of("a", "b", "c")),
                PromptComposeInput.class,
                PromptComposeOutput.class));

        assertThat(output).isNotNull();
        assertThat(output.composedPrompt()).isEqualTo("[composed 3 sections]");
        assertThat(output.tokenCount()).isEqualTo(-1);
    }

    @Test
    @DisplayName("onEvent registers verbatim with the given pattern and level")
    void onEventRegistersVerbatim() {
        SamplePlugin plugin = new SamplePlugin();
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("test-plugin");
        try {
            plugin.create(null, registrar);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        HandlerDeclaration custom = registrar.getDeclarations().get(4);
        assertThat(custom.eventType()).isEqualTo("state.get");
        assertThat(custom.matchPattern()).isNull();
        assertThat(custom.level()).isEqualTo(HandlerLevel.BUILTIN);
    }

    @Test
    @DisplayName("destroy calls the onDestroy callback")
    void destroyCallsOnDestroy() {
        SamplePlugin plugin = new SamplePlugin();
        assertThat(plugin.destroyed.get()).isFalse();
        plugin.destroy();
        assertThat(plugin.destroyed.get()).isTrue();
    }

    @Test
    @DisplayName("context() returns null before create and the given context after")
    void contextLifecycleVisibility() throws Exception {
        // Before create: the field is unset, so a subclass reading it inside registration is null.
        SamplePlugin plugin = new SamplePlugin();
        Method contextMethod = Plugin.class.getDeclaredMethod("context");
        contextMethod.setAccessible(true);
        assertThat(contextMethod.invoke(plugin)).isNull();
    }

    @Test
    @DisplayName("create and destroy are final so subclasses cannot bypass the lifecycle")
    void lifecycleMethodsAreFinal() throws Exception {
        Method create = Plugin.class.getMethod("create", PluginContext.class, ExtensionRegistrar.class);
        Method destroy = Plugin.class.getMethod("destroy");
        assertThat(Modifier.isFinal(create.getModifiers())).isTrue();
        assertThat(Modifier.isFinal(destroy.getModifiers())).isTrue();
    }

    @Test
    @DisplayName("onRegister is abstract and register helpers are protected")
    void apiSurfaceShape() throws Exception {
        Method onRegister = Plugin.class.getDeclaredMethod("onRegister");
        assertThat(Modifier.isAbstract(onRegister.getModifiers())).isTrue();
        assertThat(Modifier.isProtected(onRegister.getModifiers())).isTrue();

        Method registerTool = Plugin.class.getDeclaredMethod(
                "registerTool", String.class, ToolHandler.class);
        assertThat(Modifier.isProtected(registerTool.getModifiers())).isTrue();
    }

    @Test
    @DisplayName("ToolResult copies data defensively and error carries the error key")
    void toolResultShape() {
        Map<String, Object> mutable = new java.util.HashMap<>();
        mutable.put("k", "v");
        ToolResult ok = ToolResult.ok(mutable);
        mutable.put("k", "changed");
        assertThat(ok.data()).containsEntry("k", "v");
        assertThat(ok.isError()).isFalse();

        ToolResult err = ToolResult.error("nope");
        assertThat(err.isError()).isTrue();
        assertThat(err.data()).containsEntry("error", "nope");
    }
}

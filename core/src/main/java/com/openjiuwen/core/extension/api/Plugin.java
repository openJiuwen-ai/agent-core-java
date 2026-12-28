/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.api;

import com.openjiuwen.core.events.EventHandler;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.ExtensionRegistrar;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.dto.PromptComposeInput;
import com.openjiuwen.core.events.dto.PromptComposeOutput;
import com.openjiuwen.core.events.dto.PromptSectionInput;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.events.patterns.PromptSectionPattern;
import com.openjiuwen.core.events.patterns.ToolNamePattern;
import com.openjiuwen.core.extension.context.PluginContext;
import com.openjiuwen.core.extension.factory.ExtensionFactory;

import java.util.Objects;

/**
 * Simplified base class for plugin development.
 *
 * <p>Subclass this, implement {@link #onRegister()}, and call
 * {@code registerTool(...)} / {@code registerPromptSection(...)} etc. to declare capabilities.
 *
 * <p>The {@link ExtensionFactory#create} and {@link ExtensionFactory#destroy} methods are
 * declared {@code final} so subclasses cannot bypass the lifecycle.  Developers never need
 * to touch {@code ExtensionRegistrar}, {@code EventTypes} or {@code MatchPattern} directly.
 *
 * <p>Example:
 * <pre>
 * public class MyPlugin extends Plugin {
 *     {@literal @}Override
 *     protected void onRegister() {
 *         registerTool("search", (name, args) ->
 *             ToolResult.ok(Map.of("result", "hello")));
 *         registerPromptSection("intro", (input, prev) ->
 *             "## Introduction\nHello World");
 *     }
 * }
 * </pre>
 *
 * @since 2026-12-17
 */
public abstract class Plugin implements ExtensionFactory {
    private PluginContext context;
    private ExtensionRegistrar registrar;

    /**
     * Plugin entry point: register your capabilities here.
     *
     * <p>Call {@link #registerTool}, {@link #registerPromptSection} etc. inside this method.
     */
    protected abstract void onRegister();

    /**
     * Optional teardown callback. Default impl is empty; subclasses may override.
     */
    protected void onDestroy() {
    }

    /**
     * Returns the plugin context. Only valid after {@link #onRegister} has been entered.
     *
     * @return the context supplied by the platform, or {@code null} before registration
     */
    protected PluginContext context() {
        return context;
    }

    // ---- Tool registration ----

    /**
     * Registers a tool at {@link HandlerLevel#USER}.
     *
     * @param toolName the tool name visible to the LLM
     * @param handler  the tool handler
     */
    protected void registerTool(String toolName, ToolHandler handler) {
        registerTool(toolName, handler, HandlerLevel.USER);
    }

    /**
     * Registers a tool at an explicit level.
     *
     * @param toolName the tool name
     * @param handler  the tool handler
     * @param level    priority tier (USER highest, BUILTIN next; CORE is not plugin-assignable)
     */
    protected void registerTool(String toolName, ToolHandler handler, HandlerLevel level) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(level, "level");
        registrar.register(EventTypes.TOOL_CALL,
            (ToolCallInput input, ToolCallOutput prev) -> {
                if (toolName.equals(input.toolName())) {
                    ToolResult result = handler.handle(toolName, input.arguments());
                    return new ToolCallOutput(result.data(), result.isError());
                }
                return prev;
            },
            new ToolNamePattern(toolName), level);
    }

    // ---- Prompt section registration ----

    /**
     * Registers a prompt section at {@link HandlerLevel#USER}.
     *
     * @param sectionName the section name
     * @param handler     section renderer; receives the input and the previous handler's output
     */
    protected void registerPromptSection(String sectionName, PromptSectionHandler handler) {
        Objects.requireNonNull(sectionName, "sectionName");
        Objects.requireNonNull(handler, "handler");
        registrar.register(EventTypes.PROMPT_SECTION,
            (PromptSectionInput input, String prev) -> {
                if (sectionName.equals(input.name())) {
                    return handler.handle(input, prev);
                }
                return prev;
            },
            new PromptSectionPattern(sectionName), HandlerLevel.USER);
    }

    // ---- Prompt compose registration ----

    /**
     * Registers a prompt compose handler at {@link HandlerLevel#USER}.
     *
     * <p>No filter pattern is applied (matches every {@code prompt.compose} event). The
     * registration is non-short-circuiting, so several compose handlers from different plugins run
     * in registration order and each receives the previous handler's composed text.</p>
     *
     * @param handler the compose handler
     */
    protected void registerPromptCompose(PromptComposeHandler handler) {
        Objects.requireNonNull(handler, "handler");
        registrar.register(EventTypes.PROMPT_COMPOSE,
            (PromptComposeInput input, PromptComposeOutput prev) -> {
                String composed = handler.handle(input, prev != null ? prev.composedPrompt() : "");
                return new PromptComposeOutput(composed);
            },
            null, HandlerLevel.USER, false);
    }

    // ---- Advanced: register arbitrary events ----

    /**
     * Registers a handler for an arbitrary event type (power-user escape hatch).
     *
     * @param eventType event type constant (see {@link EventTypes})
     * @param handler   the event handler
     * @param pattern   match pattern, or {@code null} to match every event of the type
     * @param level     priority tier
     */
    protected <I, O> void onEvent(String eventType, EventHandler<I, O> handler,
                                  MatchPattern pattern, HandlerLevel level) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(level, "level");
        registrar.register(eventType, handler, pattern, level);
    }

    // ---- ExtensionFactory final implementation ----

    @Override
    public final void create(PluginContext ctx, ExtensionRegistrar registrar) {
        this.context = ctx;
        this.registrar = registrar;
        onRegister();
    }

    @Override
    public final void destroy() {
        onDestroy();
    }
}

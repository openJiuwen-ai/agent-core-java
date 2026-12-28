/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import com.openjiuwen.core.events.EventHandler;
import com.openjiuwen.core.events.HandlerDeclaration;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.ExtensionRegistrar;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Staging buffer that collects declarations during the prepare stage.
 *
 * <p>Nothing registered here is dispatchable. The platform reads {@link #drain()} after a successful
 * prepare and publishes the batch in one atomic bus call, which is how a plugin either becomes fully
 * visible or not visible at all.</p>
 *
 * <p>Instances are single-use and confined to the thread running prepare; they are not thread safe by
 * design, because a plugin's create routine is expected to be sequential.</p>
 *
 * @since 2026-12-17
 */
public final class DefaultExtensionRegistrar implements ExtensionRegistrar {
    private final String pluginId;
    private final List<HandlerDeclaration> declarations = new ArrayList<>();

    /**
     * Creates a registrar for one plugin.
     *
     * @param pluginId the plugin preparing its declarations
     */
    public DefaultExtensionRegistrar(String pluginId) {
        this.pluginId = Objects.requireNonNull(pluginId, "pluginId");
    }

    @Override
    public void register(String eventType, EventHandler<?, ?> handler) {
        register(eventType, handler, null, HandlerLevel.USER);
    }

    @Override
    public void register(
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern pattern,
            HandlerLevel level) {
        register(eventType, handler, pattern, level, true);
    }

    @Override
    public void register(
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern pattern,
            HandlerLevel level,
            boolean isShortCircuit) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(level, "level");

        if (!level.isPluginAssignable()) {
            // Guard rail: a plugin must never be able to install a CORE handler, because CORE is the
            // platform's guaranteed last-resort tier.
            throw new IllegalArgumentException(
                    "plugin " + pluginId + " may not register at level " + level
                            + "; only USER and BUILTIN are plugin-assignable");
        }
        HandlerDeclaration declaration = new HandlerDeclaration(
                eventType, handler, pattern, level, isShortCircuit);
        HandlerLevel effective = declaration.effectiveLevel();
        if (!effective.isPluginAssignable()) {
            throw new IllegalArgumentException(
                    "plugin " + pluginId + " handler override may not target level " + effective
                            + "; only USER and BUILTIN are plugin-assignable");
        }
        declarations.add(declaration);
    }

    @Override
    public List<HandlerDeclaration> getDeclarations() {
        return List.copyOf(declarations);
    }

    @Override
    public int size() {
        return declarations.size();
    }

    @Override
    public void clear() {
        declarations.clear();
    }

    /**
     * Returns the collected batch and empties the buffer.
     *
     * <p>Emptying on read prevents an accidental double publish when a caller retries.</p>
     *
     * @return the declarations collected so far, in registration order
     */
    public List<HandlerDeclaration> drain() {
        List<HandlerDeclaration> batch = List.copyOf(declarations);
        declarations.clear();
        return batch;
    }

    /**
     * The plugin this registrar belongs to.
     *
     * @return the plugin id
     */
    public String pluginId() {
        return pluginId;
    }

    /**
     * Whether the buffer contains no declarations.
     *
     * <p>The caller — typically {@code DefaultPluginManager} — decides how to react, because "no
     * handlers" is a plugin-lifecycle concern, not an event-bus concern.</p>
     *
     * @return {@code true} when no declarations have been collected
     */
    public boolean isEmpty() {
        return declarations.isEmpty();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.util.Objects;

/**
 * A handler registration request collected during the prepare stage.
 *
 * <p>Declarations are the unit of atomicity: a plugin gathers them through
 * {@code ExtensionRegistrar}, then the platform publishes the whole list in one call so a partially
 * applied plugin can never become visible to dispatch.</p>
 *
 * @param eventType    one of the {@link EventTypes} constants
 * @param handler      the handler instance
 * @param matchPattern optional filter, {@code null} meaning "match everything"
 * @param level        priority tier at registration time
 * @param isShortCircuit whether a non-null output terminates the chain at a short-circuit-capable tier
 */
public record HandlerDeclaration(
        String eventType,
        EventHandler<?, ?> handler,
        MatchPattern matchPattern,
        HandlerLevel level,
        boolean isShortCircuit) {

    public HandlerDeclaration {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(level, "level");
    }

    /**
     * Creates a declaration that may short-circuit the chain.
     *
     * @param eventType    one of the {@link EventTypes} constants
     * @param handler      the handler instance
     * @param matchPattern optional filter, {@code null} meaning "match everything"
     * @param level        priority tier at registration time
     */
    public HandlerDeclaration(
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern matchPattern,
            HandlerLevel level) {
        this(eventType, handler, matchPattern, level, true);
    }

    /**
     * Creates a declaration at {@link HandlerLevel#USER} without a match pattern.
     *
     * @param eventType one of the {@link EventTypes} constants
     * @param handler   the handler instance
     */
    public HandlerDeclaration(String eventType, EventHandler<?, ?> handler) {
        this(eventType, handler, null, HandlerLevel.USER);
    }

    /**
     * Creates a declaration at an explicit tier without a match pattern.
     *
     * @param eventType one of the {@link EventTypes} constants
     * @param handler   the handler instance
     * @param level     priority tier
     */
    public HandlerDeclaration(String eventType, EventHandler<?, ?> handler, HandlerLevel level) {
        this(eventType, handler, null, level);
    }

    /**
     * Effective tier after applying the handler's own override, if any.
     *
     * @return the override when present, otherwise the registration level
     */
    public HandlerLevel effectiveLevel() {
        return handler.overrideLevel().orElse(level);
    }

    /**
     * Returns a copy of this declaration bound to a different match pattern.
     *
     * @param pattern the new pattern, may be {@code null}
     * @return a new declaration
     */
    public HandlerDeclaration withPattern(MatchPattern pattern) {
        return new HandlerDeclaration(eventType, handler, pattern, level, isShortCircuit);
    }
}

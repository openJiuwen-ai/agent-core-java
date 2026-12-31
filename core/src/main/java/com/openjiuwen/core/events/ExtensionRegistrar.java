/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import com.openjiuwen.core.events.HandlerDeclaration;

import java.util.List;

/**
 * Collects handler declarations during the prepare stage.
 *
 * <p>The registrar is a staging buffer, not a live bus. Nothing a plugin registers here is visible to
 * dispatch until the platform publishes the accumulated declarations. That separation is what makes
 * plugin enablement atomic: a failed prepare simply discards the buffer.</p>
 *
 * @since 2026-12-17
 */
public interface ExtensionRegistrar {
    /**
     * Registers a handler at {@link com.openjiuwen.core.events.HandlerLevel#USER} with no filter.
     *
     * @param eventType one of the {@code EventTypes} constants
     * @param handler   the handler instance
     */
    void register(String eventType, com.openjiuwen.core.events.EventHandler<?, ?> handler);

    /**
     * Registers a handler with an explicit filter and tier.
     *
     * @param eventType one of the {@code EventTypes} constants
     * @param handler   the handler instance
     * @param pattern   optional filter, {@code null} to match every event of the type
     * @param level     priority tier; {@code CORE} is rejected for plugin code
     * @throws IllegalArgumentException when the tier, or the handler's own override, is not
     *                                  plugin-assignable
     */
    void register(
            String eventType,
            com.openjiuwen.core.events.EventHandler<?, ?> handler,
            com.openjiuwen.core.events.MatchPattern pattern,
            com.openjiuwen.core.events.HandlerLevel level);

    /**
     * Registers a handler with an explicit filter, tier and short-circuit capability.
     *
     * @param eventType    one of the {@code EventTypes} constants
     * @param handler      the handler instance
     * @param pattern      optional filter, {@code null} to match every event of the type
     * @param level        priority tier; {@code CORE} is rejected for plugin code
     * @param isShortCircuit whether a non-null output may terminate the chain
     */
    default void register(
            String eventType,
            com.openjiuwen.core.events.EventHandler<?, ?> handler,
            com.openjiuwen.core.events.MatchPattern pattern,
            com.openjiuwen.core.events.HandlerLevel level,
            boolean isShortCircuit) {
        register(eventType, handler, pattern, level);
    }

    /**
     * Declarations collected so far, in registration order.
     *
     * @return an immutable snapshot of the buffer
     */
    List<HandlerDeclaration> getDeclarations();

    /**
     * Number of declarations collected so far.
     *
     * @return the buffer size
     */
    int size();

    /**
     * Discards every collected declaration, used when a prepare stage fails and must roll back.
     */
    void clear();
}

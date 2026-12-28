/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.time.Duration;
import java.util.List;

/**
 * Central event bus that replaces the per-extension-point registries used previously.
 *
 * <p>Registration returns an opaque handler id which is the only handle needed for later removal.
 * Dispatch walks handlers in {@link HandlerLevel} order and short-circuits as soon as a
 * short-circuit-capable tier yields a non-null output.</p>
 *
 * <p>Implementations must be safe for concurrent use. Registration and dispatch may race, and a
 * dispatch already in flight is expected to observe a consistent snapshot rather than a half-applied
 * batch.</p>
 *
 * @since 2026-12-17
 */
public interface ExtensionEventBus {
    /**
     * Registers a single handler.
     *
     * @param eventType one of the {@link EventTypes} constants
     * @param handler   the handler instance
     * @param pattern   optional filter, {@code null} to match every event of the type
     * @param level     priority tier; must be plugin-assignable when registering on behalf of a plugin
     * @return an opaque handler id suitable for {@link #unregisterEventHandler(String)}
     */
    String registerEventHandler(
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern pattern,
            HandlerLevel level);

    /**
     * Registers a batch of declarations atomically.
     *
     * <p>Either every declaration becomes visible or none does. This is what makes plugin publish
     * all-or-nothing.</p>
     *
     * @param declarations the declarations to publish
     * @return handler ids in the same order as {@code declarations}
     */
    List<String> registerEventHandlers(List<HandlerDeclaration> declarations);

    /**
     * Registers a batch of declarations attributed to an owner.
     *
     * <p>Implementations that do not track ownership fall back to the unowned variant.</p>
     *
     * @param ownerId      the owning plugin id
     * @param declarations the declarations to publish
     * @return handler ids in the same order as {@code declarations}
     */
    default List<String> registerEventHandlers(String ownerId, List<HandlerDeclaration> declarations) {
        return registerEventHandlers(declarations);
    }

    /**
     * Removes a single handler.
     *
     * @param handlerId id previously returned by a registration call
     * @return {@code true} when a handler was removed, {@code false} when the id was unknown
     */
    boolean unregisterEventHandler(String handlerId);

    /**
     * Removes a batch of handlers.
     *
     * @param handlerIds ids to remove; unknown ids are ignored
     * @return the number of handlers actually removed
     */
    int unregisterEventHandlers(List<String> handlerIds);

    /**
     * Atomically swaps an existing generation of handlers for a new one.
     *
     * <p>New handlers are published before old ones are withdrawn, so a dispatch racing with a hot
     * update always finds at least one live handler. The bus generation is bumped by this call.</p>
     *
     * @param oldHandlerIds   handlers to withdraw
     * @param newDeclarations handlers to publish
     * @return handler ids for the newly published handlers
     */
    List<String> replacePublished(
            List<String> oldHandlerIds,
            List<HandlerDeclaration> newDeclarations);

    /**
     * Atomically swaps a generation of handlers for a new one attributed to an owner.
     *
     * @param ownerId         the owning plugin id
     * @param oldHandlerIds   handlers to withdraw
     * @param newDeclarations handlers to publish
     * @return handler ids for the newly published handlers
     */
    default List<String> replacePublished(
            String ownerId,
            List<String> oldHandlerIds,
            List<HandlerDeclaration> newDeclarations) {
        return replacePublished(oldHandlerIds, newDeclarations);
    }

    /**
     * Dispatches an event, blocking until all applicable handlers have run.
     *
     * @param event the event to dispatch
     * @param <I>   input payload type
     * @param <O>   output payload type
     * @return the final output, or {@code null} when no handler produced one
     */
    <I, O> O dispatch(Event<I, O> event);

    /**
     * Dispatches an event with a deadline.
     *
     * <p>The deadline is checked between handlers: a handler that is already running is never
     * interrupted, but once the deadline has passed no further handler is entered.</p>
     *
     * @param event   the event to dispatch
     * @param timeout maximum time to spend in the handler chain
     * @param <I>     input payload type
     * @param <O>     output payload type
     * @return the final output, or {@code null} when no handler produced one
     */
    <I, O> O dispatch(Event<I, O> event, Duration timeout);

    /**
     * Lists live registrations for an event type.
     *
     * @param eventType the event type to inspect, or {@code "*"} for every type
     * @return registrations in dispatch order
     */
    List<HandlerRegistration> getHandlers(String eventType);

    /**
     * Current bus generation, bumped on every hot replacement.
     *
     * @return a monotonically increasing counter starting at zero
     */
    long getGeneration();
}

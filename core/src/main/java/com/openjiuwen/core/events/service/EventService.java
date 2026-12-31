/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.service;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.EventBusImpl;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.events.HandlerDeclaration;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Public facade for the event bus.
 *
 * <p>Host code dispatches events and registers CORE-level handlers through this service. It never
 * touches {@code EventBusImpl} or {@code Registration} directly — those are package-private
 * implementation types.</p>
 *
 * <p>Plugin code does not use this type at all: plugins receive an
 * {@code ExtensionRegistrar} during the prepare phase and never publish to the bus themselves.</p>
 *
 * @since 2026-12-17
 */
public final class EventService {
    private final EventBusImpl eventBus;

    /**
     * Creates a service over a fresh bus.
     */
    public EventService() {
        this(new EventBusImpl());
    }

    /**
     * Creates a service over the given bus, so a host can share one bus between
     * {@code EventService} and {@code PluginService}.
     *
     * @param eventBus the shared bus
     */
    public EventService(EventBusImpl eventBus) {
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
    }

    /**
     * The bus behind this service, for wiring into a {@code PluginService}.
     *
     * @return the shared bus
     */
    public ExtensionEventBus eventBus() {
        return eventBus;
    }

    /**
     * Registers a batch of handler declarations atomically: every handler enters the published
     * snapshot together or none does.
     *
     * @param declarations the declarations collected during the prepare phase
     * @return the handler ids, in declaration order
     */
    public List<String> register(List<HandlerDeclaration> declarations) {
        return eventBus.registerEventHandlers(declarations);
    }

    /**
     * Removes handlers by id.
     *
     * @param handlerIds the ids to remove
     * @return how many were actually removed
     */
    public int unregister(List<String> handlerIds) {
        return eventBus.unregisterEventHandlers(handlerIds);
    }

    /**
     * Publishes replacement handlers and withdraws the old generation in one operation, so dispatch
     * always observes at least one live generation.
     *
     * @param oldHandlerIds   ids of the outgoing handlers
     * @param newDeclarations declarations of the incoming handlers
     * @return the new handler ids, in declaration order
     */
    public List<String> replacePublished(List<String> oldHandlerIds,
                                         List<HandlerDeclaration> newDeclarations) {
        return eventBus.replacePublished(oldHandlerIds, newDeclarations);
    }

    /**
     * Dispatches an event through the handler chain.
     *
     * @param event   the event
     * @param timeout how long the chain may run
     * @param <I>     input type
     * @param <O>     output type
     * @return the chain output, or {@code null} when no handler produced one
     */
    public <I, O> O dispatch(Event<I, O> event, Duration timeout) {
        return eventBus.dispatch(event, timeout);
    }
}

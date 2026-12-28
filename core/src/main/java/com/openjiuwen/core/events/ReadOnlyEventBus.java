/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.time.Duration;
import java.util.List;

/**
 * Read-only view of an {@link ExtensionEventBus}.
 *
 * <p>Mutating operations are rejected, so code holding this handle can inspect live handlers without
 * bypassing the registrar's atomic publish path.</p>
 *
 * @since 2026-12-18
 */
public final class ReadOnlyEventBus implements ExtensionEventBus {
    private final ExtensionEventBus delegate;

    /**
     * Wraps a bus.
     *
     * @param delegate the underlying bus
     */
    public ReadOnlyEventBus(ExtensionEventBus delegate) {
        this.delegate = java.util.Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public String registerEventHandler(String eventType, EventHandler<?, ?> handler,
                                       MatchPattern pattern, HandlerLevel level) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public List<String> registerEventHandlers(List<HandlerDeclaration> declarations) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public List<String> registerEventHandlers(String ownerId, List<HandlerDeclaration> declarations) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public boolean unregisterEventHandler(String handlerId) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public int unregisterEventHandlers(List<String> handlerIds) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public List<String> replacePublished(List<String> oldHandlerIds,
                                         List<HandlerDeclaration> newDeclarations) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public List<String> replacePublished(String ownerId, List<String> oldHandlerIds,
                                         List<HandlerDeclaration> newDeclarations) {
        throw new UnsupportedOperationException("event bus view is read-only; use ExtensionRegistrar");
    }

    @Override
    public <I, O> O dispatch(Event<I, O> event) {
        return delegate.dispatch(event);
    }

    @Override
    public <I, O> O dispatch(Event<I, O> event, Duration timeout) {
        return delegate.dispatch(event, timeout);
    }

    @Override
    public List<HandlerRegistration> getHandlers(String eventType) {
        return delegate.getHandlers(eventType);
    }

    @Override
    public long getGeneration() {
        return delegate.getGeneration();
    }
}

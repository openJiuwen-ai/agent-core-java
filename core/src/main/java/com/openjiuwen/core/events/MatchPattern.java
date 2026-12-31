/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

/**
 * Predicate used to narrow which dispatches reach a given handler.
 *
 * <p>Patterns exist because a single event type such as {@code tool.call} is shared by every tool in
 * the system. Without filtering, a handler interested in one tool would be invoked for all of them.
 * The bus only consults a pattern when the event reports
 * {@link Event#supportsMatchPattern()} as {@code true}.</p>
 *
 * @since 2026-12-17
 */
@FunctionalInterface
public interface MatchPattern {
    /**
     * Tests whether the event should be routed to the handler owning this pattern.
     *
     * @param event the event under dispatch
     * @return {@code true} when the handler should receive the event
     */
    boolean matches(Event<?, ?> event);
}

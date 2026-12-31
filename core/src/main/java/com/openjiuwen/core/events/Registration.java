/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import com.openjiuwen.core.events.EventHandler;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.MatchPattern;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Internal live registration record.
 *
 * <p>Holds the handler itself, unlike the public {@code HandlerRegistration} projection. Also carries
 * the withdrawn flag so that {@link #unregisterEventHandler} can be idempotent and so that a
 * dispatch already iterating a snapshot can skip an entry that was removed mid-flight.</p>
 *
 * <p>The stored {@code level} is the effective tier, already resolved from the handler's own
 * {@code overrideLevel()} at registration time. Resolving once here keeps dispatch free of repeated
 * virtual calls.</p>
 *
 * <p>Ordering within a tier uses {@link #sequence()}, a monotonic counter assigned at registration,
 * rather than the wall-clock timestamp. Coarse clock resolution would otherwise make same-tick
 * registrations indistinguishable and produce nondeterministic dispatch order.</p>
 */
final class Registration {
    private final String handlerId;
    private final String pluginId;
    private final String eventType;
    private final EventHandler<Object, Object> handler;
    private final MatchPattern matchPattern;
    private final HandlerLevel level;
    private final long generation;
    private final long sequence;
    private final boolean isShortCircuit;
    private final Instant registeredAt;
    private final AtomicBoolean active = new AtomicBoolean(true);

    @SuppressWarnings("unchecked")
    Registration(
            String handlerId,
            String pluginId,
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern matchPattern,
            HandlerLevel level,
            long generation,
            long sequence,
            boolean isShortCircuit) {
        this.handlerId = Objects.requireNonNull(handlerId, "handlerId");
        this.pluginId = Objects.requireNonNull(pluginId, "pluginId");
        this.eventType = Objects.requireNonNull(eventType, "eventType");
        this.handler = (EventHandler<Object, Object>) Objects.requireNonNull(handler, "handler");
        this.matchPattern = matchPattern;
        this.level = Objects.requireNonNull(level, "level");
        this.generation = generation;
        this.sequence = sequence;
        this.isShortCircuit = isShortCircuit;
        this.registeredAt = Instant.now();
    }

    Registration(
            String handlerId,
            String pluginId,
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern matchPattern,
            HandlerLevel level,
            long generation,
            long sequence) {
        this(handlerId, pluginId, eventType, handler, matchPattern, level, generation, sequence, true);
    }

    /**
     * Whether a non-null output may terminate the chain at this registration.
     *
     * @return {@code true} when the registration allows short-circuiting
     */
    boolean isShortCircuit() {
        return isShortCircuit;
    }

    String handlerId() {
        return handlerId;
    }

    String pluginId() {
        return pluginId;
    }

    String eventType() {
        return eventType;
    }

    EventHandler<Object, Object> handler() {
        return handler;
    }

    MatchPattern matchPattern() {
        return matchPattern;
    }

    HandlerLevel level() {
        return level;
    }

    long generation() {
        return generation;
    }

    /**
     * Monotonic registration sequence used to order handlers within a tier.
     *
     * <p>Timestamps cannot serve this purpose: {@link Instant#now()} resolution on some platforms is
     * coarser than a millisecond, so two registrations in the same tick would compare equal and
     * dispatch order would silently depend on hash iteration order.</p>
     *
     * @return the registration sequence number
     */
    long sequence() {
        return sequence;
    }

    Instant registeredAt() {
        return registeredAt;
    }

    /**
     * Whether this registration may still be dispatched.
     *
     * @return {@code false} once withdrawn
     */
    boolean isActive() {
        return active.get();
    }

    /**
     * Withdraws the registration. Idempotent: only the first call reports {@code true}.
     *
     * @return {@code true} when this call performed the withdrawal
     */
    boolean deactivate() {
        return active.compareAndSet(true, false);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.time.Instant;
import java.util.Objects;

/**
 * Read-only projection of a live handler registration.
 *
 * <p>Unlike {@link HandlerDeclaration} this type never exposes the handler instance, so it is safe to
 * hand to observability endpoints and to plugin code requesting bus state.</p>
 *
 * @param handlerId    opaque identifier returned by registration
 * @param pluginId     owning plugin, {@code "platform"} for handlers registered by the runtime itself
 * @param eventType    the subscribed event type
 * @param level        effective priority tier
 * @param matchPattern filter in effect, {@code null} when the handler matches everything
 * @param generation   bus generation at registration time
 * @param registeredAt wall-clock registration instant
 */
public record HandlerRegistration(
        String handlerId,
        String pluginId,
        String eventType,
        HandlerLevel level,
        MatchPattern matchPattern,
        long generation,
        Instant registeredAt) {

    public HandlerRegistration {
        Objects.requireNonNull(handlerId, "handlerId");
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(registeredAt, "registeredAt");
    }

    /**
     * Whether this registration is filtered by a pattern.
     *
     * @return {@code true} when a match pattern was supplied
     */
    public boolean isPatternScoped() {
        return matchPattern != null;
    }
}

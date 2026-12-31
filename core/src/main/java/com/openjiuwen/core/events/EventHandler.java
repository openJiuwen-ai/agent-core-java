/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.util.Optional;

/**
 * Processes one event during dispatch.
 *
 * <p>Handlers are chained: the {@code output} argument is whatever the previous handler produced, and
 * the return value becomes the input to the next handler. Returning {@code null} never aborts the
 * chain on its own; it simply means "I have nothing to contribute". Short-circuiting is decided by
 * the bus from {@link HandlerLevel#canShortCircuit()} and a non-null return value.</p>
 *
 * @param <I> input payload type
 * @param <O> output payload type
 */
@FunctionalInterface
public interface EventHandler<I extends Object, O extends Object> {

    /**
     * Handles the event.
     *
     * @param input  the event input payload
     * @param output the output accumulated by the previous handler, may be {@code null}
     * @return the new output, or {@code null} to pass the previous value through unchanged
     */
    O handle(I input, O output);

    /**
     * Per-handler override of the registration tier.
     *
     * <p>Returning an empty {@code Optional} means "use the level supplied at registration time". A
     * present value takes precedence, which lets a plugin ship one handler class and vary its tier per
     * registration site.</p>
     *
     * @return the tier override, empty to defer to the registration level
     */
    default Optional<HandlerLevel> overrideLevel() {
        return Optional.empty();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

/**
 * A dispatchable event flowing through the {@link ExtensionEventBus}.
 *
 * <p>An event carries an immutable input payload and remembers the output produced by a previous
 * dispatch leg so that a handler can receive the accumulated value. Implementations are expected to
 * be immutable and therefore safe to share across threads.</p>
 *
 * @param <I> input payload type
 * @param <O> output payload type
 */
public interface Event<I extends Object, O extends Object> {

    /**
     * Logical event type, always one of the constants declared in {@link EventTypes}.
     *
     * @return the event type discriminator, for example {@code tool.call}
     */
    String eventType();

    /**
     * Immutable input payload for this event.
     *
     * @return the input payload, never {@code null}
     */
    I input();

    /**
     * Output accumulated by a previous dispatch leg.
     *
     * @return the previous output, or {@code null} when this event has not been dispatched yet
     */
    O output();

    /**
     * Attaches the output of the most recent handler so the next handler can read it.
     *
     * <p>Implementations typically return a new instance rather than mutating {@code this}.</p>
     *
     * @param output the output produced by the previous handler, may be {@code null}
     * @return an event instance carrying {@code output}
     */
    Event<I, O> withOutput(O output);

    /**
     * Runtime class of the input payload, used for handler arity validation.
     *
     * @return the input class token
     */
    Class<I> inputType();

    /**
     * Runtime class of the output payload, used for handler arity validation.
     *
     * @return the output class token
     */
    Class<O> outputType();

    /**
     * Whether {@link MatchPattern} filtering is meaningful for this event type.
     *
     * <p>When {@code false} the bus skips pattern evaluation entirely for a faster dispatch path.</p>
     *
     * @return {@code true} when handlers may be filtered by a match pattern
     */
    boolean supportsMatchPattern();
}

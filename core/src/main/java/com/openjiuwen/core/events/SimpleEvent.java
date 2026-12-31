/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.util.Objects;

/**
 * Default immutable {@link Event} implementation.
 *
 * <p>Immutable on purpose: the bus hands the same instance to many handlers and to concurrent
 * dispatches, so mutation would be a data race waiting to happen. {@link #withOutput(Object)} returns
 * a fresh instance instead.</p>
 *
 * @param eventType            event type discriminator
 * @param input                input payload
 * @param output               accumulated output
 * @param inputType            input class token
 * @param outputType           output class token
 * @param isPatternAware       whether pattern filtering applies
 * @param <I>                  input payload type
 * @param <O>                  output payload type
 */
public record SimpleEvent<I, O>(
        String eventType,
        I input,
        O output,
        Class<I> inputType,
        Class<O> outputType,
        boolean isPatternAware) implements Event<I, O> {

    public SimpleEvent {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(inputType, "inputType");
        Objects.requireNonNull(outputType, "outputType");
    }

    @Override
    public boolean supportsMatchPattern() {
        return isPatternAware;
    }

    /**
     * Creates an event with no accumulated output and no pattern support.
     *
     * @param eventType  event type discriminator
     * @param input      input payload
     * @param inputType  input class token
     * @param outputType output class token
     * @param <I>        input payload type
     * @param <O>        output payload type
     * @return a new event
     */
    public static <I, O> SimpleEvent<I, O> of(
            String eventType, I input, Class<I> inputType, Class<O> outputType) {
        return new SimpleEvent<>(eventType, input, null, inputType, outputType, false);
    }

    /**
     * Creates a pattern-aware event with no accumulated output.
     *
     * @param eventType  event type discriminator
     * @param input      input payload
     * @param inputType  input class token
     * @param outputType output class token
     * @param <I>        input payload type
     * @param <O>        output payload type
     * @return a new event that supports match pattern filtering
     */
    public static <I, O> SimpleEvent<I, O> patternAware(
            String eventType, I input, Class<I> inputType, Class<O> outputType) {
        return new SimpleEvent<>(eventType, input, null, inputType, outputType, true);
    }

    @Override
    public Event<I, O> withOutput(O newOutput) {
        return new SimpleEvent<>(eventType, input, newOutput, inputType, outputType, isPatternAware);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import java.util.Objects;

/**
 * Optional hook invoked around plugin handler execution.
 *
 * <p>The bus calls {@link #enter(String)} before invoking a handler owned by a plugin and
 * {@link #exit(String)} after it returns. A coordinator uses this to track in-flight calls so a
 * plugin can be drained before its class loader is closed.</p>
 *
 * @since 2026-12-18
 */
public interface InvocationGate {
    /** Gate that performs no accounting. */
    InvocationGate NOOP = new InvocationGate() {
        @Override
        public boolean enter(String ownerId) {
            return true;
        }

        @Override
        public void exit(String ownerId) {
        }
    };

    /**
     * Registers the start of a plugin invocation.
     *
     * @param ownerId the owning plugin id
     * @return {@code true} when the invocation may proceed, {@code false} when it must be skipped
     */
    boolean enter(String ownerId);

    /**
     * Registers the end of a plugin invocation.
     *
     * @param ownerId the owning plugin id
     */
    void exit(String ownerId);

    /**
     * Wraps two callbacks as a gate.
     *
     * @param enter callback returning whether the invocation may proceed
     * @param exit  callback invoked after the handler returns
     * @return a gate delegating to the callbacks
     */
    static InvocationGate of(java.util.function.Predicate<String> enter, java.util.function.Consumer<String> exit) {
        Objects.requireNonNull(enter, "enter");
        Objects.requireNonNull(exit, "exit");
        return new InvocationGate() {
            @Override
            public boolean enter(String ownerId) {
                return enter.test(ownerId);
            }

            @Override
            public void exit(String ownerId) {
                exit.accept(ownerId);
            }
        };
    }
}

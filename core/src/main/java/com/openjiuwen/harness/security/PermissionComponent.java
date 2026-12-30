/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import java.util.Map;

/**
 * One check the {@link PermissionEngine} asks before it answers a call.
 *
 * <p>The engine keeps a list of components and asks each one in turn. A component answers on its own: it reads the
 * tool and its arguments, does not call another component, and does not share state with one. The engine merges the
 * answers and keeps the strictest, so a component can make a call stricter and never looser.
 *
 * <p>A component answers {@code null} when it has nothing to say about a call. It throws when it cannot finish its
 * check; the engine turns that into a refusal, so an unfinished check never lets a call through.
 *
 * @since 0.1.19
 */
@FunctionalInterface
public interface PermissionComponent {

    /**
     * The name a component is known by in the reason of a refusal and in the log.
     *
     * @return the name of this component
     */
    default String name() {
        return getClass().getSimpleName();
    }

    /**
     * Judges one tool call.
     *
     * @param toolName the name of the tool
     * @param toolArgs the arguments of the call
     * @return the judgement, or {@code null} when this component has nothing to say about the call
     */
    PermissionResult evaluate(String toolName, Map<String, Object> toolArgs);
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.lifecycle;

/**
 * Observer for plugin lifecycle transitions.
 *
 * <p>Used for audit logging, metrics and operational tooling. Notification happens synchronously on
 * the thread driving the transition, so implementations must not block and must not call back into
 * the plugin manager.</p>
 *
 * @since 2026-12-17
 */
@FunctionalInterface
public interface PluginLifecycleListener {
    /**
     * Called once per state transition.
     *
     * <p>An exception thrown here is logged and swallowed; it cannot abort the transition that
     * already happened.</p>
     *
     * @param event the transition details
     */
    void onTransition(PluginLifecycleEvent event);
}

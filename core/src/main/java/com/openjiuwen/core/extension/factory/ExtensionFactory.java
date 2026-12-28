/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.factory;

import com.openjiuwen.core.events.ExtensionRegistrar;
import com.openjiuwen.core.extension.context.PluginContext;

/**
 * The single entry point of a plugin.
 *
 * <p>A plugin ships one implementation of this interface, named in its descriptor. The platform
 * instantiates it with the plugin's own class loader, calls {@link #create} exactly once per enable,
 * and calls {@link #destroy} once after the plugin has been drained.</p>
 *
 * <p>This replaces the four-callback lifecycle of the previous design. Installation and uninstall are
 * owned by the platform rather than the plugin, so only creation and destruction remain.</p>
 *
 * @since 2026-12-17
 */
public interface ExtensionFactory {
    /**
     * Creates the extension and declares its handlers.
     *
     * <p>Implementations should do all registration through {@code registrar}. Mutating shared
     * platform state directly here defeats the atomic publish guarantee.</p>
     *
     * @param context   runtime environment for this plugin
     * @param registrar staging buffer for handler declarations
     * @throws Exception when the plugin cannot initialize; the platform will abort the enable
     */
    void create(PluginContext context, ExtensionRegistrar registrar) throws Exception;

    /**
     * Releases resources held by the extension.
     *
     * <p>Called after every in-flight invocation has completed, so it is safe to close connections and
     * shut down executors here. Exceptions are logged and swallowed.</p>
     */
    default void destroy() {
    }
}

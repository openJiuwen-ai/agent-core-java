/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.model;

/**
 * Why a plugin is being restarted.
 *
 * @since 2026-12-17
 */
public enum RestartReason {
    /** A new artifact is replacing the running one. */
    HOT_UPDATE,

    /** The plugin failed and is being brought back. */
    CRASH_RECOVERY,

    /** An operator requested the restart. */
    MANUAL,

    /** A dependency changed and the plugin must reload against it. */
    DEPENDENCY_CHANGED,

    /** The plugin configuration changed. */
    CONFIG_CHANGED
}

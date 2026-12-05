/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

/**
 * Lifecycle state of the super agent runtime.
 *
 * @since 0.1.17
 */
public enum SuperAgentState {
    CREATED,
    RUNNING,
    STOPPING,
    STOPPED,
    FAILED
}

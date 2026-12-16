/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

/**
 * Severity assigned by a liveness detector.
 *
 * @since 0.1.17
 */
public enum Severity {
    INFO,
    SUSPECT,
    STALLED,
    VIOLATION
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

/**
 * Verdict of the optional model judge.
 *
 * @since 0.1.17
 */
public enum SentinelVerdict {
    CONTINUE,
    STEER,
    RESTART,
    ESCALATE,
    ABORT
}

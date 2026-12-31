/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

/**
 * Kind of environment event accepted by the inbox.
 *
 * @since 0.1.17
 */
public enum TriggerKind {
    IM_MESSAGE,
    ISSUE_COMMENT,
    REVIEW_COMMENT,
    PIPELINE_RESULT,
    WEBHOOK,
    SCHEDULED_TICK,
    STATE_WAKE,
    BACKGROUND_RESULT
}

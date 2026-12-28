/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

/**
 * Output payload for {@code turn.step}.
 *
 * @param answer     assistant answer text for the step
 * @param stopReason why generation stopped, for example {@code end_turn} or {@code tool_use}
 */
public record TurnStepOutput(String answer, String stopReason) {
}

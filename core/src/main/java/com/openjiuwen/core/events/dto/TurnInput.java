/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.List;

/**
 * Input payload for {@code turn.step} and {@code turn.complete}.
 *
 * @param turnId  identifier of the conversational turn
 * @param role    role producing the step, for example {@code assistant}
 * @param content textual content of the step
 * @param indexes zero-based step indexes included in this payload
 */
public record TurnInput(String turnId, String role, String content, List<Integer> indexes) {

    public TurnInput {
        indexes = indexes == null ? List.of() : List.copyOf(indexes);
    }
}

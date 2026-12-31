/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import java.util.List;
import java.util.Map;

/**
 * Read-only parent-session view of subagents and their qa history.
 *
 * <p>Mirrors {@code SubagentSnapshot} in
 * {@code openjiuwen/harness/subagent_runtime/models.py}. {@code cursor} is the continuation token
 * for the next page and is {@code null} on the last page.</p>
 *
 * @param subagents status payload of every live and closed subagent
 * @param turns turn page
 * @param activities activity page
 * @param cursor continuation token, or {@code null} when no further page exists
 * @since 0.1.19
 */
public record SubagentSnapshot(List<Map<String, Object>> subagents, List<SubagentTurn> turns,
        List<SubagentActivity> activities, String cursor) {

    /**
     * Creates an immutable copy of the given lists.
     */
    public SubagentSnapshot {
        subagents = subagents == null ? List.of() : List.copyOf(subagents);
        turns = turns == null ? List.of() : List.copyOf(turns);
        activities = activities == null ? List.of() : List.copyOf(activities);
    }
}

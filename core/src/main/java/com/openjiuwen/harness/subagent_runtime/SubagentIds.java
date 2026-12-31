/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import java.util.UUID;

/**
 * Identifier generation for subagent instances and turns.
 *
 * <p>Mirrors Python's {@code new_task_id} and {@code build_subagent_id} in
 * {@code openjiuwen/harness/subagent_runtime/ids.py}, which in turn stays aligned with
 * {@code TaskTool.buildSubSessionId}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentIds {

    private static final int SHORT_ID_LENGTH = 8;

    private SubagentIds() {
    }

    /**
     * Returns a new opaque task identifier.
     *
     * @return 32 hex characters without separators
     */
    public static String newTaskId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Builds a subagent session id.
     *
     * @param parentSessionId parent product session id
     * @param subagentType requested subagent type
     * @param sticky whether the child reuses one stable cache identity across calls
     * @return {@code parent_sub_type} for sticky types, otherwise a variant with a random suffix
     */
    public static String buildSubagentId(String parentSessionId, String subagentType, boolean sticky) {
        String parent = parentSessionId == null ? "" : parentSessionId;
        String normalizedType = subagentType == null ? "" : subagentType.strip();
        if (sticky) {
            return parent + "_sub_" + normalizedType;
        }
        return parent + "_sub_" + normalizedType + "_" + shortId();
    }

    /**
     * Returns a short random suffix used to disambiguate non-sticky ids.
     *
     * @return 8 hex characters
     */
    public static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, SHORT_ID_LENGTH);
    }

    /**
     * Returns the trailing short id of a session id, used for thread naming.
     *
     * @param sessionId session id, may be {@code null}
     * @return at most 8 trailing characters, never {@code null}
     */
    public static String shortSuffix(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return "unknown";
        }
        int start = Math.max(0, sessionId.length() - SHORT_ID_LENGTH);
        return sessionId.substring(start);
    }
}

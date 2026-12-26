/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One delegated approval request: a child agent asks the owning session's user to decide something.
 *
 * <p>Mirrors {@code SubagentApprovalRequest} in
 * {@code openjiuwen/harness/security/skill_authorization/subagent_approval_registry.py}.</p>
 *
 * @param approvalId unique id of the request, {@code subagent_<kind>_<uuid>}
 * @param kind what is being approved
 * @param sessionId session that owns the request
 * @param agentScopeId agent scope that asked, or {@code main}
 * @param toolCallId tool call the request belongs to
 * @param payload card shown to the user
 * @param createdAtMillis creation time in epoch milliseconds
 */
public record SubagentApprovalRequest(String approvalId, SubagentApprovalKind kind, String sessionId,
        String agentScopeId, String toolCallId, Map<String, Object> payload, long createdAtMillis) {
    public SubagentApprovalRequest {
        payload = payload == null ? new LinkedHashMap<>() : SkillJson.deepCopy(payload);
    }

    /**
     * Returns a copy whose payload shares no container with this request.
     *
     * @return a copy whose payload shares no container with this request
     */
    public SubagentApprovalRequest copy() {
        return new SubagentApprovalRequest(approvalId, kind, sessionId, agentScopeId, toolCallId, payload,
                createdAtMillis);
    }
}

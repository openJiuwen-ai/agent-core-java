/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

/**
 * The authorization scope of the request running on the current thread: the permission decision reads the active
 * grant of this scope.
 *
 * <p>Mirrors {@code SkillAuthorizationContext} in
 * {@code openjiuwen/harness/security/skill_authorization/composer.py}.</p>
 *
 * @param sessionId session that owns the scope
 * @param agentScopeId agent scope inside the session; the main agent uses {@code main}
 * @param requestId id of the request, for correlation; may be empty
 */
public record SkillAuthorizationContext(String sessionId, String agentScopeId, String requestId) {
    public SkillAuthorizationContext {
        sessionId = sessionId == null ? "" : sessionId.strip();
        agentScopeId = agentScopeId == null ? "" : agentScopeId.strip();
        requestId = requestId == null ? "" : requestId.strip();
    }
}

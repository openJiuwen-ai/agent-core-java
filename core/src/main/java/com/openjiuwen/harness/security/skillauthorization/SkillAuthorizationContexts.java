/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.Optional;

/**
 * Thread-bound binding of the {@link SkillAuthorizationContext} of the request in progress.
 *
 * <p>The binding is thread bound, not inherited: a pooled worker thread never carries one request's scope into
 * the next. A nested binding restores the outer one when closed.</p>
 *
 * <p>Mirrors the request-level functions of
 * {@code openjiuwen/harness/security/skill_authorization/composer.py}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillAuthorizationContexts {
    private static final ThreadLocal<SkillAuthorizationContext> CURRENT = new ThreadLocal<>();

    private SkillAuthorizationContexts() {
    }

    /**
     * Returns the context of the current request when one is bound.
     *
     * @return the context of the current request, or an empty optional when none is bound
     */
    public static Optional<SkillAuthorizationContext> get() {
        return Optional.ofNullable(CURRENT.get());
    }

    /**
     * Binds the authorization scope of a request.
     *
     * @param sessionId session that owns the scope
     * @param agentScopeId agent scope inside the session
     * @param requestId id of the request, or {@code null}
     * @return the binding to close when the request ends; closing restores the previous context
     */
    public static Binding setup(String sessionId, String agentScopeId, String requestId) {
        SkillAuthorizationContext previous = CURRENT.get();
        CURRENT.set(new SkillAuthorizationContext(sessionId, agentScopeId, requestId));
        return new Binding(previous);
    }

    /**
     * A binding that restores the context that was in place when it was opened.
     */
    public static final class Binding implements AutoCloseable {
        private final SkillAuthorizationContext previous;
        private boolean isClosed;

        private Binding(SkillAuthorizationContext previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (isClosed) {
                return;
            }
            isClosed = true;
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.a2a;

/**
 * Thrown when the installed {@link A2AOutboundPolicy} does not permit an outbound call.
 *
 * @since 0.1.19
 */
public class A2AAccessDeniedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param operation the refused operation
     * @param reason why the policy refused it, or {@code null}
     */
    public A2AAccessDeniedException(String operation, String reason) {
        super("Outbound A2A call is not permitted: operation=" + operation + (reason == null || reason.isBlank()
                ? "" : " reason=" + reason));
    }
}

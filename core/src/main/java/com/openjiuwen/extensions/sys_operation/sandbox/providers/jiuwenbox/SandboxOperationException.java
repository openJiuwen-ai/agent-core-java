/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox;

/**
 * Exception thrown when a sandbox operation fails on the jiuwenbox server.
 *
 * @version 1.0
 * @since 0.1.7
 * @deprecated 遗留实现的异常类型，随 {@code providers.jiuwenbox} 整包废弃；新代码请使用
 *             {@code com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.JiuwenBoxHttpException}。
 */
@Deprecated(since = "0.1.19")
public class SandboxOperationException extends RuntimeException {
    /**
     * SandboxOperationException.
     * 
     * @param message message
     * @since 0.1.7
     */
    public SandboxOperationException(String message) {
        super(message);
    }

    /**
     * Constructs a SandboxOperationException with a detail message and cause.
     * 
     * @param message the detail message
     * @param cause the underlying cause
     * @since 0.1.7
     */
    public SandboxOperationException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Constructs a SandboxOperationException with a cause.
     * 
     * @param cause the underlying cause
     * @since 0.1.7
     */
    public SandboxOperationException(Throwable cause) {
        super(cause);
    }
}

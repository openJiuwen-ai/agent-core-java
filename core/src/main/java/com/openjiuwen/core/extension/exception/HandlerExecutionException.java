/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.exception;

/**
 * Raised when a handler throws during dispatch.
 *
 * <p>The bus catches handler failures and continues the chain rather than failing the whole dispatch,
 * but it still needs a carrier type for the recorded failure and for callers that opt into fail-fast
 * behaviour.</p>
 *
 * @since 2026-12-17
 */
public class HandlerExecutionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Identifier of the handler that failed. */
    private final String handlerId;

    /** Event type under dispatch when the failure happened. */
    private final String eventType;

    /**
     * Creates the exception.
     *
     * @param handlerId id of the failing handler
     * @param eventType event type being dispatched
     * @param cause     the exception thrown by the handler
     */
    public HandlerExecutionException(String handlerId, String eventType, Throwable cause) {
        super("handler " + handlerId + " failed while dispatching " + eventType, cause);
        this.handlerId = handlerId;
        this.eventType = eventType;
    }

    /**
     * Identifier of the failing handler.
     *
     * @return the handler id
     */
    public String handlerId() {
        return handlerId;
    }

    /**
     * Event type under dispatch.
     *
     * @return the event type
     */
    public String eventType() {
        return eventType;
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

/**
 * Stable errors for the realtime multimodal path.
 *
 * <p>The design forbids silent degradation: when the external API is absent or
 * the user has not authorized capture, the caller must see a stable error.</p>
 *
 * @since 0.1.17
 */
public final class RealtimeUnavailableException extends RuntimeException {
    /** The host has not bound a realtime API adapter. */
    public static final String API_UNAVAILABLE = "REALTIME_API_UNAVAILABLE";

    /** The user did not authorize microphone, camera or screen capture. */
    public static final String NOT_AUTHORIZED = "MODALITY_NOT_AUTHORIZED";

    /** The realtime session is not open. */
    public static final String SESSION_CLOSED = "REALTIME_SESSION_CLOSED";

    /** The frame budget for the current minute is exhausted. */
    public static final String FRAME_BUDGET_EXCEEDED = "REALTIME_FRAME_BUDGET_EXCEEDED";

    private final String code;

    /**
     * Create an exception.
     *
     * @param code stable error code
     * @param message human-readable message
     */
    public RealtimeUnavailableException(String code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * Stable error code.
     *
     * @return the stable error code of this exception
     */
    public String code() {
        return code;
    }
}

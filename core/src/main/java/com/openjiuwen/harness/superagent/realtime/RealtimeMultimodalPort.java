/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Adapter for an external full-duplex multimodal API.
 *
 * <p>The super agent module does not implement speech recognition, voice activity
 * detection or video sampling. The host provides an adapter that converts audio,
 * images and video frames into streaming text.</p>
 *
 * @since 0.1.17
 */
public interface RealtimeMultimodalPort extends AutoCloseable {

    /**
     * Open one session.
     *
     * @param spec session parameters
     * @param sink receives modality events on the transport thread
     * @return open session
     */
    RealtimeSession open(SessionSpec spec, Consumer<ModalityEvent> sink);

    @Override
    default void close() {
        // Adapter-specific cleanup; implementations override when needed.
    }

    /**
     * Session parameters.
     *
     * @param tenantId tenant identifier
     * @param userId user identifier
     * @param sessionId super agent session identifier
     * @param language preferred language, or {@code null}
     * @param options adapter-specific options
     */
    record SessionSpec(String tenantId, String userId, String sessionId, String language,
                       Map<String, Object> options) {

        public SessionSpec {
            sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
            options = options == null ? Map.of() : Map.copyOf(options);
        }
    }
}

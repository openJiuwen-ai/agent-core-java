/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.events;

import com.openjiuwen.harness.subagent_runtime.SubagentRuntimeConfig;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Emits full-fidelity subagent transcript messages to the parent session stream.
 *
 * <p>Mirrors {@code TranscriptEmitter} in
 * {@code openjiuwen/harness/subagent_runtime/transcript_events.py}: it honours the
 * {@code enableTranscriptStream} switch and hands the payload to
 * {@link SubagentEventDispatcher}, which owns ordering and the write-failure circuit breaker.</p>
 *
 * @since 0.1.19
 */
public final class TranscriptEmitter {

    /** Event type of one subagent transcript message. */
    public static final String SUBAGENT_MESSAGE_EVENT_TYPE = "subagent_message";

    private final SubagentEventDispatcher dispatcher;
    private final boolean enabled;

    /**
     * Creates an emitter writing through the given dispatcher.
     *
     * @param dispatcher ordered parent-stream dispatcher
     * @param config runtime configuration, transcript streaming stays off when {@code null}
     */
    public TranscriptEmitter(SubagentEventDispatcher dispatcher, SubagentRuntimeConfig config) {
        this.dispatcher = dispatcher;
        this.enabled = config != null && config.enableTranscriptStream();
    }

    /**
     * Builds the external transcript payload.
     *
     * @param message transcript message, may be {@code null}
     * @return message map, empty when {@code null}
     */
    public static Map<String, Object> buildMessagePayload(SubagentMessage message) {
        return message == null ? new LinkedHashMap<>() : message.toMap();
    }

    /**
     * Offers one transcript message to the parent session stream.
     *
     * @param message transcript message; ignored when {@code null}, stream is off or channel disabled
     */
    public void emit(SubagentMessage message) {
        if (message == null || dispatcher == null || !enabled) {
            return;
        }
        dispatcher.offerTranscript(message);
    }

    /**
     * Reports whether the transcript channel stopped after repeated write failures.
     *
     * @return {@code true} once the channel was disabled
     */
    public boolean disabled() {
        return dispatcher != null && dispatcher.transcriptDisabled();
    }
}

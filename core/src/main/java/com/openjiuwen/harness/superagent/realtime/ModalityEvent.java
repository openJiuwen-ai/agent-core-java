/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

/**
 * Events produced by the realtime multimodal API.
 *
 * <p>Partial transcripts are for the UI only; final transcripts enter the model.
 * Speech start drives barge-in.</p>
 *
 * @since 0.1.17
 */
public sealed interface ModalityEvent {
    /**
     * Timestamp in milliseconds from the session start.
     *
     * @return the timestamp in milliseconds from the session start
     */
    long timestampMs();

    /** Streaming, not yet final transcription. */
    record PartialTranscript(String text, long timestampMs) implements ModalityEvent {
    }

    /** Final transcription; becomes a user message. */
    record FinalTranscript(String text, long timestampMs) implements ModalityEvent {
    }

    /** Text description of an image or video frame. */
    record VisualDescription(String text, String mediaRef, long timestampMs) implements ModalityEvent {
    }

    /** The user started speaking; stop playback immediately. */
    record SpeechStarted(long timestampMs) implements ModalityEvent {
    }

    /** The user stopped speaking; end of the current turn. */
    record SpeechEnded(long timestampMs) implements ModalityEvent {
    }

    /** Provider or transport failure. */
    record ModalityError(String code, String message, long timestampMs) implements ModalityEvent {
    }
}

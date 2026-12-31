/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Maps external realtime events onto the super agent input path.
 *
 * <p>Rules encoded here:</p>
 * <ul>
 *   <li>partial transcripts go to captions only and never reach the model;</li>
 *   <li>final transcripts enter the same ingress path as typed text;</li>
 *   <li>visual descriptions carry a {@code media://} reference, never raw media;</li>
 *   <li>speech start stops playback immediately (barge-in);</li>
 *   <li>a disconnect ends the session instead of pretending to stay live;</li>
 *   <li>capture requires explicit authorization for every session.</li>
 * </ul>
 *
 * @since 0.1.17
 */
public final class RealtimeTurnBridge implements AutoCloseable {
    /** Default video frame budget per minute. */
    public static final int DEFAULT_MAX_FRAMES_PER_MINUTE = 12;

    private final RealtimeMultimodalPort port;
    private final Consumer<String> captionSink;
    private final Consumer<TurnInput> turnSink;
    private final Runnable speechStartedHandler;
    private final Consumer<ModalityEvent.ModalityError> errorSink;
    private final Clock clock;
    private final int maxFramesPerMinute;
    private final Deque<Instant> frameTimes = new ArrayDeque<>();

    private volatile RealtimeSession session;
    private volatile boolean isLive;

    /**
     * Create a bridge.
     *
     * @param port realtime adapter; {@code null} means the capability is unavailable
     * @param captionSink receives partial transcripts for subtitles only
     * @param turnSink receives final texts and visual descriptions
     * @param speechStartedHandler stops playback immediately; may be {@code null}
     * @param errorSink receives provider errors; may be {@code null}
     * @param clock clock used for the frame budget
     * @param maxFramesPerMinute video frame budget; at least 1
     */
    public RealtimeTurnBridge(RealtimeMultimodalPort port,
                              Consumer<String> captionSink,
                              Consumer<TurnInput> turnSink,
                              Runnable speechStartedHandler,
                              Consumer<ModalityEvent.ModalityError> errorSink,
                              Clock clock,
                              int maxFramesPerMinute) {
        this.port = port;
        this.captionSink = Objects.requireNonNull(captionSink, "captionSink must not be null");
        this.turnSink = Objects.requireNonNull(turnSink, "turnSink must not be null");
        this.speechStartedHandler = speechStartedHandler == null ? () -> { } : speechStartedHandler;
        this.errorSink = errorSink == null ? ignored -> { } : errorSink;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (maxFramesPerMinute < 1) {
            throw new IllegalArgumentException("maxFramesPerMinute must be at least 1");
        }
        this.maxFramesPerMinute = maxFramesPerMinute;
    }

    /**
     * Whether a realtime adapter is bound.
     *
     * @return {@code true} when a realtime adapter is available
     */
    public boolean available() {
        return port != null;
    }

    /**
     * Whether a session is currently live.
     *
     * @return {@code true} when a realtime session is open
     */
    public boolean isLive() {
        return isLive;
    }

    /**
     * Open a session.
     *
     * @param spec session parameters
     * @param isCaptureAuthorized whether the user authorized this session's capture
     * @return the open session
     */
    public synchronized RealtimeSession start(RealtimeMultimodalPort.SessionSpec spec, boolean isCaptureAuthorized) {
        if (port == null) {
            throw new RealtimeUnavailableException(RealtimeUnavailableException.API_UNAVAILABLE,
                    "no realtime multimodal adapter is bound");
        }
        if (!isCaptureAuthorized) {
            throw new RealtimeUnavailableException(RealtimeUnavailableException.NOT_AUTHORIZED,
                    "microphone, camera or screen capture was not authorized");
        }
        if (session != null) {
            session.close();
        }
        session = port.open(spec, this::onEvent);
        isLive = true;
        return session;
    }

    /**
     * Send audio to the adapter.
     *
     * @param pcm audio payload
     * @param timestampMs capture timestamp in milliseconds
     */
    public void sendAudio(ByteBuffer pcm, long timestampMs) {
        requireSession().sendAudio(pcm, timestampMs);
    }

    /**
     * Send one image to the adapter.
     *
     * @param image image payload
     * @param timestampMs capture timestamp in milliseconds
     */
    public void sendImage(ByteBuffer image, long timestampMs) {
        requireSession().sendImage(image, timestampMs);
    }

    /**
     * Send one video frame, subject to the per-minute budget.
     *
     * @param frame video frame payload
     * @param timestampMs capture timestamp in milliseconds
     */
    public void sendVideoFrame(ByteBuffer frame, long timestampMs) {
        if (!reserveFrame()) {
            throw new RealtimeUnavailableException(RealtimeUnavailableException.FRAME_BUDGET_EXCEEDED,
                    "video frame budget of " + maxFramesPerMinute + " per minute is exhausted");
        }
        requireSession().sendVideoFrame(frame, timestampMs);
    }

    /**
     * Send typed text through the same realtime link.
     *
     * @param text text to send
     */
    public void sendText(String text) {
        requireSession().sendText(text);
    }

    @Override
    public synchronized void close() {
        isLive = false;
        RealtimeSession current = session;
        session = null;
        if (current != null) {
            current.close();
        }
    }

    private RealtimeSession requireSession() {
        RealtimeSession current = session;
        if (current == null || !isLive) {
            throw new RealtimeUnavailableException(RealtimeUnavailableException.SESSION_CLOSED,
                    "realtime session is not open");
        }
        return current;
    }

    private void onEvent(ModalityEvent event) {
        if (event instanceof ModalityEvent.PartialTranscript partial) {
            captionSink.accept(partial.text());
            return;
        }
        if (event instanceof ModalityEvent.FinalTranscript transcript) {
            turnSink.accept(new TurnInput(transcript.text(), null));
            return;
        }
        if (event instanceof ModalityEvent.VisualDescription description) {
            turnSink.accept(new TurnInput(description.text(), "media://" + description.mediaRef()));
            return;
        }
        if (event instanceof ModalityEvent.SpeechStarted) {
            speechStartedHandler.run();
            return;
        }
        if (event instanceof ModalityEvent.SpeechEnded) {
            return;
        }
        if (event instanceof ModalityEvent.ModalityError error) {
            // End the session instead of pretending to stay live.
            close();
            errorSink.accept(error);
        }
    }

    private boolean reserveFrame() {
        Instant now = clock.instant();
        synchronized (frameTimes) {
            while (!frameTimes.isEmpty()
                    && Duration.between(frameTimes.peekFirst(), now).compareTo(Duration.ofMinutes(1)) >= 0) {
                frameTimes.pollFirst();
            }
            if (frameTimes.size() >= maxFramesPerMinute) {
                return false;
            }
            frameTimes.addLast(now);
            return true;
        }
    }

    /**
     * Text that enters the model, with an optional media reference.
     *
     * @param text transcript or visual description
     * @param mediaUri {@code media://} reference for visual inputs, or {@code null}
     */
    public record TurnInput(String text, String mediaUri) {
        public TurnInput {
            text = text == null ? "" : text;
        }
    }
}

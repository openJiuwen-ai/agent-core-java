/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RealtimeTurnBridgeTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final RealtimeMultimodalPort.SessionSpec SPEC =
            new RealtimeMultimodalPort.SessionSpec("tenant-1", "user-1", "session-1", "zh", Map.of());

    private final List<String> captions = new ArrayList<>();
    private final List<RealtimeTurnBridge.TurnInput> turns = new ArrayList<>();
    private final List<ModalityEvent.ModalityError> errors = new ArrayList<>();
    private final AtomicInteger bargeIns = new AtomicInteger();
    private final AtomicReference<Consumer<ModalityEvent>> eventSink = new AtomicReference<>();

    private RealtimeMultimodalPort port;
    private RealtimeSession session;

    @BeforeEach
    void setUp() {
        port = mock(RealtimeMultimodalPort.class);
        session = mock(RealtimeSession.class);
        when(port.open(eq(SPEC), any())).thenAnswer(invocation -> {
            eventSink.set(invocation.getArgument(1));
            return session;
        });
    }

    @Test
    void noAdapterFailsWithApiUnavailableCode() {
        RealtimeTurnBridge bridge = new RealtimeTurnBridge(null, captions::add, turns::add, null, null, CLOCK, 12);

        RealtimeUnavailableException error = expectUnavailable(() -> bridge.start(SPEC, true));

        assertThat(error.code()).isEqualTo(RealtimeUnavailableException.API_UNAVAILABLE);
        assertThat(bridge.available()).isFalse();
        assertThat(bridge.isLive()).isFalse();
    }

    @Test
    void captureWithoutAuthorizationFailsWithNotAuthorizedCode() {
        RealtimeTurnBridge bridge = bridge(12);

        RealtimeUnavailableException error = expectUnavailable(() -> bridge.start(SPEC, false));

        assertThat(error.code()).isEqualTo(RealtimeUnavailableException.NOT_AUTHORIZED);
        assertThat(error).hasMessageContaining("not authorized");
        verifyNoInteractions(port);
        assertThat(bridge.isLive()).isFalse();
    }

    @Test
    void startOpensAdapterSessionAndMarksLive() {
        RealtimeTurnBridge bridge = bridge(12);

        RealtimeSession opened = bridge.start(SPEC, true);

        assertThat(opened).isSameAs(session);
        assertThat(bridge.available()).isTrue();
        assertThat(bridge.isLive()).isTrue();
        verify(port).open(eq(SPEC), any());
    }

    @Test
    void partialTranscriptOnlyReachesCaptions() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);

        emit(new ModalityEvent.PartialTranscript("hel", 120L));

        assertThat(captions).containsExactly("hel");
        assertThat(turns).isEmpty();
    }

    @Test
    void finalTranscriptBecomesTurnInput() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);

        emit(new ModalityEvent.FinalTranscript("hello", 240L));

        assertThat(turns).containsExactly(new RealtimeTurnBridge.TurnInput("hello", null));
        assertThat(captions).isEmpty();
    }

    @Test
    void visualDescriptionCarriesMediaUriOnly() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);

        emit(new ModalityEvent.VisualDescription("a cat on a mat", "img-1", 300L));

        assertThat(turns).containsExactly(new RealtimeTurnBridge.TurnInput("a cat on a mat", "media://img-1"));
    }

    @Test
    void speechStartedTriggersBargeInAndSpeechEndedIsIgnored() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);

        emit(new ModalityEvent.SpeechStarted(410L));
        emit(new ModalityEvent.SpeechEnded(430L));

        assertThat(bargeIns.get()).isEqualTo(1);
        assertThat(turns).isEmpty();
        assertThat(errors).isEmpty();
    }

    @Test
    void modalityErrorClosesSessionAndReportsError() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);
        ModalityEvent.ModalityError error = new ModalityEvent.ModalityError("E_AUDIO", "stream failed", 500L);

        emit(error);

        assertThat(errors).containsExactly(error);
        assertThat(bridge.isLive()).isFalse();
        verify(session).close();
        RealtimeUnavailableException closed = expectUnavailable(() -> bridge.sendText("typed"));
        assertThat(closed.code()).isEqualTo(RealtimeUnavailableException.SESSION_CLOSED);
    }

    @Test
    void sendMethodsDelegateToOpenSession() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);
        ByteBuffer audio = ByteBuffer.allocate(4);
        ByteBuffer image = ByteBuffer.allocate(4);
        ByteBuffer frame = ByteBuffer.allocate(4);

        bridge.sendAudio(audio, 10L);
        bridge.sendImage(image, 20L);
        bridge.sendText("typed");
        bridge.sendVideoFrame(frame, 30L);

        verify(session).sendAudio(audio, 10L);
        verify(session).sendImage(image, 20L);
        verify(session).sendText("typed");
        verify(session).sendVideoFrame(frame, 30L);
    }

    @Test
    void sendingWithoutOpenSessionFailsWithSessionClosed() {
        RealtimeTurnBridge bridge = bridge(12);

        RealtimeUnavailableException beforeStart =
                expectUnavailable(() -> bridge.sendAudio(ByteBuffer.allocate(4), 1L));
        assertThat(beforeStart.code()).isEqualTo(RealtimeUnavailableException.SESSION_CLOSED);

        bridge.start(SPEC, true);
        bridge.close();

        RealtimeUnavailableException afterClose = expectUnavailable(() -> bridge.sendText("typed"));
        assertThat(afterClose.code()).isEqualTo(RealtimeUnavailableException.SESSION_CLOSED);
    }

    @Test
    void videoFrameBudgetIsEnforced() {
        RealtimeTurnBridge bridge = bridge(2);
        bridge.start(SPEC, true);
        ByteBuffer frame = ByteBuffer.allocate(4);

        bridge.sendVideoFrame(frame, 10L);
        bridge.sendVideoFrame(frame, 20L);
        RealtimeUnavailableException error = expectUnavailable(() -> bridge.sendVideoFrame(frame, 30L));

        assertThat(error.code()).isEqualTo(RealtimeUnavailableException.FRAME_BUDGET_EXCEEDED);
        verify(session, times(2)).sendVideoFrame(any(), anyLong());
    }

    @Test
    void videoFrameBudgetResetsAfterOneMinute() {
        MutableClock clock = new MutableClock(NOW);
        RealtimeTurnBridge bridge = new RealtimeTurnBridge(port, captions::add, turns::add, null, null, clock, 1);
        bridge.start(SPEC, true);
        ByteBuffer frame = ByteBuffer.allocate(4);

        bridge.sendVideoFrame(frame, 10L);
        RealtimeUnavailableException error = expectUnavailable(() -> bridge.sendVideoFrame(frame, 20L));
        assertThat(error.code()).isEqualTo(RealtimeUnavailableException.FRAME_BUDGET_EXCEEDED);

        clock.advance(Duration.ofMinutes(1));
        bridge.sendVideoFrame(frame, 70L);

        verify(session, times(2)).sendVideoFrame(any(), anyLong());
    }

    @Test
    void restartingClosesPreviousSession() {
        RealtimeSession second = mock(RealtimeSession.class);
        when(port.open(eq(SPEC), any())).thenReturn(session, second);
        RealtimeTurnBridge bridge = bridge(12);

        bridge.start(SPEC, true);
        RealtimeSession restarted = bridge.start(SPEC, true);

        verify(session).close();
        assertThat(restarted).isSameAs(second);
        assertThat(bridge.isLive()).isTrue();
    }

    @Test
    void closeReleasesSessionOnce() {
        RealtimeTurnBridge bridge = bridge(12);
        bridge.start(SPEC, true);

        bridge.close();
        bridge.close();

        verify(session, times(1)).close();
        assertThat(bridge.isLive()).isFalse();
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new RealtimeTurnBridge(port, captions::add, turns::add, null, null, CLOCK, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxFramesPerMinute");
        assertThatThrownBy(() -> new RealtimeTurnBridge(port, null, turns::add, null, null, CLOCK, 1))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("captionSink");
        assertThatThrownBy(() -> new RealtimeTurnBridge(port, captions::add, null, null, null, CLOCK, 1))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("turnSink");
    }

    private static RealtimeUnavailableException expectUnavailable(ThrowingCallable callable) {
        Throwable thrown = catchThrowable(callable);
        assertThat(thrown).isInstanceOf(RealtimeUnavailableException.class);
        return (RealtimeUnavailableException) thrown;
    }

    private RealtimeTurnBridge bridge(int maxFramesPerMinute) {
        return new RealtimeTurnBridge(port, captions::add, turns::add, bargeIns::incrementAndGet,
                errors::add, CLOCK, maxFramesPerMinute);
    }

    private void emit(ModalityEvent event) {
        Consumer<ModalityEvent> sink = eventSink.get();
        assertThat(sink).isNotNull();
        sink.accept(event);
    }

    private static final class MutableClock extends Clock {

        private Instant current;

        private MutableClock(Instant start) {
            this.current = start;
        }

        private void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

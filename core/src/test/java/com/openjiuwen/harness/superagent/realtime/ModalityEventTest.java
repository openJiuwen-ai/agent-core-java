/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ModalityEventTest {

    @Test
    void transcriptsExposeTextAndTimestamp() {
        ModalityEvent partial = new ModalityEvent.PartialTranscript("hel", 120L);
        ModalityEvent fin = new ModalityEvent.FinalTranscript("hello", 240L);

        assertThat(partial.timestampMs()).isEqualTo(120L);
        assertThat(partial).isInstanceOf(ModalityEvent.PartialTranscript.class);
        assertThat(((ModalityEvent.PartialTranscript) partial).text()).isEqualTo("hel");

        assertThat(fin.timestampMs()).isEqualTo(240L);
        assertThat(((ModalityEvent.FinalTranscript) fin).text()).isEqualTo("hello");
    }

    @Test
    void visualDescriptionCarriesMediaReference() {
        ModalityEvent.VisualDescription description =
                new ModalityEvent.VisualDescription("a cat on a mat", "img-1", 300L);

        assertThat(description.timestampMs()).isEqualTo(300L);
        assertThat(description.text()).isEqualTo("a cat on a mat");
        assertThat(description.mediaRef()).isEqualTo("img-1");
    }

    @Test
    void speechEventsCarryTimestamp() {
        assertThat(new ModalityEvent.SpeechStarted(410L).timestampMs()).isEqualTo(410L);
        assertThat(new ModalityEvent.SpeechEnded(420L).timestampMs()).isEqualTo(420L);
    }

    @Test
    void modalityErrorCarriesStableFailureInformation() {
        ModalityEvent.ModalityError error = new ModalityEvent.ModalityError("E_AUDIO", "stream failed", 500L);

        assertThat(error.code()).isEqualTo("E_AUDIO");
        assertThat(error.message()).isEqualTo("stream failed");
        assertThat(error.timestampMs()).isEqualTo(500L);
    }

    @Test
    void eventsUseValueEquality() {
        assertThat(new ModalityEvent.FinalTranscript("hello", 240L))
                .isEqualTo(new ModalityEvent.FinalTranscript("hello", 240L));
        assertThat(new ModalityEvent.FinalTranscript("hello", 240L))
                .isNotEqualTo(new ModalityEvent.FinalTranscript("hello", 241L));
    }
}

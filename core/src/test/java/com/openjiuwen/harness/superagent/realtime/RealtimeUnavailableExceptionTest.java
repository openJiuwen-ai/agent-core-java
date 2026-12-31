/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RealtimeUnavailableExceptionTest {

    @Test
    void exposesStableCodeAndMessage() {
        RealtimeUnavailableException error = new RealtimeUnavailableException(
                RealtimeUnavailableException.SESSION_CLOSED, "realtime session is not open");

        assertThat(error.code()).isEqualTo("REALTIME_SESSION_CLOSED");
        assertThat(error).hasMessage("realtime session is not open");
    }

    @Test
    void declaresStableErrorCodes() {
        assertThat(RealtimeUnavailableException.API_UNAVAILABLE).isEqualTo("REALTIME_API_UNAVAILABLE");
        assertThat(RealtimeUnavailableException.NOT_AUTHORIZED).isEqualTo("MODALITY_NOT_AUTHORIZED");
        assertThat(RealtimeUnavailableException.SESSION_CLOSED).isEqualTo("REALTIME_SESSION_CLOSED");
        assertThat(RealtimeUnavailableException.FRAME_BUDGET_EXCEEDED)
                .isEqualTo("REALTIME_FRAME_BUDGET_EXCEEDED");
    }

    @Test
    void isUncheckedException() {
        RealtimeUnavailableException error = new RealtimeUnavailableException(
                RealtimeUnavailableException.API_UNAVAILABLE, "no adapter");

        assertThat(error).isInstanceOf(RuntimeException.class);
    }
}

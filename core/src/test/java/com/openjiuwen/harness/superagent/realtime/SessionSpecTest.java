/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionSpecTest {

    @Test
    void appliesDefaultsForLanguageAndOptions() {
        RealtimeMultimodalPort.SessionSpec spec =
                new RealtimeMultimodalPort.SessionSpec("tenant-1", "user-1", "session-1", null, null);

        assertThat(spec.language()).isNull();
        assertThat(spec.options()).isEmpty();
    }

    @Test
    void rejectsNullSessionId() {
        assertThatThrownBy(() -> new RealtimeMultimodalPort.SessionSpec(
                "tenant-1", "user-1", null, "zh", Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("sessionId");
    }

    @Test
    void copiesOptionsDefensively() {
        Map<String, Object> options = new HashMap<>();
        options.put("voice", "female");

        RealtimeMultimodalPort.SessionSpec spec =
                new RealtimeMultimodalPort.SessionSpec("tenant-1", "user-1", "session-1", "zh", options);
        options.put("speed", 1.2d);

        assertThat(spec.options()).containsOnlyKeys("voice");
        assertThatThrownBy(() -> spec.options().put("speed", 1.2d))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void preservesIdentifiers() {
        RealtimeMultimodalPort.SessionSpec spec =
                new RealtimeMultimodalPort.SessionSpec("tenant-1", "user-1", "session-1", "zh", Map.of());

        assertThat(spec.tenantId()).isEqualTo("tenant-1");
        assertThat(spec.userId()).isEqualTo("user-1");
        assertThat(spec.sessionId()).isEqualTo("session-1");
        assertThat(spec.language()).isEqualTo("zh");
    }
}

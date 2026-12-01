/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.common.constants;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.openjiuwen.core.session.config.Config;
import com.openjiuwen.core.session.constants.SessionConstants;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The blocking-queue timeout is read once from {@code -Dopenjiuwen.timeout.blocking-queue-ms}.
 * With no startup setting the default stays 60 seconds.
 */
class TimeoutConstantsTest {
    private static final String PROPERTY = "openjiuwen.timeout.blocking-queue-ms.test";

    @Test
    @DisplayName("absent startup setting keeps the 60 second default")
    void absentStartupSettingKeepsSixtySeconds() {
        assertEquals(60_000L, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS);
        if (System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS) == null) {
            assertEquals(60_000L, TimeoutConstants.blockingQueueMs());
        }
    }

    @Test
    @DisplayName("startup system property is applied once")
    void startupPropertyIsAppliedOnce() {
        long expected = expectedFromStartupProperty();
        assertEquals(expected, TimeoutConstants.blockingQueueMs());
        assertEquals(expected, TimeoutConstants.blockingQueueMs());
    }

    @Test
    @DisplayName("session execute timeout is initialized from the same startup value")
    void sessionExecuteTimeoutUsesInitializedBlockingQueue() {
        Config config = new Config();
        assertEquals(TimeoutConstants.blockingQueueMs() / 1000.0,
                ((Number) config.getEnv(SessionConstants.WORKFLOW_EXECUTE_TIMEOUT)).doubleValue());
    }

    @Test
    @DisplayName("system property overrides the built-in default")
    void systemPropertyOverridesDefault() {
        String previous = System.setProperty(PROPERTY, "600000");
        try {
            assertEquals(600_000L, TimeoutConstants.resolveLong(PROPERTY, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS));
        } finally {
            restore(previous);
        }
    }

    @Test
    @DisplayName("blank or invalid startup values fall back to 60 seconds")
    void invalidStartupValueFallsBack() {
        String previous = System.setProperty(PROPERTY, "not-a-number");
        try {
            assertEquals(TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS,
                    TimeoutConstants.resolveLong(PROPERTY, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS));
        } finally {
            restore(previous);
        }

        previous = System.setProperty(PROPERTY, "0");
        try {
            assertEquals(TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS,
                    TimeoutConstants.resolveLong(PROPERTY, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS));
        } finally {
            restore(previous);
        }
    }

    private static long expectedFromStartupProperty() {
        String configured = System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS);
        if (configured == null || configured.isBlank()) {
            return TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS;
        }
        return Long.parseLong(configured.trim());
    }

    private static void restore(String previous) {
        if (previous == null) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, previous);
        }
    }
}

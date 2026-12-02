/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.common.constants;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Timeout accessors resolve {@code -Dopenjiuwen.timeout.*} via {@code resolveLong} on each call.
 * Absent those settings, built-in defaults remain unchanged.
 */
class TimeoutConstantsTest {
    private static final String PROPERTY = "openjiuwen.timeout.blocking-queue-ms.test";

    @Test
    @DisplayName("absent startup settings keep built-in defaults")
    void absentStartupSettingsKeepBuiltInDefaults() {
        assertEquals(60_000L, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS);
        assertEquals(300_000L, TimeoutConstants.DEFAULT_FUTURE_MS);
        assertEquals(30_000L, TimeoutConstants.DEFAULT_LATCH_MS);
        assertEquals(600_000L, TimeoutConstants.DEFAULT_PROCESS_JOIN_MS);
        if (System.getProperty(TimeoutConstants.PROP_BLOCKING_QUEUE_MS) == null) {
            assertEquals(60_000L, TimeoutConstants.blockingQueueMs());
        }
        if (System.getProperty(TimeoutConstants.PROP_FUTURE_MS) == null) {
            assertEquals(300_000L, TimeoutConstants.futureMs());
        }
        if (System.getProperty(TimeoutConstants.PROP_LATCH_MS) == null) {
            assertEquals(30_000L, TimeoutConstants.latchMs());
        }
        if (System.getProperty(TimeoutConstants.PROP_PROCESS_JOIN_MS) == null) {
            assertEquals(600_000L, TimeoutConstants.processJoinMs());
        }
    }

    @Test
    @DisplayName("timeout accessors read system properties dynamically")
    void timeoutAccessorsReadSystemPropertiesDynamically() {
        assertDynamic(TimeoutConstants.PROP_BLOCKING_QUEUE_MS, "600000", 600_000L,
                TimeoutConstants::blockingQueueMs);
        assertDynamic(TimeoutConstants.PROP_FUTURE_MS, "900000", 900_000L,
                TimeoutConstants::futureMs);
        assertDynamic(TimeoutConstants.PROP_LATCH_MS, "120000", 120_000L,
                TimeoutConstants::latchMs);
        assertDynamic(TimeoutConstants.PROP_PROCESS_JOIN_MS, "1200000", 1_200_000L,
                TimeoutConstants::processJoinMs);
    }

    @Test
    @DisplayName("system property overrides the built-in default")
    void systemPropertyOverridesDefault() {
        String previous = System.setProperty(PROPERTY, "600000");
        try {
            assertEquals(600_000L, TimeoutConstants.resolveLong(PROPERTY, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS));
        } finally {
            restoreProperty(PROPERTY, previous);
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
            restoreProperty(PROPERTY, previous);
        }

        previous = System.setProperty(PROPERTY, "0");
        try {
            assertEquals(TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS,
                    TimeoutConstants.resolveLong(PROPERTY, TimeoutConstants.DEFAULT_BLOCKING_QUEUE_MS));
        } finally {
            restoreProperty(PROPERTY, previous);
        }
    }

    private static void assertDynamic(String key, String raw, long expected, LongSupplier accessor) {
        String previous = System.getProperty(key);
        System.setProperty(key, raw);
        try {
            assertEquals(expected, accessor.getAsLong());
        } finally {
            restoreProperty(key, previous);
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @FunctionalInterface
    private interface LongSupplier {
        long getAsLong();
    }
}

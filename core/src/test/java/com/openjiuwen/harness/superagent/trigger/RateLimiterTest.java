/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void allowsEventsUpToConfiguredLimit() {
        RateLimiter limiter = new RateLimiter(Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(limiter.allow("source:im.feishu", 2)).isTrue();
        assertThat(limiter.allow("source:im.feishu", 2)).isTrue();
        assertThat(limiter.allow("source:im.feishu", 2)).isFalse();
    }

    @Test
    void windowExpiresAfterOneMinute() {
        MutableClock clock = new MutableClock(NOW);
        RateLimiter limiter = new RateLimiter(clock);

        assertThat(limiter.allow("source:im.feishu", 1)).isTrue();

        clock.advance(Duration.ofSeconds(60));
        assertThat(limiter.allow("source:im.feishu", 1)).isFalse();

        clock.advance(Duration.ofMillis(1));
        assertThat(limiter.allow("source:im.feishu", 1)).isTrue();
    }

    @Test
    void scopesAreTrackedIndependently() {
        RateLimiter limiter = new RateLimiter(Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(limiter.allow("source:im.feishu", 1)).isTrue();
        assertThat(limiter.allow("thread:pr:42", 1)).isTrue();
        assertThat(limiter.allow("source:im.feishu", 1)).isFalse();
        assertThat(limiter.allow("thread:pr:42", 1)).isFalse();
        assertThat(limiter.scopeCount()).isEqualTo(2);
    }

    @Test
    void nonPositiveLimitDisablesThrottling() {
        RateLimiter limiter = new RateLimiter(Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(limiter.allow("source:im.feishu", 0)).isTrue();
        assertThat(limiter.allow("source:im.feishu", 0)).isTrue();
        assertThat(limiter.allow("source:im.feishu", -5)).isTrue();
        assertThat(limiter.scopeCount()).isZero();
    }

    @Test
    void blankKeysAreNeverThrottled() {
        RateLimiter limiter = new RateLimiter(Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(limiter.allow(null, 1)).isTrue();
        assertThat(limiter.allow("", 1)).isTrue();
        assertThat(limiter.allow("   ", 1)).isTrue();
        assertThat(limiter.scopeCount()).isZero();
    }

    @Test
    void limitIsEvaluatedOnEveryCall() {
        RateLimiter limiter = new RateLimiter(Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(limiter.allow("source:im.feishu", 1)).isTrue();
        assertThat(limiter.allow("source:im.feishu", 2)).isTrue();
        assertThat(limiter.allow("source:im.feishu", 1)).isFalse();
    }

    @Test
    void nullClockFallsBackToSystemClock() {
        RateLimiter limiter = new RateLimiter(null);

        assertThat(limiter.allow("source:im.feishu", 1)).isTrue();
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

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DedupStoreTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(10);

    @Test
    void acceptsNewKeyAndRejectsRepeatedKey() {
        DedupStore store = new DedupStore(TTL, 100, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(store.markIfNew("evt-1")).isTrue();
        assertThat(store.markIfNew("evt-1")).isFalse();
    }

    @Test
    void keyExpiresOnceTtlHasElapsed() {
        MutableClock clock = new MutableClock(NOW);
        DedupStore store = new DedupStore(TTL, 100, clock);

        assertThat(store.markIfNew("evt-1")).isTrue();

        clock.advance(TTL);
        assertThat(store.markIfNew("evt-1")).isFalse();

        clock.advance(Duration.ofMillis(1));
        assertThat(store.markIfNew("evt-1")).isTrue();
    }

    @Test
    void evictionDropsOldestEntryWhenStoreIsFull() {
        MutableClock clock = new MutableClock(NOW);
        DedupStore store = new DedupStore(TTL, 2, clock);

        assertThat(store.markIfNew("a")).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(store.markIfNew("b")).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(store.markIfNew("c")).isTrue();

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.markIfNew("a")).isTrue();
        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    void repeatedKeysDoNotGrowStore() {
        DedupStore store = new DedupStore(TTL, 100, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(store.markIfNew("a")).isTrue();
        assertThat(store.markIfNew("b")).isTrue();
        assertThat(store.markIfNew("a")).isFalse();
        assertThat(store.markIfNew("b")).isFalse();

        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    void rejectsBlankKeys() {
        DedupStore store = new DedupStore(TTL, 100, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> store.markIfNew(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dedup key");
        assertThatThrownBy(() -> store.markIfNew("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dedup key");
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new DedupStore(null, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new DedupStore(Duration.ZERO, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new DedupStore(Duration.ofSeconds(-1), 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new DedupStore(TTL, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxEntries");
    }

    @Test
    void nullClockFallsBackToSystemClock() {
        DedupStore store = new DedupStore(TTL, 10, null);

        assertThat(store.markIfNew("evt-1")).isTrue();
        assertThat(store.markIfNew("evt-1")).isFalse();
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

package com.openjiuwen.core.extension.drain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the graceful-withdrawal machinery: in-flight accounting, blocking drain, timeout behaviour and
 * the refusal of new calls once a plugin starts draining.
 */
class DrainCoordinatorTest {

    @Test
    @DisplayName("draining an untracked plugin succeeds immediately")
    void drainUntrackedPluginIsImmediate() {
        DrainCoordinator coordinator = new DrainCoordinator();

        DrainResult result = coordinator.drain("never-seen", Duration.ofSeconds(1));

        assertThat(result.isDrained()).isTrue();
        assertThat(result.inflightCount()).isZero();
    }

    @Test
    @DisplayName("in-flight calls are counted between begin and end")
    void inflightCountTracksCalls() {
        DrainCoordinator coordinator = new DrainCoordinator();

        coordinator.beginCall("p1");
        coordinator.beginCall("p1");
        assertThat(coordinator.getInflightCount("p1")).isEqualTo(2);

        coordinator.endCall("p1");
        assertThat(coordinator.getInflightCount("p1")).isEqualTo(1);

        coordinator.endCall("p1");
        assertThat(coordinator.getInflightCount("p1")).isZero();
    }

    @Test
    @DisplayName("drain blocks until the last in-flight call finishes")
    void drainWaitsForInflightCalls() throws Exception {
        DrainCoordinator coordinator = new DrainCoordinator();
        coordinator.beginCall("p1");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch finished = new CountDownLatch(1);
        pool.submit(() -> {
            try {
                Thread.sleep(120);
                coordinator.endCall("p1");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
        });

        DrainResult result = coordinator.drain("p1", Duration.ofSeconds(5));

        assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(result.isDrained()).isTrue();
        assertThat(result.waited()).isGreaterThanOrEqualTo(Duration.ofMillis(50));
        pool.shutdownNow();
    }

    @Test
    @DisplayName("drain reports a timeout when a call outlives the deadline")
    void drainTimesOut() {
        DrainCoordinator coordinator = new DrainCoordinator();
        coordinator.beginCall("p1");

        DrainResult result = coordinator.drain("p1", Duration.ofMillis(30));

        assertThat(result.isDrained()).isFalse();
        assertThat(result.inflightCount()).isEqualTo(1);
        coordinator.endCall("p1");
    }

    @Test
    @DisplayName("new calls are refused once draining has started")
    void newCallsRefusedWhileDraining() {
        DrainCoordinator coordinator = new DrainCoordinator();
        coordinator.beginCall("p1");
        // Timed-out drain leaves the gate closed so stragglers can be observed on a retry.
        coordinator.drain("p1", Duration.ofMillis(10));

        assertThat(coordinator.isDraining("p1")).isTrue();
        assertThatThrownBy(() -> coordinator.beginCall("p1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("being withdrawn");

        coordinator.endCall("p1");
    }

    @Test
    @DisplayName("a gate is reusable across successive drain cycles")
    void gateIsReusable() {
        DrainCoordinator coordinator = new DrainCoordinator();

        coordinator.beginCall("p1");
        coordinator.endCall("p1");
        assertThat(coordinator.drain("p1", Duration.ofMillis(20)).isDrained()).isTrue();

        // The gate stays closed after a clean drain so calls arriving during teardown are refused;
        // the caller releases it with forget() once teardown is complete.
        assertThat(coordinator.trackedPlugins()).contains("p1");
        assertThat(coordinator.isDraining("p1")).isTrue();
        coordinator.forget("p1");
        assertThat(coordinator.trackedPlugins()).doesNotContain("p1");

        coordinator.beginCall("p1");
        assertThat(coordinator.getInflightCount("p1")).isEqualTo(1);
        coordinator.endCall("p1");
    }

    @Test
    @DisplayName("reopen re-admits calls after a closed gate while keeping in-flight counts")
    void reopenReadmitsCalls() {
        DrainCoordinator coordinator = new DrainCoordinator();
        coordinator.beginCall("p1");
        coordinator.drain("p1", Duration.ofMillis(10));

        coordinator.reopen("p1");

        assertThat(coordinator.isDraining("p1")).isFalse();
        coordinator.beginCall("p1");
        assertThat(coordinator.getInflightCount("p1")).isEqualTo(2);
        coordinator.endCall("p1");
        coordinator.endCall("p1");
    }

    @Test
    @DisplayName("endCall without a matching beginCall is a harmless no-op")
    void endCallWithoutBeginIsSafe() {
        DrainCoordinator coordinator = new DrainCoordinator();
        coordinator.endCall("p1");
        coordinator.endCall(null);
        assertThat(coordinator.getInflightCount("p1")).isZero();
    }

    @Test
    @DisplayName("forget drops tracking for a plugin")
    void forgetRemovesTracking() {
        DrainCoordinator coordinator = new DrainCoordinator();
        coordinator.beginCall("p1");
        assertThat(coordinator.trackedPlugins()).contains("p1");

        coordinator.forget("p1");

        assertThat(coordinator.trackedPlugins()).doesNotContain("p1");
        assertThat(coordinator.getInflightCount("p1")).isZero();
    }
}

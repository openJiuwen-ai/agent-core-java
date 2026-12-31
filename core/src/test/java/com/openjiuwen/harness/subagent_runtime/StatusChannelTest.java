/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.harness.subagent_runtime.status.StatusChannel;
import com.openjiuwen.harness.subagent_runtime.status.StatusReceiver;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the publish/subscribe contract of the per-instance status channel.
 */
class StatusChannelTest {

    @Test
    void startsPendingInitAtVersionZero() {
        StatusChannel channel = new StatusChannel();

        assertEquals(SubagentStatusKind.PENDING_INIT, channel.current().kind());
        assertEquals(0, channel.version());
        assertFalse(channel.isClosed());
    }

    @Test
    void setAdvancesVersionAndWakesWaiters() throws Exception {
        StatusChannel channel = new StatusChannel();
        StatusReceiver receiver = channel.newReceiver();
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<SubagentStatus> observed = new AtomicReference<>();

        Thread subscriber = new Thread(() -> {
            waiting.countDown();
            observed.set(receiver.waitForFinal(5_000L));
        });
        subscriber.start();
        assertTrue(waiting.await(2, TimeUnit.SECONDS));

        channel.set(SubagentStatus.running());
        channel.set(SubagentStatus.completed("done"));

        subscriber.join(5_000L);
        assertFalse(subscriber.isAlive());
        assertEquals(SubagentStatusKind.COMPLETED, observed.get().kind());
        assertEquals("done", observed.get().message());
        assertEquals(2, channel.version());
    }

    @Test
    void awaitChangeReturnsImmediatelyForAnExpiredSeenVersion() {
        StatusChannel channel = new StatusChannel();
        channel.set(SubagentStatus.running());

        StatusReceiver receiver = channel.newReceiver();
        channel.set(SubagentStatus.completed("done"));

        // The receiver still saw version 1, so the observation must not block.
        long startedNanos = System.nanoTime();
        assertTrue(receiver.awaitChange(5_000L));
        long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
        assertTrue(elapsedMillis < 1_000L, "awaitChange should not wait, took " + elapsedMillis + "ms");
        assertEquals(SubagentStatusKind.COMPLETED, receiver.current().kind());
    }

    @Test
    void setAfterCloseIsAcceptedAndStillAdvancesVersion() {
        StatusChannel channel = new StatusChannel();
        channel.set(SubagentStatus.running());
        channel.close();
        int versionBeforeSet = channel.version();

        channel.set(SubagentStatus.closed("manual"));

        assertTrue(channel.isClosed());
        assertEquals(versionBeforeSet + 1, channel.version());
        assertEquals(SubagentStatusKind.CLOSED, channel.current().kind());
        assertEquals("manual", channel.current().closeReason());
    }

    @Test
    void closeWakesWaitersWithoutAdvancingVersion() throws Exception {
        StatusChannel channel = new StatusChannel();
        StatusReceiver receiver = channel.newReceiver();
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<SubagentStatus> observed = new AtomicReference<>();

        Thread subscriber = new Thread(() -> {
            waiting.countDown();
            observed.set(receiver.waitForFinal(10_000L));
        });
        subscriber.start();
        assertTrue(waiting.await(2, TimeUnit.SECONDS));

        channel.close();

        subscriber.join(5_000L);
        assertFalse(subscriber.isAlive());
        assertEquals(0, channel.version());
        assertEquals(SubagentStatusKind.PENDING_INIT, observed.get().kind());
    }

    @Test
    void interruptedIsNotFinalAndCompletedIsFinal() {
        assertFalse(SubagentStatus.interrupted().isFinal());
        assertFalse(SubagentStatus.pendingInit().isFinal());
        assertFalse(SubagentStatus.running().isFinal());
        assertTrue(SubagentStatus.completed("done").isFinal());
        assertTrue(SubagentStatus.errored("boom").isFinal());
        assertTrue(SubagentStatus.closed("manual").isFinal());
        assertTrue(SubagentStatus.notFound().isFinal());
    }

    @Test
    void waitForFinalReturnsImmediatelyWhenAlreadyFinal() {
        StatusChannel channel = new StatusChannel();
        channel.set(SubagentStatus.notFound());
        StatusReceiver receiver = channel.newReceiver();

        long startedNanos = System.nanoTime();
        SubagentStatus status = receiver.waitForFinal(10_000L);

        assertEquals(SubagentStatusKind.NOT_FOUND, status.kind());
        assertTrue((System.nanoTime() - startedNanos) / 1_000_000L < 1_000L);
    }

    @Test
    void waitForFinalBlocksAgainAfterStatusMovesBackToPendingInit() throws Exception {
        StatusChannel channel = new StatusChannel();
        channel.set(SubagentStatus.completed("first"));
        StatusReceiver receiver = channel.newReceiver();

        assertEquals(SubagentStatusKind.COMPLETED, receiver.waitForFinal(1_000L).kind());

        // New input re-arms the instance; the same receiver must block again rather than reuse a
        // one-shot result.
        channel.set(SubagentStatus.pendingInit());
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<SubagentStatus> observed = new AtomicReference<>();
        Thread subscriber = new Thread(() -> {
            waiting.countDown();
            observed.set(receiver.waitForFinal(5_000L));
        });
        subscriber.start();
        assertTrue(waiting.await(2, TimeUnit.SECONDS));
        assertTrue(subscriber.isAlive(), "waitForFinal must block after status re-armed");

        channel.set(SubagentStatus.completed("second"));
        subscriber.join(5_000L);
        assertEquals("second", observed.get().message());
    }

    @Test
    void waitForFinalReturnsCurrentStatusOnTimeout() {
        StatusChannel channel = new StatusChannel();
        channel.set(SubagentStatus.running());
        StatusReceiver receiver = channel.newReceiver();

        SubagentStatus status = receiver.waitForFinal(150L);

        assertEquals(SubagentStatusKind.RUNNING, status.kind());
    }

    @Test
    void waitForFinalWithNonPositiveTimeoutDoesNotBlock() {
        StatusChannel channel = new StatusChannel();
        channel.set(SubagentStatus.running());
        StatusReceiver receiver = channel.newReceiver();

        long startedNanos = System.nanoTime();
        SubagentStatus status = receiver.waitForFinal(0L);

        assertEquals(SubagentStatusKind.RUNNING, status.kind());
        assertTrue((System.nanoTime() - startedNanos) / 1_000_000L < 1_000L);
    }

    @Test
    void erroredStatusCarriesMessageAndOptionalCode() {
        SubagentStatus plain = SubagentStatus.errored("boom");
        SubagentStatus timedOut = SubagentStatus.errored("turn timeout", "TIMEOUT");

        assertEquals("boom", plain.message());
        assertNull(plain.errorCode());
        assertEquals("turn timeout", timedOut.message());
        assertEquals("TIMEOUT", timedOut.errorCode());
    }

    @Test
    void closedStatusCarriesCloseReason() {
        SubagentStatus status = SubagentStatus.closed("evicted");

        assertEquals(SubagentStatusKind.CLOSED, status.kind());
        assertEquals("evicted", status.closeReason());
        assertNull(status.message());
    }
}

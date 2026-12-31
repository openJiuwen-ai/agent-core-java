/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies the one-shot routing, the per-session serialization and the capacity rules of the registry. */
class SubagentApprovalRegistryTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private final SubagentApprovalRegistry registry = SubagentApprovalRegistry.create(2);

    @AfterEach
    void tearDown() {
        registry.clearAll();
    }

    @Test
    void anAnswerReachesTheRequestItBelongsTo() throws Exception {
        AtomicInteger shown = new AtomicInteger();
        Thread waiter = startRequest(registry, new CountDownLatch(1), SubagentApprovalKind.SKILL_LOAD, "s1",
                "child-1", "call-1", request -> shown.incrementAndGet(), null);
        String approvalId = firstApprovalId();

        assertFalse(registry.resolve("s1", "subagent_skill_load_missing", SubagentApprovalKind.SKILL_LOAD, "answer",
                null), "an unknown approval id answers nothing");
        assertFalse(registry.resolve("other", approvalId, SubagentApprovalKind.SKILL_LOAD, "answer", null),
                "an answer never crosses sessions");
        assertFalse(registry.resolve("s1", approvalId, SubagentApprovalKind.TOOL_PERMISSION, "answer", null),
                "an answer never crosses kinds");
        assertFalse(registry.resolve("s1", approvalId, SubagentApprovalKind.SKILL_LOAD, "answer", "main"),
                "the optional scope is cross-checked");

        assertTrue(registry.resolve("s1", approvalId, SubagentApprovalKind.SKILL_LOAD, List.of("approve_once"),
                null));
        waiter.join(TimeUnit.SECONDS.toMillis(5));

        assertFalse(waiter.isAlive());
        assertEquals(1, shown.get());
        assertEquals(0, registry.pendingCount());
    }

    @Test
    void aRequestTimesOutWhenNoAnswerArrives() {
        AtomicInteger expiries = new AtomicInteger();

        assertThrows(SubagentApprovalTimeoutException.class, () -> registry.request(spec(
                SubagentApprovalKind.TOOL_PERMISSION, "s1", "child-1", "call-1", request -> {
                }, (request, reason) -> expiries.set("timeout".equals(reason) ? 1 : 2), Duration.ofMillis(50))));

        assertEquals(1, expiries.get());
        assertEquals(0, registry.pendingCount(), "a timed-out request no longer accepts an answer");
    }

    @Test
    void aCancelledRequestEndsAsCancelled() throws Exception {
        CountDownLatch shown = new CountDownLatch(1);
        AtomicInteger expiries = new AtomicInteger();
        Thread waiter = startRequest(registry, shown, SubagentApprovalKind.SKILL_LOAD, "s1", "child-1", "call-1",
                request -> {
                }, (request, reason) -> expiries.set("cancelled".equals(reason) ? 1 : 2));
        assertTrue(shown.await(5, TimeUnit.SECONDS));

        assertEquals(1, registry.cancelScope("s1", "child-1"));

        waiter.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(waiter.isAlive());
        assertEquals(1, expiries.get(), "the front end is told to drop the card");
        assertEquals(0, registry.pendingCount());
        assertEquals(0, registry.cancelSession("s1"), "nothing is left to withdraw");
    }

    @Test
    void aScopeHoldsOneRequestAndASessionIsBounded() throws Exception {
        CountDownLatch shown = new CountDownLatch(1);
        Thread first = startRequest(registry, shown, SubagentApprovalKind.SKILL_LOAD, "s1", "child-1", "call-1",
                request -> {
                }, null);
        assertTrue(shown.await(5, TimeUnit.SECONDS));

        SubagentApprovalCapacityException scopeBusy = assertThrows(SubagentApprovalCapacityException.class,
                () -> registry.request(spec(SubagentApprovalKind.TOOL_PERMISSION, "s1", "child-1", "call-2",
                        request -> {
                        }, null, WAIT)));
        assertTrue(scopeBusy.getMessage().startsWith("scope already has a pending approval"));

        // A request of another scope is registered at once; it only waits for its turn to be shown.
        CountDownLatch secondShown = new CountDownLatch(1);
        Thread second = startRequest(registry, secondShown, SubagentApprovalKind.TOOL_PERMISSION, "s1", "child-2",
                "call-2", request -> {
                }, null);
        assertTrue(awaitPendingCount(2), "a request of another scope is registered while it waits for its turn");
        SubagentApprovalCapacityException sessionFull = assertThrows(SubagentApprovalCapacityException.class,
                () -> registry.request(spec(SubagentApprovalKind.TOOL_PERMISSION, "s1", "child-3", "call-3",
                        request -> {
                        }, null, WAIT)));
        assertTrue(sessionFull.getMessage().startsWith("session pending approval limit reached"));

        registry.cancelSession("s1");
        first.join(TimeUnit.SECONDS.toMillis(5));
        second.join(TimeUnit.SECONDS.toMillis(5));
        assertEquals(0, registry.pendingCount());
    }

    @Test
    void requestsOfOneSessionAreShownOneAtATime() throws Exception {
        CountDownLatch firstShown = new CountDownLatch(1);
        Thread first = startRequest(registry, firstShown, SubagentApprovalKind.SKILL_LOAD, "s1", "child-1", "call-1",
                request -> {
                }, null);
        assertTrue(firstShown.await(5, TimeUnit.SECONDS));
        String firstApprovalId = firstApprovalId();
        CountDownLatch secondShown = new CountDownLatch(1);
        Thread second = startRequest(registry, secondShown, SubagentApprovalKind.TOOL_PERMISSION, "s1", "child-2",
                "call-2", request -> {
                }, null);
        Thread.sleep(100);
        assertEquals(1, secondShown.getCount(), "the second card waits until the first request is settled");

        assertTrue(registry.resolve("s1", firstApprovalId, SubagentApprovalKind.SKILL_LOAD, "approved", null));

        assertTrue(secondShown.await(5, TimeUnit.SECONDS), "once the session is free the second card is shown");
        assertTrue(registry.resolve("s1", pendingIds().get(0), SubagentApprovalKind.TOOL_PERMISSION, "approved",
                null));
        first.join(TimeUnit.SECONDS.toMillis(5));
        second.join(TimeUnit.SECONDS.toMillis(5));
        assertEquals(0, registry.pendingCount());
    }

    @Test
    void blankKeysAndNonPositiveLimitsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> SubagentApprovalRegistry.create(0));
        assertThrows(IllegalArgumentException.class, () -> registry.request(spec(SubagentApprovalKind.SKILL_LOAD,
                " ", "child-1", "call-1", request -> {
                }, null, Duration.ofSeconds(1))));
        assertThrows(IllegalArgumentException.class, () -> registry.request(spec(SubagentApprovalKind.SKILL_LOAD,
                "s1", "child-1", "call-1", request -> {
                }, null, Duration.ZERO)));
    }

    @Test
    void theProcessWideRegistryIsCreatedOnce() {
        assertSame(SubagentApprovalRegistry.getInstance(), SubagentApprovalRegistry.getInstance());
    }

    /** Starts a request on its own thread; the latch opens once the request was shown. */
    private static Thread startRequest(SubagentApprovalRegistry target, CountDownLatch shown,
            SubagentApprovalKind kind, String session, String scope, String call,
            SubagentApprovalRegistry.ApprovalSender sender, SubagentApprovalRegistry.ApprovalExpirySender expiry) {
        Thread thread = new Thread(() -> {
            try {
                target.request(spec(kind, session, scope, call, request -> {
                    sender.send(request);
                    shown.countDown();
                }, expiry, WAIT));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static SubagentApprovalRegistry.ApprovalSpec spec(SubagentApprovalKind kind, String session,
            String scope, String call, SubagentApprovalRegistry.ApprovalSender sender,
            SubagentApprovalRegistry.ApprovalExpirySender expiry, Duration timeout) {
        return new SubagentApprovalRegistry.ApprovalSpec(kind, session, scope, call, Map.of(), sender, expiry,
                timeout);
    }

    private boolean awaitPendingCount(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5);
        while (registry.pendingCount() != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        return registry.pendingCount() == expected;
    }

    private String firstApprovalId() throws InterruptedException {
        return awaitPendingCount(1) ? pendingIds().get(0) : null;
    }

    private List<String> pendingIds() {
        return registry.pendingRequests().stream().map(SubagentApprovalRequest::approvalId).toList();
    }
}

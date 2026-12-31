package com.openjiuwen.core.events;

import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.HandlerDeclaration;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency tests for {@link EventBusImpl}.
 *
 * <p>These exist because the bus mixes two strategies: lock-free reads over volatile snapshots, and a
 * write lock over the mutate-then-rebuild sequence. That combination is easy to get subtly wrong —
 * a lost registration under concurrent publish only shows up as a missing handler much later — so the
 * invariants are asserted directly under contention.</p>
 */
class EventBusConcurrencyTest {

    @Test
    @DisplayName("concurrent registration of one event type loses nothing")
    void concurrentRegistrationLosesNothing() throws Exception {
        EventBusImpl bus = new EventBusImpl();
        int threads = 16;
        int perThread = 25;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int index = 0; index < threads; index++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < perThread; round++) {
                            bus.registerEventHandler(
                                    EventTypes.TOOL_CALL,
                                    (input, output) -> ToolCallOutput.success("x"),
                                    null,
                                    HandlerLevel.USER);
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failure.get()).isNull();
        // The core assertion: every registration survived. A read-modify-write race would drop some.
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(threads * perThread);
    }

    @Test
    @DisplayName("registration interleaved with dispatch never observes a partial batch")
    void dispatchDuringRegistrationSeesConsistentSnapshots() throws Exception {
        EventBusImpl bus = new EventBusImpl();
        // A CORE seed handler so dispatch always has something to call.
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("seed"), null, HandlerLevel.CORE);

        int iterations = 200;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger dispatches = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int round = 0; round < iterations; round++) {
                        List<String> ids = bus.registerEventHandlers(List.of(
                                new HandlerDeclaration(EventTypes.TOOL_CALL,
                                        (input, output) -> null, null, HandlerLevel.BUILTIN),
                                new HandlerDeclaration(EventTypes.TOOL_CALL,
                                        (input, output) -> null, null, HandlerLevel.BUILTIN)));
                        bus.unregisterEventHandlers(ids);
                    }
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                }
            });

            for (int worker = 0; worker < 3; worker++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < iterations; round++) {
                            ToolCallOutput output = bus.dispatch(
                                    com.openjiuwen.core.events.SimpleEvent.of(
                                            EventTypes.TOOL_CALL,
                                            new ToolCallInput("t", java.util.Map.of(), "c"),
                                            ToolCallInput.class,
                                            ToolCallOutput.class));
                            // The seed handler is never removed, so dispatch must always resolve.
                            if (output != null) {
                                dispatches.incrementAndGet();
                            }
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                    }
                });
            }

            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failure.get()).isNull();
        assertThat(dispatches.get()).isEqualTo(iterations * 3);
        // Everything transient was withdrawn; only the seed remains.
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
    }

    @Test
    @DisplayName("hot replacement and dispatch do not deadlock")
    void replacementDoesNotDeadlock() throws Exception {
        EventBusImpl bus = new EventBusImpl();
        List<String> current = new ArrayList<>(bus.registerEventHandlers(List.of(
                new HandlerDeclaration(EventTypes.TOOL_CALL,
                        (input, output) -> ToolCallOutput.success("v1"), null, HandlerLevel.USER))));

        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 100; round++) {
                        List<String> replacement = bus.replacePublished(current, List.of(
                                new HandlerDeclaration(EventTypes.TOOL_CALL,
                                        (input, output) -> ToolCallOutput.success("v2"),
                                        null,
                                        HandlerLevel.USER)));
                        current.clear();
                        current.addAll(replacement);
                    }
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                }
            });

            for (int worker = 0; worker < 2; worker++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < 100; round++) {
                            bus.dispatch(com.openjiuwen.core.events.SimpleEvent.of(
                                    EventTypes.TOOL_CALL,
                                    new ToolCallInput("t", java.util.Map.of(), "c"),
                                    ToolCallInput.class,
                                    ToolCallOutput.class), Duration.ofSeconds(2));
                        }
                    } catch (Throwable thrown) {
                        failure.compareAndSet(null, thrown);
                    }
                });
            }

            start.countDown();
            pool.shutdown();
            // A deadlock would make this wait time out, which is the failure this test guards against.
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failure.get()).isNull();
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
    }
}

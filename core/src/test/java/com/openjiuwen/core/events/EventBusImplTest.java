package com.openjiuwen.core.events;

import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.HandlerDeclaration;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.HandlerRegistration;
import com.openjiuwen.core.events.SimpleEvent;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.events.patterns.ToolNamePattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Behavioural tests for the dispatch core: tier ordering, short-circuiting, failure isolation, batch
 * atomicity, hot replacement and concurrency safety.
 */
class EventBusImplTest {

    private static SimpleEvent<ToolCallInput, ToolCallOutput> toolCallEvent(String toolName) {
        return SimpleEvent.patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput(toolName, Map.of("q", "value"), "call-1"),
                ToolCallInput.class,
                ToolCallOutput.class);
    }

    @Test
    @DisplayName("handlers run USER then BUILTIN then CORE regardless of registration order")
    void dispatchFollowsTierOrder() {
        EventBusImpl bus = new EventBusImpl();
        StringBuilder trace = new StringBuilder();

        // Register deliberately out of tier order to prove ordering comes from the tier, not insertion.
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    trace.append("CORE;");
                    return output;
                }, null, HandlerLevel.CORE);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    trace.append("USER;");
                    return output;
                }, null, HandlerLevel.USER);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    trace.append("BUILTIN;");
                    return output;
                }, null, HandlerLevel.BUILTIN);

        bus.dispatch(toolCallEvent("any"));

        assertThat(trace.toString()).isEqualTo("USER;BUILTIN;CORE;");
    }

    @Test
    @DisplayName("a USER handler returning a value short-circuits the remaining tiers")
    void userHandlerShortCircuits() {
        EventBusImpl bus = new EventBusImpl();
        AtomicInteger builtinRuns = new AtomicInteger();

        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("from-user"),
                new ToolNamePattern("echo"), HandlerLevel.USER);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    builtinRuns.incrementAndGet();
                    return ToolCallOutput.success("from-builtin");
                }, new ToolNamePattern("echo"), HandlerLevel.BUILTIN);

        ToolCallOutput result = bus.dispatch(toolCallEvent("echo"));

        assertThat(result.result()).isEqualTo("from-user");
        assertThat(builtinRuns).hasValue(0);
    }

    @Test
    @DisplayName("CORE handlers never short-circuit, so a later CORE handler still runs")
    void coreHandlerCannotShortCircuit() {
        EventBusImpl bus = new EventBusImpl();
        StringBuilder trace = new StringBuilder();

        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    trace.append("core-a;");
                    return ToolCallOutput.success("a");
                }, null, HandlerLevel.CORE);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    trace.append("core-b;");
                    return ToolCallOutput.success("b");
                }, null, HandlerLevel.CORE);

        ToolCallOutput result = bus.dispatch(toolCallEvent("any"));

        assertThat(trace.toString()).isEqualTo("core-a;core-b;");
        assertThat(result.result()).isEqualTo("b");
    }

    @Test
    @DisplayName("match patterns scope a handler to one tool name")
    void matchPatternFiltersByToolName() {
        EventBusImpl bus = new EventBusImpl();
        AtomicInteger echoCalls = new AtomicInteger();

        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    echoCalls.incrementAndGet();
                    return ToolCallOutput.success("echoed");
                }, new ToolNamePattern("echo"), HandlerLevel.USER);

        assertThat(bus.dispatch(toolCallEvent("other"))).isNull();
        assertThat(echoCalls).hasValue(0);

        assertThat(bus.dispatch(toolCallEvent("echo")).result()).isEqualTo("echoed");
        assertThat(echoCalls).hasValue(1);
    }

    @Test
    @DisplayName("a throwing handler is isolated and the chain continues")
    void handlerFailureIsIsolated() {
        EventBusImpl bus = new EventBusImpl();

        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    throw new IllegalStateException("boom");
                }, null, HandlerLevel.USER);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("survivor"),
                null, HandlerLevel.CORE);

        ToolCallOutput result = bus.dispatch(toolCallEvent("any"));

        assertThat(result.result()).isEqualTo("survivor");
    }

    @Test
    @DisplayName("output accumulates across handlers when nobody short-circuits")
    void outputAccumulatesAcrossHandlers() {
        EventBusImpl bus = new EventBusImpl();

        // Registering through the raw bus erases the generic payload type, so the accumulated value
        // arrives as Object and must be narrowed explicitly. Each core handler appends its own token so
        // the final value proves the chain threaded output through every step.
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    ToolCallOutput previous = (ToolCallOutput) output;
                    String base = previous == null ? "seed" : String.valueOf(previous.result());
                    return ToolCallOutput.success(base + "+first");
                }, null, HandlerLevel.CORE);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    ToolCallOutput previous = (ToolCallOutput) output;
                    return ToolCallOutput.success(previous.result() + "+second");
                }, null, HandlerLevel.CORE);

        ToolCallOutput result = bus.dispatch(toolCallEvent("any"));

        assertThat(result.result()).isEqualTo("seed+first+second");
    }

    @Test
    @DisplayName("dispatch returns null when nothing handles the event")
    void dispatchReturnsNullWithoutHandlers() {
        EventBusImpl bus = new EventBusImpl();
        assertThat(bus.dispatch(toolCallEvent("anything"))).isNull();
    }

    @Test
    @DisplayName("unregister removes the handler and reports whether anything was removed")
    void unregisterRemovesHandler() {
        EventBusImpl bus = new EventBusImpl();
        String handlerId = bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("x"), null, HandlerLevel.USER);

        assertThat(bus.dispatch(toolCallEvent("any"))).isNotNull();
        assertThat(bus.unregisterEventHandler(handlerId)).isTrue();
        assertThat(bus.dispatch(toolCallEvent("any"))).isNull();
        assertThat(bus.unregisterEventHandler(handlerId)).isFalse();
        assertThat(bus.unregisterEventHandler("does-not-exist")).isFalse();
    }

    @Test
    @DisplayName("batch registration publishes every declaration and returns ids in order")
    void batchRegistrationReturnsOrderedIds() {
        EventBusImpl bus = new EventBusImpl();

        List<String> ids = bus.registerEventHandlers(List.of(
                new HandlerDeclaration(EventTypes.TOOL_CALL,
                        (input, output) -> ToolCallOutput.success("one"), HandlerLevel.USER),
                new HandlerDeclaration(EventTypes.PROMPT_SECTION,
                        (input, output) -> "section", HandlerLevel.USER)));

        assertThat(ids).hasSize(2);
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
        assertThat(bus.getHandlers(EventTypes.PROMPT_SECTION)).hasSize(1);
        assertThat(bus.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("empty batch is a no-op")
    void emptyBatchIsNoOp() {
        EventBusImpl bus = new EventBusImpl();
        assertThat(bus.registerEventHandlers(List.of())).isEmpty();
        assertThat(bus.size()).isZero();
    }

    @Test
    @DisplayName("replacePublished swaps generations without leaving the bus empty")
    void replacePublishedSwapsGeneration() {
        EventBusImpl bus = new EventBusImpl();
        String oldId = bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> ToolCallOutput.success("v1"), null, HandlerLevel.USER);
        long before = bus.getGeneration();

        List<String> newIds = bus.replacePublished(List.of(oldId), List.of(
                new HandlerDeclaration(EventTypes.TOOL_CALL,
                        (input, output) -> ToolCallOutput.success("v2"), HandlerLevel.USER)));

        assertThat(bus.getGeneration()).isGreaterThan(before);
        assertThat(bus.dispatch(toolCallEvent("any")).result()).isEqualTo("v2");
        assertThat(newIds).hasSize(1);
        assertThat(bus.getHandlers(EventTypes.TOOL_CALL)).hasSize(1);
    }

    @Test
    @DisplayName("getHandlers with the wildcard lists every type in dispatch order")
    void getHandlersWildcardListsAll() {
        EventBusImpl bus = new EventBusImpl();
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> null, null, HandlerLevel.CORE);
        bus.registerEventHandler(EventTypes.PROMPT_SECTION,
                (input, output) -> null, null, HandlerLevel.USER);

        List<HandlerRegistration> all = bus.getHandlers("*");
        assertThat(all).hasSize(2);
        // USER sorts before CORE.
        assertThat(all.get(0).level()).isEqualTo(HandlerLevel.USER);
        assertThat(all.get(0).pluginId()).isEqualTo(EventBusImpl.PLATFORM_OWNER);
    }

    @Test
    @DisplayName("registration rejects a null declaration element")
    void nullDeclarationIsRejected() {
        EventBusImpl bus = new EventBusImpl();
        List<HandlerDeclaration> withNull = new java.util.ArrayList<>();
        withNull.add(null);
        assertThatThrownBy(() -> bus.registerEventHandlers(withNull))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("concurrent registration and dispatch stay consistent")
    void concurrentRegistrationAndDispatchIsSafe() throws Exception {
        EventBusImpl bus = new EventBusImpl();
        int threads = 8;
        int perThread = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String id = bus.registerEventHandler(EventTypes.TOOL_CALL,
                                (input, output) -> ToolCallOutput.success("ok"),
                                null, HandlerLevel.CORE);
                        // Reading concurrently with registration must never throw.
                        bus.dispatch(toolCallEvent("any"));
                        bus.unregisterEventHandler(id);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        // Every registration was followed by its unregister, so no residue should remain.
        assertThat(bus.size()).isZero();
        assertThat(bus.getHandlers("*")).isEmpty();
    }

    @Test
    @DisplayName("dispatch with a deadline skips handlers that start after the budget is spent")
    void dispatchWithTimeoutSkipsRemainingHandlers() {
        EventBusImpl bus = new EventBusImpl();
        AtomicInteger secondHandlerRuns = new AtomicInteger();

        // First handler deliberately overruns the budget. The deadline is checked before each handler
        // is entered, so this one still completes and its result is kept.
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    try {
                        Thread.sleep(80);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return ToolCallOutput.success("slow");
                }, null, HandlerLevel.CORE);
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    secondHandlerRuns.incrementAndGet();
                    return ToolCallOutput.success("should-not-run");
                }, null, HandlerLevel.CORE);

        ToolCallOutput result = bus.dispatch(toolCallEvent("any"), java.time.Duration.ofMillis(20));

        // The overrunning handler cannot be interrupted mid-flight, so its result stands...
        assertThat(result.result()).isEqualTo("slow");
        // ...but the next handler is never entered because the deadline already passed.
        assertThat(secondHandlerRuns).hasValue(0);
    }

    @Test
    @DisplayName("dispatch with a deadline still runs every handler when the budget is ample")
    void dispatchWithTimeoutRunsAllWhenBudgetIsAmple() {
        EventBusImpl bus = new EventBusImpl();
        AtomicInteger runs = new AtomicInteger();

        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    runs.incrementAndGet();
                    return ToolCallOutput.success("fast");
                }, null, HandlerLevel.CORE);

        ToolCallOutput result = bus.dispatch(toolCallEvent("any"), java.time.Duration.ofSeconds(5));

        assertThat(result.result()).isEqualTo("fast");
        assertThat(runs).hasValue(1);
    }

    @Test
    @DisplayName("a non-positive timeout is rejected")
    void nonPositiveTimeoutRejected() {
        EventBusImpl bus = new EventBusImpl();
        assertThatThrownBy(() -> bus.dispatch(toolCallEvent("any"), java.time.Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("registrations carry the owner id passed in, not a fixed platform owner")
    void registrationsKeepOwnerId() {
        EventBusImpl bus = new EventBusImpl();

        bus.registerEventHandlers("com.example.owner",
                List.of(new HandlerDeclaration(EventTypes.TOOL_CALL, (input, output) -> null)));

        assertThat(bus.getHandlers("*")).hasSize(1);
        assertThat(bus.getHandlers("*").get(0).pluginId()).isEqualTo("com.example.owner");
    }

    @Test
    @DisplayName("dispatch starts from an output pre-seeded on the event")
    void dispatchHonoursPreseededOutput() {
        EventBusImpl bus = new EventBusImpl();
        Event<ToolCallInput, ToolCallOutput> seeded = toolCallEvent("any")
                .withOutput(ToolCallOutput.success("seed"));

        // With no handlers the seeded output is the result rather than null.
        assertThat(bus.dispatch(seeded).result()).isEqualTo("seed");
    }

    @Test
    @DisplayName("a human handler registered with shortCircuit=false lets later tiers run")
    void shortCircuitFalseLetsLaterTiersRun() {
        EventBusImpl bus = new EventBusImpl();
        AtomicInteger laterRuns = new AtomicInteger();

        bus.registerEventHandlers("com.example.chain",
                List.of(new HandlerDeclaration(EventTypes.TOOL_CALL,
                        (input, output) -> ToolCallOutput.success("user-step"),
                        null, HandlerLevel.USER, false)));
        bus.registerEventHandler(EventTypes.TOOL_CALL,
                (input, output) -> {
                    laterRuns.incrementAndGet();
                    return ToolCallOutput.success("builtin-step");
                }, null, HandlerLevel.BUILTIN);

        ToolCallOutput result = bus.dispatch(toolCallEvent("any"));

        assertThat(laterRuns).hasValue(1);
        assertThat(result.result()).isEqualTo("builtin-step");
    }

    @Test
    @DisplayName("a plugin-scoped handler is skipped when the invocation gate refuses entry")
    void refusedGateSkipsHandler() {
        EventBusImpl bus = new EventBusImpl();
        AtomicInteger handlerRuns = new AtomicInteger();
        bus.setInvocationGate(new InvocationGate() {
            @Override
            public boolean enter(String ownerId) {
                return false;
            }

            @Override
            public void exit(String ownerId) {
            }
        });

        bus.registerEventHandlers("com.example.gated",
                List.of(new HandlerDeclaration(EventTypes.TOOL_CALL, (input, output) -> {
                    handlerRuns.incrementAndGet();
                    return ToolCallOutput.success("ran");
                })));

        assertThat(bus.dispatch(toolCallEvent("any"))).isNull();
        assertThat(handlerRuns).hasValue(0);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.EventHandler;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.events.HandlerDeclaration;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.HandlerRegistration;
import com.openjiuwen.core.events.MatchPattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Default {@link ExtensionEventBus} implementation.
 *
 * <h2>Design</h2>
 *
 * <p>Registrations live in a {@link ConcurrentHashMap} keyed by handler id for O(1) removal, and are
 * also indexed per event type in an immutable snapshot list. Every mutation rebuilds only the affected
 * type's list, so dispatch reads a stable snapshot without locking. This is what makes concurrent
 * dispatch and plugin hot-swap safe at the same time.</p>
 *
 * <h2>Dispatch order</h2>
 *
 * <p>Handlers run in {@link HandlerLevel} order: {@code USER}, {@code BUILTIN}, {@code CORE}. Within a
 * tier, registration order is preserved. When a handler at a short-circuit-capable tier returns a
 * non-null value, the chain stops there and that value is the dispatch result. A {@code CORE} handler
 * can never short-circuit, which guarantees the platform fallback always gets a chance to run.</p>
 *
 * <h2>Failure isolation</h2>
 *
 * <p>If a handler throws, the exception is logged and the chain continues with the previous output. A
 * single misbehaving plugin therefore cannot break dispatch for everyone else.</p>
 *
 * @since 2026-12-17
 */
public final class EventBusImpl implements ExtensionEventBus {
    /** Identifier reported for handlers registered by the platform rather than a plugin. */
    public static final String PLATFORM_OWNER = "platform";

    private static final Logger LOG = LoggerFactory.getLogger(EventBusImpl.class);

    /** Wildcard accepted by {@link #getHandlers(String)}. */
    private static final String ALL_TYPES = "*";

    private static final Comparator<Registration> DISPATCH_ORDER = Comparator
            .comparingInt((Registration r) -> r.level().ordinal())
            .thenComparingLong(Registration::sequence);

    private final ConcurrentHashMap<String, Registration> byId = new ConcurrentHashMap<>();

    /** Immutable per-type snapshots; replaced wholesale on mutation. */
    private final ConcurrentHashMap<String, List<Registration>> byType = new ConcurrentHashMap<>();

    /** Reverse index from event type to the ids registered for it, so a rebuild touches only that type. */
    private final ConcurrentHashMap<String, Set<String>> byTypeIndex = new ConcurrentHashMap<>();

    /** Optional in-flight accounting hook used by the plugin drain coordinator. */
    private volatile InvocationGate invocationGate = InvocationGate.NOOP;

    private final AtomicLong generation = new AtomicLong(0L);

    /** Monotonic registration counter establishing within-tier dispatch order. */
    private final AtomicLong sequence = new AtomicLong(0L);

    /**
     * Serialises the whole mutate-then-rebuild sequence.
     *
     * <p>Rebuilding a snapshot is a read-modify-write over {@link #byId} and {@link #byType}: two
     * concurrent registrations of the same event type could otherwise each read the map before the
     * other's insert and the later write would drop the earlier registration. Since both threads
     * needed the same per-type list, a single write lock is both correct and cheap — writers are rare
     * compared to dispatches, and dispatch stays completely lock free by reading the volatile
     * snapshot.</p>
     */
    private final ReentrantLock writeLock = new ReentrantLock();

    /**
     * Installs the in-flight accounting hook invoked around plugin handler execution.
     *
     * @param gate the gate to use, {@code null} to disable accounting
     */
    public void setInvocationGate(InvocationGate gate) {
        this.invocationGate = gate == null ? InvocationGate.NOOP : gate;
    }

    @Override
    public String registerEventHandler(
            String eventType,
            EventHandler<?, ?> handler,
            MatchPattern pattern,
            HandlerLevel level) {
        List<String> ids = registerEventHandlers(
                List.of(new HandlerDeclaration(eventType, handler, pattern, level)));
        return ids.get(0);
    }

    @Override
    public List<String> registerEventHandlers(List<HandlerDeclaration> declarations) {
        return registerFor(PLATFORM_OWNER, declarations);
    }

    @Override
    public List<String> registerEventHandlers(String ownerId, List<HandlerDeclaration> declarations) {
        return registerFor(ownerId, declarations);
    }

    private List<String> registerFor(String ownerId, List<HandlerDeclaration> declarations) {
        Objects.requireNonNull(declarations, "declarations");
        if (declarations.isEmpty()) {
            return List.of();
        }

        writeLock.lock();
        try {
            List<String> ids = registerEventHandlersLocked(ownerId, declarations);
            LOG.debug("registered {} handler(s) across {} type(s) for owner {}",
                    ids.size(), distinctTypes(byId, ids).size(), ownerId);
            return ids;
        } finally {
            writeLock.unlock();
        }
    }

    private static List<String> distinctTypes(ConcurrentHashMap<String, Registration> byId, List<String> ids) {
        Set<String> types = new LinkedHashSet<>();
        for (String id : ids) {
            Registration registration = byId.get(id);
            if (registration != null) {
                types.add(registration.eventType());
            }
        }
        return new ArrayList<>(types);
    }

    @Override
    public boolean unregisterEventHandler(String handlerId) {
        if (handlerId == null) {
            return false;
        }
        writeLock.lock();
        try {
            Registration removed = byId.remove(handlerId);
            if (removed == null) {
                return false;
            }
            removed.deactivate();
            Set<String> index = byTypeIndex.get(removed.eventType());
            if (index != null) {
                index.remove(handlerId);
            }
            rebuildSnapshot(removed.eventType());
            LOG.debug("unregistered handler {} for {}", handlerId, removed.eventType());
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int unregisterEventHandlers(List<String> handlerIds) {
        if (handlerIds == null || handlerIds.isEmpty()) {
            return 0;
        }
        writeLock.lock();
        try {
            int removed = unregisterEventHandlersLocked(handlerIds);
            LOG.debug("unregistered {} handler(s)", removed);
            return removed;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<String> replacePublished(
            List<String> oldHandlerIds,
            List<HandlerDeclaration> newDeclarations) {
        return replaceFor(PLATFORM_OWNER, oldHandlerIds, newDeclarations);
    }

    @Override
    public List<String> replacePublished(
            String ownerId,
            List<String> oldHandlerIds,
            List<HandlerDeclaration> newDeclarations) {
        return replaceFor(ownerId, oldHandlerIds, newDeclarations);
    }

    private List<String> replaceFor(
            String ownerId,
            List<String> oldHandlerIds,
            List<HandlerDeclaration> newDeclarations) {
        Objects.requireNonNull(newDeclarations, "newDeclarations");

        writeLock.lock();
        try {
            // Publish the replacement generation before withdrawing the old one. A dispatch racing with
            // this call therefore always observes at least one live handler for the affected types.
            generation.incrementAndGet();
            List<String> newIds = registerEventHandlersLocked(ownerId, newDeclarations);

            if (oldHandlerIds != null && !oldHandlerIds.isEmpty()) {
                unregisterEventHandlersLocked(oldHandlerIds);
            }

            LOG.debug("replacePublished: generation={} new={} retired={}",
                    generation.get(), newIds.size(),
                    oldHandlerIds == null ? 0 : oldHandlerIds.size());
            return newIds;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public <I, O> O dispatch(Event<I, O> event) {
        Objects.requireNonNull(event, "event");
        return dispatchInternal(event, Long.MAX_VALUE);
    }

    @Override
    public <I, O> O dispatch(Event<I, O> event, Duration timeout) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive, got " + timeout);
        }

        long deadline = System.nanoTime() + timeout.toNanos();
        return dispatchInternal(event, deadline);
    }

    /**
     * Walks the snapshot for the event type until a handler short-circuits or the deadline passes.
     *
     * <p>The chain starts from the output already attached to the event, so a caller seeding a value
     * through {@link Event#withOutput} is honoured rather than silently overwritten with null.</p>
     *
     * @param event    the event to dispatch
     * @param deadline absolute {@link System#nanoTime()} deadline, or {@link Long#MAX_VALUE}
     * @return the output produced by the chain, or the event output when nothing replaced it
     */
    @SuppressWarnings("unchecked")
    private <I, O> O dispatchInternal(Event<I, O> event, long deadline) {
        O output = event.output();
        for (Registration registration : snapshotFor(event.eventType())) {
            if (!registration.isActive()) {
                continue;
            }
            if (System.nanoTime() > deadline) {
                LOG.warn("dispatch of {} exceeded its deadline; remaining handlers skipped",
                        event.eventType());
                return output;
            }
            output = invoke(registration, event, output);
            if (output != null && registration.isShortCircuit()
                    && registration.level().canShortCircuit()) {
                return output;
            }
        }
        return output;
    }

    /**
     * Runs one handler, applying the match pattern and swallowing handler failures.
     *
     * <p>A handler owned by a plugin runs inside the {@link InvocationGate} so a concurrent withdrawal
     * can wait for it to finish before closing its class loader. If the gate refuses the call the
     * handler is skipped and the chain continues with the previous output.</p>
     *
     * <p>{@link Error}s are deliberately not caught: a fatal JVM condition must not be swallowed as if
     * the handler had simply returned nothing.</p>
     *
     * @param registration the registration being dispatched
     * @param event        the event being dispatched
     * @param current      the output accumulated by earlier handlers
     * @return the handler output when it produced one, otherwise {@code current}
     */
    @SuppressWarnings("unchecked")
    private <I, O> O invoke(Registration registration, Event<I, O> event, O current) {
        MatchPattern pattern = registration.matchPattern();
        if (pattern != null && event.supportsMatchPattern() && !pattern.matches(event)) {
            return current;
        }
        InvocationGate gate = invocationGate;
        String ownerId = registration.pluginId();
        boolean isTracked = !PLATFORM_OWNER.equals(ownerId);
        if (isTracked && !gate.enter(ownerId)) {
            LOG.debug("handler {} skipped: plugin {} is being withdrawn",
                    registration.handlerId(), ownerId);
            return current;
        }
        try {
            EventHandler<Object, Object> handler = registration.handler();
            Object result = handler.handle(event.input(), current);
            return result == null ? current : (O) result;
            // code-gate-ignore: G.ERR.02 — handler isolation contract: plugin handlers may throw any runtime exception and must not break the dispatch chain
        } catch (RuntimeException failure) {
            // Isolation: one broken handler must not take down the dispatch chain.
            LOG.error("handler {} failed for event {}; continuing with previous output",
                    registration.handlerId(), event.eventType(), failure);
            return current;
        } finally {
            if (isTracked) {
                gate.exit(ownerId);
            }
        }
    }

    @Override
    public List<HandlerRegistration> getHandlers(String eventType) {
        Objects.requireNonNull(eventType, "eventType");

        List<Registration> source;
        if (ALL_TYPES.equals(eventType)) {
            source = new ArrayList<>(byId.values());
            source.sort(DISPATCH_ORDER);
        } else {
            source = snapshotFor(eventType);
        }

        List<HandlerRegistration> projections = new ArrayList<>(source.size());
        for (Registration registration : source) {
            if (!registration.isActive()) {
                continue;
            }
            projections.add(new HandlerRegistration(
                    registration.handlerId(),
                    registration.pluginId(),
                    registration.eventType(),
                    registration.level(),
                    registration.matchPattern(),
                    registration.generation(),
                    registration.registeredAt()));
        }
        return List.copyOf(projections);
    }

    @Override
    public long getGeneration() {
        return generation.get();
    }

    /**
     * Number of live registrations, primarily for diagnostics and tests.
     *
     * @return the live registration count across every event type
     */
    public int size() {
        return byId.size();
    }

    private List<Registration> snapshotFor(String eventType) {
        List<Registration> snapshot = byType.get(eventType);
        return snapshot == null ? List.of() : snapshot;
    }

    /**
     * Registration body without lock acquisition, for callers that already hold {@link #writeLock}.
     *
     * @param ownerId      the owning plugin id
     * @param declarations the declarations to publish
     * @return handler ids in declaration order
     */
    private List<String> registerEventHandlersLocked(String ownerId, List<HandlerDeclaration> declarations) {
        if (declarations.isEmpty()) {
            return List.of();
        }
        long currentGeneration = generation.get();
        List<Registration> created = new ArrayList<>(declarations.size());
        List<String> ids = new ArrayList<>(declarations.size());
        for (HandlerDeclaration declaration : declarations) {
            Objects.requireNonNull(declaration, "declaration");
            String handlerId = UUID.randomUUID().toString();
            Registration registration = new Registration(
                    handlerId,
                    ownerId,
                    declaration.eventType(),
                    declaration.handler(),
                    declaration.matchPattern(),
                    declaration.effectiveLevel(),
                    currentGeneration,
                    sequence.getAndIncrement(),
                    declaration.isShortCircuit());
            created.add(registration);
            ids.add(handlerId);
        }
        for (Registration registration : created) {
            byId.put(registration.handlerId(), registration);
            byTypeIndex.compute(registration.eventType(), (type, idsForType) -> {
                Set<String> updated = idsForType == null ? ConcurrentHashMap.newKeySet() : idsForType;
                updated.add(registration.handlerId());
                return updated;
            });
        }
        for (String eventType : distinctTypes(created)) {
            rebuildSnapshot(eventType);
        }
        return List.copyOf(ids);
    }

    /**
     * Removal body without lock acquisition, for callers that already hold {@link #writeLock}.
     *
     * @param handlerIds the handlers to withdraw
     * @return the number actually removed
     */
    private int unregisterEventHandlersLocked(List<String> handlerIds) {
        int removed = 0;
        Set<String> touchedTypes = new LinkedHashSet<>();
        for (String handlerId : handlerIds) {
            if (handlerId == null) {
                continue;
            }
            Registration registration = byId.remove(handlerId);
            if (registration != null) {
                registration.deactivate();
                Set<String> index = byTypeIndex.get(registration.eventType());
                if (index != null) {
                    index.remove(handlerId);
                }
                touchedTypes.add(registration.eventType());
                removed++;
            }
        }
        for (String eventType : touchedTypes) {
            rebuildSnapshot(eventType);
        }
        return removed;
    }

    /**
     * Rebuilds the immutable dispatch list for one event type.
     *
     * <p>Called on every mutation. Copy-on-write keeps readers lock free while keeping the write path
     * proportional to the number of handlers on that one type rather than the whole bus, thanks to the
     * per-type index maintained on registration and removal.</p>
     *
     * @param eventType the event type whose snapshot to rebuild
     */
    private void rebuildSnapshot(String eventType) {
        Set<String> indexed = byTypeIndex.get(eventType);
        if (indexed == null || indexed.isEmpty()) {
            byTypeIndex.remove(eventType);
            byType.remove(eventType);
            return;
        }
        List<Registration> entries = new ArrayList<>(indexed.size());
        for (String handlerId : indexed) {
            Registration registration = byId.get(handlerId);
            if (registration != null && registration.isActive()) {
                entries.add(registration);
            }
        }
        if (entries.isEmpty()) {
            byTypeIndex.remove(eventType);
            byType.remove(eventType);
            return;
        }
        entries.sort(DISPATCH_ORDER);
        byType.put(eventType, Collections.unmodifiableList(entries));
    }

    /**
     * Retains only the distinct event types present in a batch, preserving first-seen order.
     *
     * @param registrations a batch of freshly created registrations
     * @return the distinct event types
     */
    private static List<String> distinctTypes(List<Registration> registrations) {
        Set<String> seen = new LinkedHashSet<>();
        for (Registration registration : registrations) {
            seen.add(registration.eventType());
        }
        return new ArrayList<>(seen);
    }

    /**
     * Convenience helper exposing the canonical lifecycle event types for smoke checks.
     *
     * @return the event types the platform itself registers handlers for
     */
    public static List<String> platformLifecycleTypes() {
        return List.of(
                EventTypes.EXTENSION_PREPARE,
                EventTypes.EXTENSION_PUBLISH,
                EventTypes.EXTENSION_RETIRE);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.events;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.subagent_runtime.SubagentExecutors;
import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Serializes every subagent event write to the parent session stream.
 *
 * <p>Python runs one event loop, so its parent stream is written sequentially by construction. In
 * Java a turn thread, a status callback and the control layer all write the same parent stream
 * from different threads, so this dispatcher owns the only write path: every event is queued and
 * one dedicated {@code subagent-events-<sid8>} thread calls {@code writeStream} in offer order
 * (design §6.2).</p>
 *
 * <p>Queue semantics, matching the Python emitters:</p>
 * <ul>
 *   <li>status and transcript events are never dropped to make room: each channel is capped
 *       separately and a full channel only logs a warning;</li>
 *   <li>activity events are bounded by {@code activityQueueSize} and the oldest queued activity is
 *       evicted to make room, counting the loss so the {@code truncated} marker can report it;</li>
 *   <li>each channel is disabled once {@code writeStream} threw three times in a row, so a broken
 *       stream never blocks a turn.</li>
 * </ul>
 *
 * <p>All three kinds share one queue so the global offer order survives: a status update offered
 * after the activities of a turn is never written before them. A per-channel queue would let the
 * status channel overtake queued activities.</p>
 *
 * <p>An event offered while no parent session is bound is discarded: the control layer binds the
 * session before any turn can run, which is the same result as Python having no emitter.</p>
 *
 * @since 0.1.19
 */
public final class SubagentEventDispatcher implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentEventDispatcher.class);

    /** Capacity of the loss-free status and transcript channels. */
    public static final int LOSS_FREE_QUEUE_CAPACITY = 1024;

    /** Consecutive write failures after which one channel stops writing. */
    public static final int MAX_CONSECUTIVE_FAILURES = 3;

    /** Bound on waiting for the writer thread when the dispatcher closes. */
    public static final long CLOSE_DRAIN_MILLIS = 5_000L;

    /** Bound on one idle wait of the writer thread, so it notices a missed signal promptly. */
    private static final long WRITER_IDLE_WAIT_MILLIS = 50L;

    private final Supplier<AgentSessionApi> sessionSupplier;
    private final ExecutorService eventPool;
    private final int activityQueueSize;

    /** Guards the queue and both conditions. */
    private final ReentrantLock queueLock = new ReentrantLock();
    private final Condition workAvailable = queueLock.newCondition();
    private final Condition idle = queueLock.newCondition();
    private final Deque<PendingEvent> queue = new ArrayDeque<>();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger pendingEvents = new AtomicInteger(0);
    private final AtomicInteger droppedActivities = new AtomicInteger(0);

    private volatile boolean statusDisabled;
    private volatile boolean transcriptDisabled;
    private volatile boolean activityDisabled;

    /** Written and read by the writer thread only. */
    private int statusFailures;
    private int transcriptFailures;
    private int activityFailures;

    /**
     * Creates a dispatcher that resolves the parent session at write time.
     *
     * <p>The session is read through a supplier so rebinding the control to a new parent session
     * for the same session id keeps writing to the live one.</p>
     *
     * @param sessionSupplier resolves the live parent session, {@code null} when none is bound yet
     * @param sessionId parent session id used for the event thread name
     * @param activityQueueSize maximum queued activity events, at least one
     */
    public SubagentEventDispatcher(Supplier<AgentSessionApi> sessionSupplier, String sessionId,
            int activityQueueSize) {
        this.sessionSupplier = sessionSupplier == null ? () -> null : sessionSupplier;
        this.activityQueueSize = Math.max(1, activityQueueSize);
        this.eventPool = SubagentExecutors.eventPool(sessionId);
    }

    // ---------------------------------------------------------------- offer

    /**
     * Queues one status update for serial writing.
     *
     * @param projection external status payload; ignored when {@code null} or the channel is disabled
     */
    public void offerStatus(Map<String, Object> projection) {
        if (projection == null || statusDisabled || closed.get()) {
            return;
        }
        queueLock.lock();
        try {
            if (countLocked(Channel.STATUS) >= LOSS_FREE_QUEUE_CAPACITY) {
                LOGGER.warn("[SubagentEventDispatcher] status channel full, dropping update: subagent_id={}",
                        projection.get("subagent_id"));
                return;
            }
            queue.addLast(new PendingEvent(Channel.STATUS, projection));
            pendingEvents.incrementAndGet();
            workAvailable.signalAll();
        } finally {
            queueLock.unlock();
        }
        ensureWriter();
    }

    /**
     * Queues one transcript message for serial writing.
     *
     * @param message transcript message; ignored when {@code null} or the channel is disabled
     */
    public void offerTranscript(SubagentMessage message) {
        if (message == null || transcriptDisabled || closed.get()) {
            return;
        }
        queueLock.lock();
        try {
            if (countLocked(Channel.TRANSCRIPT) >= LOSS_FREE_QUEUE_CAPACITY) {
                LOGGER.warn("[SubagentEventDispatcher] transcript channel full, dropping message: "
                        + "subagent_id={} seq={}", message.subagentId(), message.seq());
                return;
            }
            queue.addLast(new PendingEvent(Channel.TRANSCRIPT, message));
            pendingEvents.incrementAndGet();
            workAvailable.signalAll();
        } finally {
            queueLock.unlock();
        }
        ensureWriter();
    }

    /**
     * Queues one activity milestone for serial writing, evicting the oldest activity when full.
     *
     * @param activity activity milestone; ignored when {@code null} or the channel is disabled
     */
    public void offerActivity(SubagentActivity activity) {
        if (activity == null || activityDisabled || closed.get()) {
            return;
        }
        queueLock.lock();
        try {
            if (countLocked(Channel.ACTIVITY) >= activityQueueSize) {
                evictOldestActivityLocked();
            }
            queue.addLast(new PendingEvent(Channel.ACTIVITY, activity));
            pendingEvents.incrementAndGet();
            workAvailable.signalAll();
        } finally {
            queueLock.unlock();
        }
        ensureWriter();
    }

    /**
     * Returns how many activity events were evicted by the bounded activity channel.
     *
     * @return cumulative drop count
     */
    public int droppedActivities() {
        return droppedActivities.get();
    }

    /**
     * Reports whether the status channel stopped after repeated write failures.
     *
     * @return {@code true} once the channel was disabled
     */
    public boolean statusDisabled() {
        return statusDisabled;
    }

    /**
     * Reports whether the transcript channel stopped after repeated write failures.
     *
     * @return {@code true} once the channel was disabled
     */
    public boolean transcriptDisabled() {
        return transcriptDisabled;
    }

    /**
     * Reports whether the activity channel stopped after repeated write failures.
     *
     * @return {@code true} once the channel was disabled
     */
    public boolean activityDisabled() {
        return activityDisabled;
    }

    // ---------------------------------------------------------------- drain / idle

    /**
     * Blocks until every queued event reached the parent stream, or the wait times out.
     *
     * @param timeoutMillis maximum wait
     * @return {@code true} when nothing is queued and nothing is in flight
     */
    public boolean awaitIdle(long timeoutMillis) {
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        queueLock.lock();
        try {
            while (pendingEvents.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return pendingEvents.get() == 0;
                }
                idle.awaitNanos(remainingNanos);
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return pendingEvents.get() == 0;
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Stops accepting events, drains what is already queued and releases the writer thread.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        queueLock.lock();
        try {
            workAvailable.signalAll();
        } finally {
            queueLock.unlock();
        }
        awaitIdle(CLOSE_DRAIN_MILLIS);
        eventPool.shutdown();
        try {
            if (!eventPool.awaitTermination(CLOSE_DRAIN_MILLIS, TimeUnit.MILLISECONDS)) {
                eventPool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            eventPool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- writer thread

    private void ensureWriter() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            eventPool.execute(this::drainLoop);
        } catch (RuntimeException e) {
            started.set(false);
            LOGGER.warn("[SubagentEventDispatcher] cannot start writer: {}", e.toString());
        }
    }

    /**
     * Drains the queue in offer order until the dispatcher is closed and empty.
     *
     * <p>One thread, one queue: the parent stream sees events in exactly the order the control
     * layer offered them.</p>
     */
    private void drainLoop() {
        try {
            while (true) {
                PendingEvent event = pollNext();
                if (event != null) {
                    if (channelDisabled(event.channel())) {
                        // The channel already gave up; discard its backlog without touching the
                        // stream again, so a broken stream is never hammered.
                        markDone();
                        continue;
                    }
                    dispatch(event);
                    continue;
                }
                if (closed.get()) {
                    return;
                }
                awaitWork();
            }
        } finally {
            started.set(false);
        }
    }

    private void dispatch(PendingEvent event) {
        switch (event.channel()) {
            case STATUS -> writeStatus(event);
            case TRANSCRIPT -> writeTranscript(event);
            case ACTIVITY -> writeActivity(event);
        }
    }

    /**
     * Reports whether one channel already gave up, so its queued events are discarded instead of
     * being attempted against a stream that keeps failing.
     */
    private boolean channelDisabled(Channel channel) {
        return switch (channel) {
            case STATUS -> statusDisabled;
            case TRANSCRIPT -> transcriptDisabled;
            case ACTIVITY -> activityDisabled;
        };
    }

    private PendingEvent pollNext() {
        queueLock.lock();
        try {
            return queue.pollFirst();
        } finally {
            queueLock.unlock();
        }
    }

    private void awaitWork() {
        queueLock.lock();
        try {
            if (closed.get() || !queue.isEmpty()) {
                return;
            }
            workAvailable.await(WRITER_IDLE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            queueLock.unlock();
        }
    }

    private void writeStatus(PendingEvent event) {
        try {
            AgentSessionApi session = sessionSupplier.get();
            if (session == null) {
                return;
            }
            String eventType = SubagentStatusEvents.SUBAGENT_UPDATED_EVENT_TYPE;
            session.writeStream(new OutputSchema(eventType, 0, Map.of(eventType, event.payload())));
            statusFailures = 0;
        } catch (Exception e) {
            statusFailures++;
            if (statusFailures >= MAX_CONSECUTIVE_FAILURES) {
                statusDisabled = true;
                LOGGER.warn("[SubagentEventDispatcher] status channel disabled after {} failures: {}",
                        statusFailures, e.toString());
            }
        } finally {
            markDone();
        }
    }

    private void writeTranscript(PendingEvent event) {
        try {
            AgentSessionApi session = sessionSupplier.get();
            if (session == null) {
                return;
            }
            SubagentMessage message = (SubagentMessage) event.payload();
            String eventType = TranscriptEmitter.SUBAGENT_MESSAGE_EVENT_TYPE;
            session.writeStream(new OutputSchema(eventType, 0, Map.of(eventType, message.toMap())));
            transcriptFailures = 0;
        } catch (Exception e) {
            transcriptFailures++;
            if (transcriptFailures >= MAX_CONSECUTIVE_FAILURES) {
                transcriptDisabled = true;
                LOGGER.warn("[SubagentEventDispatcher] transcript channel disabled after {} failures: {}",
                        transcriptFailures, e.toString());
            }
        } finally {
            markDone();
        }
    }

    private void writeActivity(PendingEvent event) {
        try {
            AgentSessionApi session = sessionSupplier.get();
            if (session == null) {
                return;
            }
            SubagentActivity activity = (SubagentActivity) event.payload();
            String eventType = ActivityEmitter.SUBAGENT_ACTIVITY_EVENT_TYPE;
            session.writeStream(new OutputSchema(eventType, 0, Map.of(eventType, activity.toMap())));
            activityFailures = 0;
        } catch (Exception e) {
            activityFailures++;
            if (activityFailures >= MAX_CONSECUTIVE_FAILURES) {
                activityDisabled = true;
                LOGGER.warn("[SubagentEventDispatcher] activity channel disabled after {} failures: {}",
                        activityFailures, e.toString());
            }
        } finally {
            markDone();
        }
    }

    /**
     * Accounts one finished event and wakes the idle waiters when the backlog drained.
     *
     * <p>Signals under the lock {@link #awaitIdle(long)} waits on, so the waiter cannot miss the
     * transition: it re-checks {@code pendingEvents} while holding that same lock.</p>
     */
    private void markDone() {
        int remaining = pendingEvents.decrementAndGet();
        if (remaining > 0) {
            return;
        }
        queueLock.lock();
        try {
            idle.signalAll();
        } finally {
            queueLock.unlock();
        }
    }

    // ---------------------------------------------------------------- queue helpers

    private int countLocked(Channel channel) {
        int count = 0;
        for (PendingEvent event : queue) {
            if (event.channel() == channel) {
                count++;
            }
        }
        return count;
    }

    /**
     * Drops the oldest queued activity, leaving newer ones in place.
     *
     * @return {@code true} when one activity was evicted
     */
    private boolean evictOldestActivityLocked() {
        Iterator<PendingEvent> iterator = queue.iterator();
        while (iterator.hasNext()) {
            if (iterator.next().channel() == Channel.ACTIVITY) {
                iterator.remove();
                droppedActivities.incrementAndGet();
                if (pendingEvents.decrementAndGet() == 0) {
                    // Nothing left to write, so an idle waiter must not sit out its timeout.
                    idle.signalAll();
                }
                return true;
            }
        }
        return false;
    }

    /** Event kinds the dispatcher knows how to write. */
    private enum Channel {
        STATUS,
        TRANSCRIPT,
        ACTIVITY
    }

    /**
     * One queued event: the channel that decides how to write it and its payload.
     *
     * @param channel target channel
     * @param payload status payload map, transcript message or activity milestone
     */
    private record PendingEvent(Channel channel, Object payload) {
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.session.stream;

import java.util.ArrayList;
import java.util.List;

/**
 * Stream emitter that pushes data into {@link AsyncStreamQueue}.
 *
 * <p>The emitter deliberately knows nothing about agent result types or
 * checkpoint semantics. A stream producer may open a generic deferred-action
 * scope when it owns checkpoint finalization.</p>
 */
public class StreamEmitter {

    public static final String END_FRAME = "all streaming outputs finish";

    private final AsyncStreamQueue streamQueue;
    private volatile State state = State.OPEN;
    private List<Runnable> deferredActions;
    private List<Runnable> roundActions;
    private int checkpointDepth;
    private volatile RuntimeException streamFailure;

    public StreamEmitter() {
        this(new AsyncStreamQueue());
    }

    public StreamEmitter(AsyncStreamQueue streamQueue) {
        this.streamQueue = streamQueue;
    }

    public AsyncStreamQueue getStreamQueue() {
        return streamQueue;
    }

    public void emit(Object streamData) {
        if (state == State.CLOSED) {
            throw new RuntimeException("Can not emit data after the stream emitter is closed.");
        }
        streamQueue.send(streamData);
    }

    /**
     * Open one producer-owned checkpoint scope.
     *
     * @throws IllegalStateException if the stream checkpoint has already been finalized
     */
    public synchronized void beginCheckpoint() {
        if (checkpointDepth == 0) {
            if (state == State.CLOSED || state == State.COMMITTED || state == State.FAILED) {
                throw new IllegalStateException("Can not reopen a finalized stream checkpoint.");
            }
            deferredActions = new ArrayList<>();
            roundActions = new ArrayList<>();
            state = State.CHECKPOINTING;
        }
        checkpointDepth++;
    }

    /**
     * Defer an arbitrary producer action until all active checkpoint scopes
     * have completed successfully.
     *
     * @param action output action to defer
     * @return true when the action was deferred or discarded after failure
     */
    public synchronized boolean defer(Runnable action) {
        if (checkpointDepth == 0) {
            return false;
        }
        if (streamFailure == null && state != State.CLOSED) {
            deferredActions.add(action);
        }
        return true;
    }

    /**
     * Defer a completed round until its output can be released.
     *
     * @param action output action for this round
     * @return true if an active checkpoint handled the action
     */
    public synchronized boolean deferRound(Runnable action) {
        if (checkpointDepth == 0) {
            return false;
        }
        if (streamFailure == null && state != State.CLOSED) {
            roundActions.add(action);
        }
        return true;
    }

    /**
     * Release the producer's completed-round actions.
     */
    public void publishRound() {
        List<Runnable> actions;
        synchronized (this) {
            if (streamFailure != null || roundActions == null || roundActions.isEmpty()) {
                return;
            }
            actions = new ArrayList<>(roundActions);
            roundActions.clear();
        }
        runActions(actions);
    }

    /**
     * Complete one producer's checkpoint, releasing deferred output on the last one.
     *
     * @return true only for the producer responsible for closing this stream
     */
    public boolean completeCheckpoint() {
        List<Runnable> actions;
        List<Runnable> rounds;
        synchronized (this) {
            if (checkpointDepth == 0 || --checkpointDepth > 0) {
                return false;
            }
            actions = deferredActions;
            rounds = roundActions;
            deferredActions = null;
            roundActions = null;
            if (streamFailure != null || state == State.CLOSED) {
                return true;
            }
            state = State.COMMITTED;
        }
        runActions(rounds);
        if (streamFailure == null) {
            runActions(actions);
        }
        return true;
    }

    private void runActions(List<Runnable> actions) {
        for (Runnable action : actions) {
            var failure = StreamCheckpoint.runStreamAction(action);
            if (failure.isPresent()) {
                checkpointFailed(failure.get());
                break;
            }
        }
    }

    /**
     * Keep the first failure and attach subsequent distinct failures to it.
     *
     * @param failure failure to record
     */
    public synchronized void checkpointFailed(RuntimeException failure) {
        if (streamFailure == null) {
            streamFailure = failure;
        }
        if (streamFailure != failure) {
            streamFailure.addSuppressed(failure);
        }
        if (state != State.CLOSED) {
            state = State.FAILED;
        }
    }

    public RuntimeException streamFailure() {
        return streamFailure;
    }

    /**
     * Check whether the emitter has been closed.
     *
     * @return true if the emitter is closed
     */
    public boolean isClosed() {
        return state == State.CLOSED;
    }

    /**
     * Close the emitter and signal the end of the stream once if the queue is open.
     */
    public synchronized void close() {
        if (state == State.CLOSED) {
            return;
        }
        state = State.CLOSED;
        if (!streamQueue.isClosed()) {
            // END_FRAME is sent with a bounded total wait instead of the
            // bounded-retry-and-drop semantics used for regular data frames.
            streamQueue.sendCritical(END_FRAME);
        }
    }

    private enum State {
        OPEN,
        CHECKPOINTING,
        COMMITTED,
        FAILED,
        CLOSED
    }
}

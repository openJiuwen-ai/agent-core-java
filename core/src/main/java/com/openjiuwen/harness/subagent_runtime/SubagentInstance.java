/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.session.config.Config;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.subagent_runtime.model.ShutdownOp;
import com.openjiuwen.harness.subagent_runtime.model.SubagentOp;
import com.openjiuwen.harness.subagent_runtime.model.UserInputOp;
import com.openjiuwen.harness.subagent_runtime.project.TurnOutputAggregator;
import com.openjiuwen.harness.subagent_runtime.status.StatusChannel;
import com.openjiuwen.harness.subagent_runtime.status.StatusReceiver;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * One live subagent with a per-turn session factory and a serial op loop.
 *
 * <p>Mirrors {@code SubagentInstance} in
 * {@code openjiuwen/harness/subagent_runtime/instance.py}. Python's long-running worker task is
 * replaced by an on-demand driven loop: {@link #enqueue} offers an op and schedules
 * {@link #drainLoop()} on the worker pool, and the loop keeps polling until the queue is empty.</p>
 *
 * <p>State transitions and the three predicates ({@link #isEvictable()},
 * {@link #hasPendingWork()}, {@link #hasActiveTurn()}) follow the design contract literally because
 * they are the alignment criteria with the Python implementation.</p>
 *
 * @since 0.1.19
 */
public final class SubagentInstance {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentInstance.class);

    private static final String ERROR_CODE_TIMEOUT = "TIMEOUT";
    private static final String MESSAGE_TIMEOUT = "turn timeout";
    private static final String MESSAGE_STREAM_ERROR = "subagent stream reported error";
    private static final String MESSAGE_WORKER_INTERRUPTED = "subagent worker interrupted";

    /** Upper bound on the wait for the worker loop to exit during {@link #shutdown(String)}. */
    private static final long SHUTDOWN_WAIT_MILLIS = 30_000L;

    /** Upper bound on the wait for a cancelled turn thread to unwind. */
    private static final long CANCEL_GRACE_MILLIS = 5_000L;

    /**
     * Poll interval used while a claimed turn waits for the shared concurrency slot, so a
     * {@link #shutdown(String)} that arrives during the wait is observed instead of blocking the
     * worker thread in {@code Semaphore.acquire()} forever.
     */
    private static final long SLOT_POLL_MILLIS = 100L;

    private final String subagentId;
    private final String subagentType;
    private final String displayName;
    private final String role;
    private final String parentSessionId;
    private final DeepAgent agent;
    private final Supplier<AgentSessionApi> sessionFactory;
    private final Semaphore runningSemaphore;
    private final ExecutorService workerPool;
    private final ExecutorService turnPool;
    private final long turnTimeoutMillis;
    private final boolean includeParentSessionId;
    private final Hooks hooks;

    private final StatusChannel status = new StatusChannel();
    private final ConcurrentLinkedQueue<SubagentOp> ops = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean workerScheduled = new AtomicBoolean(false);
    private final AtomicBoolean shutdownStarted = new AtomicBoolean(false);
    private final CountDownLatch workerDone = new CountDownLatch(1);
    private final AtomicInteger turnCount = new AtomicInteger();

    private volatile TurnRun currentTurn;
    private volatile boolean turnClaimed;
    private volatile boolean shutdownRequested;
    private volatile boolean closed;
    private volatile String lastOutput;
    private volatile String lastTaskId;
    private volatile String currentTaskId;

    /**
     * Creates an instance bound to its construction parameters and lifecycle hooks.
     *
     * @param params construction parameters, must carry a worker pool and a turn pool
     * @param hooks lifecycle hooks, a no-op hook set when {@code null}
     */
    public SubagentInstance(SubagentInstanceParams params, Hooks hooks) {
        SubagentInstanceParams effective = params == null ? SubagentInstanceParams.builder().build() : params;
        if (effective.workerPool() == null || effective.turnPool() == null) {
            throw new IllegalArgumentException("workerPool and turnPool are required");
        }
        this.subagentId = effective.subagentId();
        this.subagentType = effective.subagentType();
        this.displayName = effective.displayName();
        this.role = effective.role();
        this.parentSessionId = effective.parentSessionId();
        this.agent = effective.agent();
        this.sessionFactory = effective.sessionFactory();
        this.runningSemaphore = effective.runningSemaphore() == null
                ? new Semaphore(Integer.MAX_VALUE) : effective.runningSemaphore();
        this.workerPool = effective.workerPool();
        this.turnPool = effective.turnPool();
        this.turnTimeoutMillis = effective.turnTimeoutMillis();
        this.includeParentSessionId = effective.includeParentSessionId();
        this.hooks = hooks == null ? new Hooks() { } : hooks;
    }

    public String subagentId() {
        return subagentId;
    }

    public String subagentType() {
        return subagentType;
    }

    public String displayName() {
        return displayName;
    }

    public String role() {
        return role;
    }

    public String parentSessionId() {
        return parentSessionId;
    }

    /**
     * Returns the current status without blocking.
     *
     * @return current status, never {@code null}
     */
    public SubagentStatus agentStatus() {
        return status.current();
    }

    /**
     * Returns the number of published status changes, used as the external revision.
     *
     * @return {@code status.version()}
     */
    public int revision() {
        return status.version();
    }

    /**
     * Creates a subscriber positioned at the current status version.
     *
     * @return new receiver
     */
    public StatusReceiver subscribeStatus() {
        return status.newReceiver();
    }

    /**
     * Publishes a status written by the control layer.
     *
     * <p>Mirrors the Python control layer writing {@code instance.status.set(...)} directly: the
     * channel is updated but {@link Hooks#onStatusChanged} is not fired because the caller emits
     * the external view itself.</p>
     *
     * @param next new status, ignored when {@code null}
     */
    public void publishStatus(SubagentStatus next) {
        status.set(next);
    }

    /**
     * Reports whether the instance can be dropped from the live set to free a quota slot.
     *
     * @return {@code true} when not closed, the status is not {@code RUNNING}, no live turn blocks
     *         it and the op queue is empty
     */
    public boolean isEvictable() {
        if (closed) {
            return false;
        }
        SubagentStatusKind kind = status.current().kind();
        if (kind == SubagentStatusKind.RUNNING) {
            return false;
        }
        if (isCurrentTurnAlive()) {
            if (kind == SubagentStatusKind.RUNNING || kind == SubagentStatusKind.PENDING_INIT) {
                return false;
            }
        }
        return ops.isEmpty();
    }

    /**
     * Reports whether this instance was shut down.
     *
     * @return {@code true} after the {@code CLOSED} status was published
     */
    public boolean isClosed() {
        return closed;
    }

    /**
     * Reports whether a turn is active or queued after a prior final status.
     *
     * @return {@code true} when the queue is not empty, a turn is alive, or the status is
     *         {@code PENDING_INIT}/{@code RUNNING}
     */
    public boolean hasPendingWork() {
        if (closed) {
            return false;
        }
        if (!ops.isEmpty()) {
            return true;
        }
        if (isCurrentTurnAlive()) {
            return true;
        }
        SubagentStatusKind kind = status.current().kind();
        return kind == SubagentStatusKind.PENDING_INIT || kind == SubagentStatusKind.RUNNING;
    }

    /**
     * Reports whether a user-input turn is queued or currently executing.
     *
     * @return {@code true} when a turn was claimed, the queue is not empty, or a turn is alive
     */
    public boolean hasActiveTurn() {
        return turnClaimed || !ops.isEmpty() || isCurrentTurnAlive();
    }

    public String lastOutput() {
        return lastOutput;
    }

    public String lastTaskId() {
        return lastTaskId;
    }

    public String currentTaskId() {
        return currentTaskId;
    }

    /**
     * Number of turns that reached their {@code finally} block, usable as a quiescence anchor.
     *
     * @return completed turn executions
     */
    public int turnCount() {
        return turnCount.get();
    }

    /**
     * Ensures the serial op loop is scheduled when work is waiting.
     *
     * <p>Idempotent: the loop is driven on demand, so this only re-checks the queue.</p>
     */
    public void startWorker() {
        if (!ops.isEmpty()) {
            scheduleWorker();
        }
    }

    /**
     * Appends an op to the serial queue and schedules the worker.
     *
     * @param op op to run, ignored when {@code null}
     */
    public void enqueue(SubagentOp op) {
        if (op == null) {
            return;
        }
        ops.offer(op);
        scheduleWorker();
    }

    /**
     * Cancels the turn that is currently running and waits, bounded, for it to unwind.
     *
     * <p>Mirrors Python's {@code await asyncio.wait({run})}: the caller may rely on the cancelled
     * turn body having stopped touching the session before the next turn starts.</p>
     *
     * @return {@code true} when a running turn was actually cancelled
     */
    public boolean interrupt() {
        TurnRun run = currentTurn;
        if (run == null) {
            return false;
        }
        Future<Void> future = run.future;
        if (future != null && future.isDone()) {
            return false;
        }
        run.aborted = true;
        // Published here, not in the worker thread, so the caller that asked for the interrupt
        // observes INTERRUPTED as soon as interrupt() returns.
        publishInterruptedIfNeeded();
        ReActAgent.requestCancel(run.session);
        if (future != null) {
            future.cancel(true);
        }
        awaitTurnUnwind(run);
        return true;
    }

    /**
     * Shuts the instance down: cancels the running turn, drops ops that never started, queues a
     * {@link ShutdownOp} and waits for the worker loop to exit.
     *
     * <p>Idempotent. Deliberately not {@code synchronized}: the wait may last up to
     * {@value #SHUTDOWN_WAIT_MILLIS} ms and the worker thread must stay able to publish status
     * while it runs (lock order is {@code Control -> Registry -> Instance -> ops}).</p>
     *
     * @param reason close reason recorded on the {@code CLOSED} status
     */
    public void shutdown(String reason) {
        if (closed) {
            return;
        }
        if (shutdownStarted.compareAndSet(false, true)) {
            shutdownRequested = true;
            interrupt();
            // Ops that never started are dropped so a queued turn cannot delay the shutdown.
            ops.clear();
            ops.offer(new ShutdownOp(reason));
            scheduleWorker();
        }
        awaitWorkerExit();
    }

    private boolean isCurrentTurnAlive() {
        TurnRun run = currentTurn;
        return run != null && run.future != null && !run.future.isDone();
    }

    private void scheduleWorker() {
        if (workerScheduled.compareAndSet(false, true)) {
            workerPool.execute(this::drainLoop);
        }
    }

    /**
     * Serial op loop. Runs until the queue is empty, then releases the schedule flag and re-checks
     * the queue so a concurrent {@link #enqueue} can never lose its wake-up.
     */
    private void drainLoop() {
        // Worker threads are pooled; a stale workflow map would leak into the next task.
        Config.WORKFLOW_SESSION_VARS.set(new HashMap<>());
        try {
            while (true) {
                SubagentOp op = ops.poll();
                if (op == null) {
                    workerScheduled.set(false);
                    if (ops.isEmpty()) {
                        return;
                    }
                    if (!workerScheduled.compareAndSet(false, true)) {
                        // Another enqueue already re-scheduled the loop.
                        return;
                    }
                    continue;
                }
                try {
                    if (op instanceof ShutdownOp shutdownOp) {
                        handleShutdown(shutdownOp);
                        return;
                    }
                    if (op instanceof UserInputOp inputOp) {
                        handleUserInput(inputOp);
                    }
                } catch (RuntimeException e) {
                    LOGGER.warn("[SubagentInstance] op handling failed: subagent_id={} type={} error={}",
                            subagentId, op.getClass().getSimpleName(), e.toString());
                }
            }
        } finally {
            Config.WORKFLOW_SESSION_VARS.remove();
        }
    }

    private void handleUserInput(UserInputOp op) {
        // Claim the turn before waiting for the shared concurrency slot. During that wait the op is
        // no longer queued and no current turn exists yet, so both signals alone would report idle.
        turnClaimed = true;
        currentTaskId = op.taskId();
        boolean slotAcquired = false;
        try {
            if (!acquireSlot()) {
                return;
            }
            slotAcquired = true;
            if (shutdownRequested || closed) {
                // Shutdown wins over a turn that has not started yet.
                return;
            }
            setStatus(SubagentStatus.running());
            TurnRun run = new TurnRun();
            run.future = turnPool.submit(() -> {
                runOneTurn(op, run);
                return null;
            });
            currentTurn = run;
            dispatchTurn(run);
        } finally {
            if (slotAcquired) {
                runningSemaphore.release();
            }
            turnClaimed = false;
        }
    }

    private void dispatchTurn(TurnRun run) {
        try {
            if (turnTimeoutMillis > 0) {
                run.future.get(turnTimeoutMillis, TimeUnit.MILLISECONDS);
            } else {
                run.future.get();
            }
        } catch (TimeoutException e) {
            onTurnTimeout(run);
        } catch (CancellationException e) {
            onTurnCancelled(run);
        } catch (ExecutionException e) {
            onTurnFailed(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            onWorkerInterrupted(run);
        } finally {
            currentTurn = null;
        }
    }

    /**
     * Acquires one concurrency permit, giving up when a shutdown was requested while waiting.
     *
     * @return {@code true} when a permit was acquired
     */
    private boolean acquireSlot() {
        while (true) {
            try {
                if (runningSemaphore.tryAcquire(SLOT_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (shutdownRequested || closed) {
                return false;
            }
        }
    }

    /**
     * Publishes {@code INTERRUPTED} unless a terminal status was already recorded.
     *
     * <p>{@link #interrupt()} publishes it synchronously so the caller observes it as soon as the
     * call returns; this guard covers the worker-side cancellation paths, which must not overwrite
     * a status that already moved on (for example a timeout).</p>
     */
    private void publishInterruptedIfNeeded() {
        SubagentStatus current = status.current();
        // INTERRUPTED is not final, so a status check alone would publish it twice: once from
        // interrupt() and once from the worker side, bumping the revision for no new information.
        if (current.kind() == SubagentStatusKind.INTERRUPTED || current.isFinal()) {
            return;
        }
        setStatus(SubagentStatus.interrupted());
    }

    private void onTurnTimeout(TurnRun run) {
        if (run != null) {
            // Published before the status so the turn body, once interrupted, cannot slip in and
            // replace the timeout with the cancellation error it unwinds with.
            run.aborted = true;
        }
        if (!status.current().isFinal()) {
            setStatus(SubagentStatus.errored(MESSAGE_TIMEOUT, ERROR_CODE_TIMEOUT));
        }
        abortTurn(run);
    }

    private void onTurnCancelled(TurnRun run) {
        if (run.aborted) {
            publishInterruptedIfNeeded();
            awaitTurnUnwind(run);
            return;
        }
        // Cancelled without an explicit interrupt request: the worker loop keeps serving queued
        // ops, so the turn has to be aborted hard before the next op starts.
        LOGGER.warn("[SubagentInstance] turn cancelled without interrupt request: subagent_id={}", subagentId);
        abortTurn(run);
    }

    private void onWorkerInterrupted(TurnRun run) {
        if (run.aborted) {
            publishInterruptedIfNeeded();
            awaitTurnUnwind(run);
            return;
        }
        if (!status.current().isFinal()) {
            setStatus(SubagentStatus.errored(MESSAGE_WORKER_INTERRUPTED));
        }
        abortTurn(run);
    }

    private void onTurnFailed(Throwable cause) {
        LOGGER.warn("[SubagentInstance] turn failed: subagent_id={} error={}",
                subagentId, cause == null ? "null" : cause.toString());
        if (!status.current().isFinal()) {
            setStatus(SubagentStatus.errored(messageOf(cause)));
        }
    }

    /**
     * Hard-aborts the running turn: cooperative cancel on the session, interrupt of the turn
     * thread, then a bounded wait for the turn body to unwind so the next turn cannot interleave.
     */
    private void abortTurn(TurnRun run) {
        if (run == null) {
            return;
        }
        ReActAgent.requestCancel(run.session);
        if (run.future != null) {
            run.future.cancel(true);
        }
        if (run.cancelBeforeStart()) {
            // Cancelled before the body began: it will never run, so nobody else signals done.
            run.done.countDown();
            return;
        }
        awaitTurnUnwind(run);
    }

    private void awaitTurnUnwind(TurnRun run) {
        if (run == null) {
            return;
        }
        try {
            if (!run.done.await(CANCEL_GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
                LOGGER.warn("[SubagentInstance] turn thread did not finish within grace: subagent_id={}",
                        subagentId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handleShutdown(ShutdownOp op) {
        try {
            if (closed) {
                return;
            }
            interrupt();
            setStatus(SubagentStatus.closed(op.resolvedReason()));
            status.close();
            closed = true;
        } finally {
            workerDone.countDown();
        }
    }

    private void awaitWorkerExit() {
        try {
            if (!workerDone.await(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                LOGGER.warn("[SubagentInstance] shutdown timed out waiting for worker: subagent_id={}",
                        subagentId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("[SubagentInstance] shutdown interrupted while waiting: subagent_id={}", subagentId);
        }
    }

    /**
     * Publishes a status: the channel is updated first, the hook runs afterwards, matching
     * Python's {@code _set_status} ordering.
     *
     * @param next new status
     */
    private void setStatus(SubagentStatus next) {
        if (next == null) {
            return;
        }
        SubagentStatus current = status.current();
        if (current != null && current.kind() == SubagentStatusKind.CLOSED
                && next.kind() != SubagentStatusKind.CLOSED) {
            LOGGER.warn("[SubagentInstance] ignoring transition after close: subagent_id={} to={}",
                    subagentId, next.kind());
            return;
        }
        status.set(next);
        try {
            hooks.onStatusChanged(next);
        } catch (RuntimeException e) {
            LOGGER.warn("[SubagentInstance] status hook failed: subagent_id={} to={} error={}",
                    subagentId, next.kind(), e.toString());
        }
    }

    private Map<String, Object> buildStreamInputs(UserInputOp op) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", op.query() == null ? "" : op.query());
        inputs.put("conversation_id", subagentId);
        if (includeParentSessionId) {
            inputs.put("parent_session_id", parentSessionId);
        }
        return inputs;
    }

    private void settleTurn(UserInputOp op, TurnOutputAggregator aggregator) {
        String output = aggregator.output();
        if (aggregator.isError()) {
            setStatus(SubagentStatus.errored(
                    output == null || output.isEmpty() ? MESSAGE_STREAM_ERROR : output));
            return;
        }
        lastOutput = output;
        lastTaskId = op.taskId();
        setStatus(SubagentStatus.completed(output));
    }

    private void finalizeTurn(AgentSessionApi session, boolean succeeded) {
        closeSessionQuietly(session);
        hooks.onTurnFinished(session, succeeded);
    }

    private static void closeSessionQuietly(AgentSessionApi session) {
        if (session == null) {
            return;
        }
        try {
            session.closeStream();
        } catch (Exception e) {
            LOGGER.debug("[SubagentInstance] failed to close subagent session stream quietly: {}", e.toString());
        }
    }

    /**
     * Runs one turn on the turn pool thread.
     *
     * <p>Cross-thread thread locals are bound before the turn body and restored in the
     * {@code finally} block: {@code SessionContextHolder} receives the turn session (an
     * {@code AgentSessionApi}, never the {@code DeepAgent}) and {@code TenantContextHolder}
     * receives the session tenant so tenant-scoped tools resolve the same workspace.</p>
     *
     * @param op user input op that started this turn
     * @param run per-turn bookkeeping shared with the worker thread
     */
    private void runOneTurn(UserInputOp op, TurnRun run) {
        if (!run.claimStart()) {
            // Cancelled before the body began: report completion so the worker stops waiting
            // without touching the session at all.
            run.done.countDown();
            return;
        }
        Object previousSession = SessionContextHolder.getCurrentSession();
        TenantContext previousTenant = TenantContextHolder.getCurrentTenant();
        try {
            AgentSessionApi session = sessionFactory == null ? null : sessionFactory.get();
            run.session = session;
            SessionContextHolder.setCurrentSession(session);
            TenantContext tenant = session == null ? null : session.getTenantContext();
            if (tenant != null) {
                TenantContextHolder.setCurrentTenant(tenant);
            }
            TurnOutputAggregator aggregator = new TurnOutputAggregator();
            boolean succeeded = false;
            try {
                Map<String, Object> inputs = buildStreamInputs(op);
                if (session != null) {
                    session.preRun(Map.of("inputs", inputs));
                }
                hooks.onTurnStart(session);
                hooks.onTurnStreamStart(op);
                Iterator<Object> chunks = agent == null ? null : agent.stream(inputs, session);
                while (chunks != null && chunks.hasNext()) {
                    Object chunk = chunks.next();
                    aggregator.consume(chunk);
                    hooks.onChunk(chunk);
                }
                hooks.onTurnStreamEnd(op, aggregator);
                if (run.aborted) {
                    // The stream noticed the cancel and returned quietly: the terminal INTERRUPTED
                    // status was already published by interrupt(), so settling here would clobber it.
                    return;
                }
                settleTurn(op, aggregator);
                succeeded = !aggregator.isError()
                        && status.current().kind() == SubagentStatusKind.COMPLETED;
            } catch (BaseError e) {
                if (abandonIfInterrupted(run)) {
                    // A cancelled turn surfaces as an error from the iterator: keep INTERRUPTED.
                    return;
                }
                setStatus(SubagentStatus.errored(messageOf(e),
                        e.getStatus() == null ? null : e.getStatus().name()));
                throw e;
            } catch (RuntimeException e) {
                if (abandonIfInterrupted(run)) {
                    return;
                }
                setStatus(SubagentStatus.errored(messageOf(e)));
                throw e;
            } finally {
                finalizeTurn(session, succeeded);
            }
        } finally {
            SessionContextHolder.restoreCurrentSession(previousSession);
            restoreTenant(previousTenant);
            turnCount.incrementAndGet();
            run.done.countDown();
        }
    }

    /**
     * Reports whether the turn body failed only because it was cancelled on request.
     *
     * <p>A cancelled turn surfaces as an exception on the turn thread ({@code ReActAgent}'s
     * cooperative cancel unwinds the iterator with an error). Reporting {@code ERRORED} for it
     * would overwrite the terminal {@code INTERRUPTED} status, so the body is abandoned instead.</p>
     *
     * @return {@code true} when the failure is a cancellation side effect
     */
    private boolean abandonIfInterrupted(TurnRun run) {
        if (run == null || !run.aborted) {
            return false;
        }
        LOGGER.debug("[SubagentInstance] turn body unwound after cancellation: subagent_id={}", subagentId);
        return true;
    }

    private static void restoreTenant(TenantContext previous) {
        if (previous == null) {
            TenantContextHolder.clearCurrentTenant();
        } else {
            TenantContextHolder.setCurrentTenant(previous);
        }
    }

    private static String messageOf(Throwable throwable) {
        if (throwable == null) {
            return "";
        }
        String message = throwable.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        return throwable.getClass().getSimpleName();
    }

    /**
     * Per-turn bookkeeping shared between the worker thread and the turn pool thread.
     */
    private static final class TurnRun {
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicBoolean started = new AtomicBoolean(false);
        private volatile Future<Void> future;
        private volatile AgentSessionApi session;
        /**
         * Set by {@link #interrupt()} before the turn thread is cancelled. Per-turn and never
         * cleared, so the turn body can tell a cancellation unwind from a genuine failure without
         * racing against the worker thread's bookkeeping.
         */
        private volatile boolean aborted;

        /**
         * Claims the turn body for this thread.
         *
         * @return {@code true} when the body may run, {@code false} when it was already cancelled
         */
        private boolean claimStart() {
            return started.compareAndSet(false, true);
        }

        /**
         * Reports whether the turn was cancelled before its body ever started.
         *
         * @return {@code true} when the body will never run
         */
        private boolean cancelBeforeStart() {
            return started.compareAndSet(false, true);
        }
    }

    /**
     * Lifecycle hooks implemented by the session manager so the instance stays free of projector,
     * persistence and event concerns.
     *
     * <p>Mirrors the callback parameters of {@code SubagentInstance} in
     * {@code openjiuwen/harness/subagent_runtime/instance.py}. Every hook is a no-op by default.</p>
     */
    public interface Hooks {

        /**
         * Called for every streamed chunk after the aggregator consumed it.
         *
         * @param chunk streamed chunk
         */
        default void onChunk(Object chunk) {
        }

        /**
         * Called before the turn stream starts, after the session pre-run.
         *
         * @param turnSession session used by this turn
         */
        default void onTurnStart(AgentSessionApi turnSession) {
        }

        /**
         * Called once per turn after the stream was closed.
         *
         * @param turnSession session used by this turn
         * @param succeeded whether the turn ended {@code COMPLETED} without a stream error
         */
        default void onTurnFinished(AgentSessionApi turnSession, boolean succeeded) {
        }

        /**
         * Called after every published status, never before {@code StatusChannel.set}.
         *
         * @param status newly published status
         */
        default void onStatusChanged(SubagentStatus status) {
        }

        /**
         * Called before the subagent stream is consumed.
         *
         * @param op user input op that started the turn
         */
        default void onTurnStreamStart(UserInputOp op) {
        }

        /**
         * Called after the stream is drained and before the terminal status is published.
         *
         * @param op user input op that started the turn
         * @param aggregator aggregator holding the turn output
         */
        default void onTurnStreamEnd(UserInputOp op, TurnOutputAggregator aggregator) {
        }
    }
}

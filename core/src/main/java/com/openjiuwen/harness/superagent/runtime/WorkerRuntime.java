/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener;
import com.openjiuwen.harness.superagent.worker.WorkerEventSink;
import com.openjiuwen.harness.superagent.worker.WorkerTelemetry;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.session.stream.OutputSchema;

import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * One running worker.
 *
 * <p>The worker owns its agent session; external callers may only interject,
 * cancel, or read a snapshot.</p>
 *
 * @since 0.1.17
 */
public final class WorkerRuntime implements AutoCloseable {
    private final InvocationContext context;
    private final WorkerEventSink sink;
    private final Consumer<WorkerRuntime> onTerminal;
    private final ProgressContract contract;
    private final AgentStreamListener streamListener;
    private final AtomicReference<WorkerState> state = new AtomicReference<>(WorkerState.CREATED);
    private final AtomicReference<Instant> updatedAt = new AtomicReference<>(Instant.now());
    private final AtomicReference<String> lastMessage = new AtomicReference<>();

    private volatile CompletableFuture<Map<String, Object>> current;

    public WorkerRuntime(InvocationContext context, WorkerEventSink sink,
                         Consumer<WorkerRuntime> onTerminal) {
        this(context, sink, onTerminal, null);
    }

    public WorkerRuntime(InvocationContext context, WorkerEventSink sink,
                         Consumer<WorkerRuntime> onTerminal, ProgressContract contract) {
        this(context, sink, onTerminal, contract, null);
    }

    /**
     * Create a worker runtime.
     *
     * @param context owned agent/session context
     * @param sink worker event sink
     * @param onTerminal terminal callback
     * @param contract progress contract, or {@code null}
     * @param streamListener incremental chunk listener, or {@code null}
     */
    public WorkerRuntime(InvocationContext context, WorkerEventSink sink,
                         Consumer<WorkerRuntime> onTerminal, ProgressContract contract,
                         AgentStreamListener streamListener) {
        this.context = Objects.requireNonNull(context, "context must not be null");
        this.sink = Objects.requireNonNull(sink, "sink must not be null");
        this.onTerminal = onTerminal == null ? ignored -> { } : onTerminal;
        this.contract = contract;
        this.streamListener = streamListener;
    }

    public InvocationContext context() {
        return context;
    }

    /**
     * Contract signed at admission, or {@code null} when dispatched without one.
     *
     * @return the admission contract, or {@code null}
     */
    public ProgressContract contract() {
        return contract;
    }

    /**
     * Worker telemetry read by the sentinel.
     *
     * @return telemetry of the owned context
     */
    public WorkerTelemetry telemetry() {
        return context.telemetry();
    }

    /**
     * Start the worker; returns immediately.
     */
    public void start() {
        transition(WorkerState.RUNNING);
        Loggers.AGENT.info("worker starting: worker={}, kind={}, task={}", workerId(),
                context.spec().kind(), contract == null ? null : contract.taskId());
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", context.spec().initialTask());
        inputs.put(ContextMessageOrigin.METADATA_KEY,
                ContextMessageOrigin.INTERNAL_MESSAGE);
        inputs.put("conversation_id", context.sessionId());
        try {
            current = CompletableFuture.supplyAsync(
                    () -> streamTurn(inputs),
                    context.executor());
        } catch (RejectedExecutionException error) {
            Loggers.AGENT.warning("worker start failed: " + workerId(), error);
            finish(null, error);
            return;
        }
        current.whenComplete(this::finish);
    }

    /**
     * Run the worker turn as a stream, forwarding chunks to the host listener.
     *
     * <p>The terminal {@code answer} chunk supplies the same result map as
     * {@code invokeAsync}; it is not forwarded.</p>
     *
     * @param inputs model inputs for the turn
     * @return the merged payload of the terminal answer chunk
     */
    private Map<String, Object> streamTurn(Map<String, Object> inputs) {
        Map<String, Object> result = new LinkedHashMap<>();
        AgentStreamListener listener = streamListener;
        AgentStreamListener.StreamScope scope = AgentStreamListener.StreamScope.worker(
                context.sessionId(), workerId(), contract == null ? null : contract.taskId());
        Iterator<Object> chunks = context.agent().stream(inputs, context.sessionApi());
        while (chunks.hasNext()) {
            Object chunk = chunks.next();
            if (!(chunk instanceof OutputSchema output)) {
                continue;
            }
            String type = output.getType();
            Map<String, Object> payload = toPayloadMap(output.getPayload());
            if (listener != null && type != null && !"answer".equals(type)) {
                forwardChunk(listener, scope, type, output.getIndex(), payload);
            }
            if ("answer".equals(type)) {
                mergeAnswer(result, payload);
            }
            if ("error".equals(type)) {
                throw new IllegalStateException(String.valueOf(payload.getOrDefault("output", "agent stream failed")));
            }
            // Other chunk types are forward-only and were already delivered to the listener.
        }
        return result;
    }

    /**
     * Forward one non-answer chunk to the host listener.
     *
     * <p>A failing listener must not abort the worker turn, so listener
     * failures are logged and skipped.</p>
     *
     * @param listener listener to notify
     * @param scope stream scope of this worker
     * @param type chunk type
     * @param index chunk index inside the turn
     * @param payload chunk payload
     */
    private void forwardChunk(AgentStreamListener listener, AgentStreamListener.StreamScope scope,
                              String type, int index, Map<String, Object> payload) {
        Optional<Throwable> failure = IsolatedActions.runIsolated(
                () -> listener.onChunk(scope, type, index, payload));
        if (failure.isPresent()) {
            Throwable error = failure.get();
            if (error instanceof Error fatal) {
                throw fatal;
            }
            Loggers.AGENT.warning("worker stream listener failed for worker=" + workerId()
                    + " type=" + type, error);
        }
    }

    /**
     * Merge the terminal answer payload into the turn result.
     *
     * @param result result map to update
     * @param payload terminal answer chunk payload
     */
    private static void mergeAnswer(Map<String, Object> result, Map<String, Object> payload) {
        Object value = payload.get("output");
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return;
        }
        if (value != null) {
            result.put("output", value);
        }
        // A terminal chunk that carries no output value records nothing.
    }

    private static Map<String, Object> toPayloadMap(Object payload) {
        if (payload instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return copy;
        }
        return Map.of();
    }

    /**
     * Inject a follow-up message into the running worker.
     *
     * @param text interjection text
     * @return {@code true} when the worker accepted it
     */
    public boolean interject(String text) {
        if (text == null || text.isBlank() || !isRunning()) {
            return false;
        }
        context.agent().steer(text, context.sessionApi());
        lastMessage.set(text.strip());
        Loggers.AGENT.info("worker interjection accepted: worker={}, chars={}", workerId(), text);
        return true;
    }

    /**
     * Cancel the worker.
     *
     * @return {@code true} when a cancellation was requested
     */
    public boolean cancel() {
        if (!isRunning()) {
            return false;
        }
        context.agent().requestAbort(context.sessionId());
        transition(WorkerState.CANCELLED);
        Loggers.AGENT.info("worker cancel requested: worker={}", workerId());
        return true;
    }

    /**
     * Whether the worker is running.
     *
     * @return {@code true} while the worker is queued or running
     */
    public boolean isRunning() {
        WorkerState currentState = state.get();
        return currentState == WorkerState.RUNNING || currentState == WorkerState.QUEUED;
    }

    /**
     * Current lifecycle state of the worker.
     *
     * @return the current state
     */
    public WorkerState state() {
        return state.get();
    }

    /**
     * Identifier of this worker.
     *
     * @return the worker identifier
     */
    public String workerId() {
        return context.spec().workerId();
    }

    /**
     * Immutable snapshot persisted by the supervisor.
     *
     * @return snapshot of the current worker state
     */
    public WorkerSnapshot snapshot() {
        String taskId = contract != null
                ? contract.taskId()
                : context.spec().metadata().get("taskId") instanceof String value ? value : null;
        return new WorkerSnapshot(
                context.spec().workerId(),
                context.spec().kind(),
                state.get(),
                context.spec().title(),
                context.spec().workspace(),
                taskId,
                lastMessage.get(),
                Instant.now(),
                updatedAt.get());
    }

    @Override
    public void close() {
        context.close();
    }

    private void finish(Map<String, Object> result, Throwable error) {
        WorkerState terminal = error == null ? WorkerState.COMPLETED : WorkerState.FAILED;
        if (state.get() == WorkerState.CANCELLED) {
            terminal = WorkerState.CANCELLED;
        }
        String summary = summaryOf(result, error);
        lastMessage.set(summary);
        transition(terminal);
        Loggers.AGENT.info("worker finished: worker={}, state={}, summaryChars={}", workerId(), terminal,
                summary.length());
        if (sink != null) {
            sink.onResult(new WorkerEventSink.WorkerResult(workerId(), terminal, summary,
                    List.of(), Instant.now(), contract == null ? null : contract.taskId()));
        }
        onTerminal.accept(this);
    }

    private void transition(WorkerState next) {
        state.set(next);
        updatedAt.set(Instant.now());
    }

    private static String summaryOf(Map<String, Object> result, Throwable error) {
        if (error != null) {
            Throwable cause = error instanceof CompletionException && error.getCause() != null
                    ? error.getCause() : error;
            String message = cause.getMessage();
            return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
        }
        if (result == null) {
            return "";
        }
        Object output = result.get("output");
        return output == null ? "" : String.valueOf(output);
    }
}

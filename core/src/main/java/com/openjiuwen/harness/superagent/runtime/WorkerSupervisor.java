/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.harness.superagent.api.DispatchResult;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.TaskView;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.superagent.api.spi.AgentFactoryPort;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener;
import com.openjiuwen.harness.superagent.store.SuperAgentStore;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry;
import com.openjiuwen.harness.superagent.worker.ContractSigner;
import com.openjiuwen.harness.superagent.worker.WorkerEventSink;
import com.openjiuwen.harness.superagent.worker.WriteIntentRegistry;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Owns worker admission, creation, cancellation and state persistence.
 *
 * <p>The master never creates agents; it proposes a dispatch and receives a
 * {@link DispatchResult} describing admission.</p>
 *
 * @since 0.1.17
 */
public final class WorkerSupervisor implements AutoCloseable {

    private final AgentFactoryPort factory;
    private final ContractSigner signer;
    private final WriteIntentRegistry writeIntents;
    private final SuperAgentStore store;
    private final WorkerEventSink sink;
    private final int maxWorkers;
    private final int maxBackgroundTasks;
    private final Duration backgroundTimeout;

    private final Map<String, WorkerRuntime> workers = new ConcurrentHashMap<>();
    private final Deque<QueuedSpec> queued = new ArrayDeque<>();
    private final Map<String, String> fingerprintOwner = new ConcurrentHashMap<>();
    private final Consumer<WorkerRuntime> onStarted;
    private volatile Consumer<WorkerRuntime> onTerminalListener = ignored -> { };
    private volatile AgentStreamListener streamListener;
    private volatile boolean dispatchPaused;
    private volatile boolean closing;
    private volatile UnaryOperator<WorkerSpec> specDecorator = UnaryOperator.identity();

    public WorkerSupervisor(AgentFactoryPort factory, ContractSigner signer,
                            WriteIntentRegistry writeIntents, SuperAgentStore store,
                            WorkerEventSink sink, int maxWorkers) {
        this(factory, signer, writeIntents, store, sink, maxWorkers, null,
                AsyncProcessRegistry.DEFAULT_MAX_CONCURRENT, AsyncProcessRegistry.DEFAULT_TIMEOUT);
    }

    public WorkerSupervisor(AgentFactoryPort factory, ContractSigner signer,
                            WriteIntentRegistry writeIntents, SuperAgentStore store,
                            WorkerEventSink sink, int maxWorkers, Consumer<WorkerRuntime> onStarted) {
        this(factory, signer, writeIntents, store, sink, maxWorkers, onStarted,
                AsyncProcessRegistry.DEFAULT_MAX_CONCURRENT, AsyncProcessRegistry.DEFAULT_TIMEOUT);
    }

    /**
     * Create a supervisor.
     *
     * @param factory agent factory
     * @param signer contract signer
     * @param writeIntents write-intent registry
     * @param store persistent state
     * @param sink worker event sink
     * @param maxWorkers concurrent worker limit
     * @param onStarted callback invoked after a worker is created but before it starts
     * @param maxBackgroundTasks concurrent background commands per worker
     * @param backgroundTimeout default background command timeout
     */
    public WorkerSupervisor(AgentFactoryPort factory, ContractSigner signer,
                            WriteIntentRegistry writeIntents, SuperAgentStore store,
                            WorkerEventSink sink, int maxWorkers, Consumer<WorkerRuntime> onStarted,
                            int maxBackgroundTasks, Duration backgroundTimeout) {
        this.factory = Objects.requireNonNull(factory, "factory must not be null");
        this.signer = Objects.requireNonNull(signer, "signer must not be null");
        this.writeIntents = Objects.requireNonNull(writeIntents, "writeIntents must not be null");
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.sink = Objects.requireNonNull(sink, "sink must not be null");
        this.onStarted = onStarted == null ? ignored -> { } : onStarted;
        if (maxWorkers <= 0) {
            throw new IllegalArgumentException("maxWorkers must be positive");
        }
        if (maxBackgroundTasks <= 0) {
            throw new IllegalArgumentException("maxBackgroundTasks must be positive");
        }
        this.maxWorkers = maxWorkers;
        this.maxBackgroundTasks = maxBackgroundTasks;
        this.backgroundTimeout = Objects.requireNonNull(backgroundTimeout,
                "backgroundTimeout must not be null");
    }

    /**
     * Admit and start a worker.
     *
     * @param title task title
     * @param spec worker description
     * @param contract proposed contract
     * @return admission result; rejections are data, not exceptions
     */
    public DispatchResult dispatch(String title, WorkerSpec spec, ProgressContract contract) {
        if (dispatchPaused) {
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=BUDGET_EXCEEDED",
                    spec.workerId());
            return DispatchResult.rejected(DispatchResult.RejectReason.BUDGET_EXCEEDED,
                    "dispatch is paused by the governor");
        }
        boolean replacing = workers.containsKey(spec.workerId());
        if (!replacing && workers.size() >= maxWorkers) {
            Loggers.AGENT.info("worker dispatch queued: worker={}, active={}, queued={}, title={}",
                    spec.workerId(), workers.size(), queued.size() + 1, title);
            queued.addLast(new QueuedSpec(title, spec, contract));
            fingerprintOwner.putIfAbsent(fingerprint(spec, contract), spec.workerId());
            return DispatchResult.queued(spec.workerId(), String.valueOf(queued.size()), contract);
        }
        String fingerprint = fingerprint(spec, contract);
        String owner = fingerprintOwner.get(fingerprint);
        if (owner != null && !owner.equals(spec.workerId())) {
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=DUPLICATE, owner={}",
                    spec.workerId(), owner);
            return DispatchResult.rejected(DispatchResult.RejectReason.DUPLICATE,
                    "an active worker (" + owner + ") already covers this task fingerprint");
        }
        ProgressContract signed;
        try {
            spec = specDecorator.apply(spec);
            signed = signer.sign(contract);
        } catch (IllegalArgumentException error) {
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=INVALID_SPEC, detail={}",
                    spec.workerId(), error.getMessage());
            return DispatchResult.rejected(DispatchResult.RejectReason.INVALID_SPEC, error.getMessage());
        }
        WriteIntentRegistry.Intent intent = new WriteIntentRegistry.Intent(
                spec.workerId(), contract.taskId(), requestedWritePaths(spec));
        Optional<WriteIntentRegistry.Conflict> conflict = writeIntents.check(intent);
        if (conflict.isPresent()) {
            WriteIntentRegistry.Conflict found = conflict.get();
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=WRITE_CONFLICT, heldBy={}",
                    spec.workerId(), found.existing().workerId());
            return DispatchResult.rejected(DispatchResult.RejectReason.WRITE_CONFLICT,
                    found.path() + " held by " + found.existing().workerId());
        }
        try {
            DeepAgent agent = factory.createWorkerAgent(spec);
            InvocationContext context = InvocationContext.create(spec, agent, maxBackgroundTasks,
                    backgroundTimeout);
            WorkerRuntime runtime = new WorkerRuntime(context, sink, this::onTerminal, signed, streamListener);
            workers.put(spec.workerId(), runtime);
            fingerprintOwner.put(fingerprint, spec.workerId());
            writeIntents.register(intent);
            onStarted.accept(runtime);
            runtime.start();
            store.saveWorker(runtime.snapshot());
            Loggers.AGENT.info("worker accepted: " + spec.workerId() + " (" + title + ")");
            return DispatchResult.accepted(spec.workerId(), signed);
        } catch (RuntimeException error) {
            Loggers.AGENT.warning("worker creation failed: " + spec.workerId(), error);
            return DispatchResult.rejected(DispatchResult.RejectReason.INVALID_SPEC,
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        }
    }

    /**
     * Cancel a worker and release its write intent.
     *
     * @param workerId worker identifier
     * @return {@code true} when a running worker was cancelled
     */
    public boolean cancel(String workerId) {
        WorkerRuntime runtime = workerId == null ? null : workers.get(workerId);
        if (runtime == null) {
            Loggers.AGENT.info("worker cancel ignored: worker={}, reason=not-running", workerId);
            return false;
        }
        boolean cancelled = runtime.cancel();
        Loggers.AGENT.info("worker cancel requested: worker={}, cancelled={}", workerId, cancelled);
        writeIntents.release(workerId);
        store.saveWorker(runtime.snapshot());
        return cancelled;
    }

    /** Snapshots of all live workers. */
    public List<WorkerSnapshot> workers() {
        List<WorkerSnapshot> snapshots = new ArrayList<>(workers.size());
        for (WorkerRuntime runtime : workers.values()) {
            snapshots.add(runtime.snapshot());
        }
        return snapshots;
    }

    public Optional<WorkerRuntime> worker(String workerId) {
        return workerId == null ? Optional.empty() : Optional.ofNullable(workers.get(workerId));
    }

    /** Live worker runtimes; running workers continue when dispatch is paused. */
    public List<WorkerRuntime> runtimes() {
        return new ArrayList<>(workers.values());
    }

    /** Contract signed at admission, when the worker still exists. */
    public Optional<ProgressContract> contract(String workerId) {
        return worker(workerId).map(WorkerRuntime::contract);
    }

    /** Pause new dispatches; running workers are not affected. */
    public void pauseDispatch() {
        dispatchPaused = true;
        Loggers.AGENT.info("worker dispatch paused");
    }

    /** Resume dispatches. */
    public void resumeDispatch() {
        dispatchPaused = false;
        Loggers.AGENT.info("worker dispatch resumed: active={}, queued={}", workers.size(), queued.size());
    }

    /** Whether new dispatches are paused. */
    public boolean isDispatchPaused() {
        return dispatchPaused;
    }

    /**
     * Decorate every worker spec before admission.
     *
     * <p>Used by the composition root to inject dispatch-time memory recall into
     * the task brief. The decorator must be side-effect free apart from reads.</p>
     *
     * @param decorator decorator, or {@code null} to restore identity
     */
    public void setSpecDecorator(UnaryOperator<WorkerSpec> decorator) {
        this.specDecorator = decorator == null ? UnaryOperator.identity() : decorator;
    }

    /**
     * Register a callback invoked after a terminal worker is persisted.
     *
     * @param listener listener, or {@code null} to clear
     */
    public void setOnTerminal(Consumer<WorkerRuntime> listener) {
        this.onTerminalListener = listener == null ? ignored -> { } : listener;
    }

    /**
     * Register the incremental chunk listener passed to every worker dispatched afterwards.
     *
     * @param listener listener, or {@code null} to disable stream forwarding
     */
    public void setStreamListener(AgentStreamListener listener) {
        this.streamListener = listener;
    }

    public int activeCount() {
        return workers.size();
    }

    @Override
    public void close() {
        Loggers.AGENT.info("worker supervisor closing: active={}, queued={}", workers.size(), queued.size());
        closing = true;
        queued.clear();
        for (WorkerRuntime runtime : workers.values()) {
            runtime.cancel();
            runtime.close();
        }
        workers.clear();
        writeIntents.active().forEach(intent -> writeIntents.release(intent.workerId()));
    }

    private void onTerminal(WorkerRuntime runtime) {
        // A restart may already have replaced this runtime; only the current one
        // may release the slot and the write intent.
        if (!workers.remove(runtime.workerId(), runtime)) {
            return;
        }
        writeIntents.release(runtime.workerId());
        fingerprintOwner.values().removeIf(value -> value.equals(runtime.workerId()));
        WorkerSnapshot snapshot = runtime.snapshot();
        Loggers.AGENT.info("worker terminal: worker={}, state={}, task={}",
                snapshot.workerId(), snapshot.state(), snapshot.taskId());
        store.saveWorker(snapshot);
        saveTaskView(snapshot);
        if (!closing) {
            onTerminalListener.accept(runtime);
            startNextQueued();
        }
    }

    private void saveTaskView(WorkerSnapshot snapshot) {
        if (snapshot.taskId() == null || snapshot.taskId().isBlank()) {
            return;
        }
        store.saveTask(new TaskView(
                snapshot.taskId(), snapshot.title(), snapshot.state(),
                List.of(snapshot.workerId()), List.of(), snapshot.updatedAt()));
    }

    private void startNextQueued() {
        QueuedSpec next = queued.pollFirst();
        if (next != null) {
            Loggers.AGENT.info("worker dequeued: worker={}, remaining={}", next.spec().workerId(), queued.size());
            dispatch(next.title(), next.spec(), next.contract());
        }
    }

    private record QueuedSpec(String title, WorkerSpec spec, ProgressContract contract) {
    }

    /**
     * Write paths declared by a worker, used for admission conflict checks.
     *
     * @param spec worker description
     * @return declared paths, or an empty list when the worker declares none
     */
    static List<String> requestedWritePaths(WorkerSpec spec) {
        Object raw = spec.metadata().get(WorkerSpec.WRITE_PATHS_METADATA_KEY);
        if (!(raw instanceof Iterable<?> values)) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        for (Object value : values) {
            if (value instanceof String path && !path.isBlank()) {
                paths.add(path.strip());
            }
        }
        return paths;
    }

    /**
     * Task fingerprint used to reject duplicate workers.
     *
     * <p>Heuristic, not an identity: it combines workspace, normalized intent and
     * the declared write scope. A false duplicate is surfaced to the master as
     * {@code DUPLICATE}, which can then decide to steer instead of creating.</p>
     */
    private static String fingerprint(WorkerSpec spec, ProgressContract contract) {
        String intent = spec.initialTask().strip().replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
        String material = spec.workspace().toAbsolutePath().normalize() + "\u0000" + intent + "\u0000"
                + String.join(",", contract.allowedScope().allowedPaths());
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(24);
            for (int i = 0; i < 12; i++) {
                out.append(String.format(Locale.ROOT, "%02x", hash[i]));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required", error);
        }
    }
}

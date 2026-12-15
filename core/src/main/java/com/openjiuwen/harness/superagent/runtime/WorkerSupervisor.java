/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.core.common.utils.IsolatedActions;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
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
    private final Queue<QueuedSpec> queued = new ConcurrentLinkedQueue<>();
    private final Map<String, String> fingerprintOwner = new ConcurrentHashMap<>();

    /** Workers admitted but not yet terminal; authoritative for the capacity decision. */
    private final AtomicInteger activeSlots = new AtomicInteger();

    /** Guards the atomic admit-or-enqueue decision; host SPI calls stay outside of it. */
    private final Object admissionLock = new Object();
    private final Consumer<WorkerRuntime> onStarted;
    private volatile Consumer<WorkerRuntime> onTerminalListener = ignored -> { };
    private volatile AgentStreamListener streamListener;
    private volatile boolean isDispatchPaused;
    private volatile boolean isClosing;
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
        if (isDispatchPaused) {
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=BUDGET_EXCEEDED",
                    spec.workerId());
            return DispatchResult.rejected(DispatchResult.RejectReason.BUDGET_EXCEEDED,
                    "dispatch is paused by the governor");
        }
        String fingerprint = fingerprint(spec, contract);
        Admission admission = admit(title, spec, contract, fingerprint);
        if (admission.decision().isPresent()) {
            return admission.decision().get();
        }
        String owner = fingerprintOwner.get(fingerprint);
        if (owner != null && !owner.equals(spec.workerId())) {
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=DUPLICATE, owner={}",
                    spec.workerId(), owner);
            return DispatchResult.rejected(DispatchResult.RejectReason.DUPLICATE,
                    "an active worker (" + owner + ") already covers this task fingerprint");
        }
        WorkerSpec effectiveSpec;
        ProgressContract signed;
        try {
            effectiveSpec = specDecorator.apply(spec);
            signed = signer.sign(contract);
        } catch (IllegalArgumentException error) {
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=INVALID_SPEC, detail={}",
                    spec.workerId(), error.getMessage());
            return DispatchResult.rejected(DispatchResult.RejectReason.INVALID_SPEC, error.getMessage());
        }
        WriteIntentRegistry.Intent intent = new WriteIntentRegistry.Intent(
                effectiveSpec.workerId(), contract.taskId(), requestedWritePaths(effectiveSpec));
        Optional<WriteIntentRegistry.Conflict> conflict = writeIntents.check(intent);
        if (conflict.isPresent()) {
            WriteIntentRegistry.Conflict found = conflict.get();
            Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=WRITE_CONFLICT, heldBy={}",
                    effectiveSpec.workerId(), found.existing().workerId());
            return DispatchResult.rejected(DispatchResult.RejectReason.WRITE_CONFLICT,
                    found.path() + " held by " + found.existing().workerId());
        }
        return createAndStart(new Creation(title, effectiveSpec, signed, fingerprint, intent,
                admission.isSlotReserved()));
    }

    /**
     * Outcome of the atomic admit-or-enqueue decision.
     *
     * @param decision terminal admission result, or empty when the caller may create the worker
     * @param isSlotReserved whether a capacity slot was reserved and must be released on failure
     */
    private record Admission(Optional<DispatchResult> decision, boolean isSlotReserved) {
    }

    /**
     * Atomically decide whether the worker may start now or has to wait in the queue.
     *
     * <p>The decision and the slot reservation happen under one lock; the slow host SPI
     * calls of the creation itself stay outside of it.</p>
     *
     * @param title task title
     * @param spec worker description
     * @param contract proposed contract
     * @param fingerprint task fingerprint of the requested worker
     * @return the admission decision; an empty decision means the caller may create the worker
     */
    private Admission admit(String title, WorkerSpec spec, ProgressContract contract, String fingerprint) {
        synchronized (admissionLock) {
            if (isClosing) {
                Loggers.AGENT.info("worker dispatch rejected: worker={}, reason=WORKER_LIMIT, detail=closing",
                        spec.workerId());
                return new Admission(Optional.of(DispatchResult.rejected(
                        DispatchResult.RejectReason.WORKER_LIMIT, "supervisor is closing")), false);
            }
            if (!workers.containsKey(spec.workerId()) && activeSlots.get() >= maxWorkers) {
                queued.add(new QueuedSpec(title, spec, contract));
                fingerprintOwner.putIfAbsent(fingerprint, spec.workerId());
                Loggers.AGENT.info("worker dispatch queued: worker={}, active={}, queued={}, title={}",
                        spec.workerId(), workers.size(), queued.size(), title);
                return new Admission(Optional.of(DispatchResult.queued(
                        spec.workerId(), String.valueOf(queued.size()), contract)), false);
            }
            boolean isSlotReserved = !workers.containsKey(spec.workerId());
            if (isSlotReserved) {
                // A restart of the same worker id reuses the slot of the worker it replaces.
                activeSlots.incrementAndGet();
            }
            return new Admission(Optional.empty(), isSlotReserved);
        }
    }

    /**
     * Create, register and start the admitted worker, then persist its snapshot.
     *
     * <p>Creation failures are reported as data rejections, not exceptions.</p>
     *
     * @param title task title
     * @param spec decorated worker description
     * @param signed contract signed at admission
     * @param fingerprint task fingerprint of the admitted worker
     * @param creation admitted worker material, including the reserved-slot marker
     * @return admission result; rejections are data, not exceptions
     */
    private DispatchResult createAndStart(Creation creation) {
        IsolatedActions.IsolatedOutcome<DispatchResult> outcome = IsolatedActions.callIsolated(() -> {
            DeepAgent agent = factory.createWorkerAgent(creation.spec());
            InvocationContext context = InvocationContext.create(creation.spec(), agent, maxBackgroundTasks,
                    backgroundTimeout);
            WorkerRuntime runtime = new WorkerRuntime(context, sink, this::onTerminal, creation.signed(),
                    streamListener);
            workers.put(creation.spec().workerId(), runtime);
            fingerprintOwner.put(creation.fingerprint(), creation.spec().workerId());
            writeIntents.register(creation.intent());
            onStarted.accept(runtime);
            runtime.start();
            store.saveWorker(runtime.snapshot());
            Loggers.AGENT.info("worker accepted: " + creation.spec().workerId()
                    + " (" + creation.title() + ")");
            return DispatchResult.accepted(creation.spec().workerId(), creation.signed());
        });
        if (outcome.hasFailure()) {
            if (creation.isSlotReserved()) {
                activeSlots.decrementAndGet();
            }
            Throwable error = outcome.failure();
            if (error instanceof Error fatal) {
                throw fatal;
            }
            Loggers.AGENT.warning("worker creation failed: " + creation.spec().workerId(), error);
            return DispatchResult.rejected(DispatchResult.RejectReason.INVALID_SPEC,
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        }
        return outcome.value();
    }

    /**
     * Material prepared for creation after admission.
     *
     * @param title task title
     * @param spec decorated worker description
     * @param signed contract signed at admission
     * @param fingerprint task fingerprint of the admitted worker
     * @param intent write intent to register for the worker
     * @param isSlotReserved whether this creation reserved a capacity slot that must be
     *        released when the creation fails
     */
    private record Creation(String title, WorkerSpec spec, ProgressContract signed, String fingerprint,
            WriteIntentRegistry.Intent intent, boolean isSlotReserved) {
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
        boolean isCancelled = runtime.cancel();
        Loggers.AGENT.info("worker cancel requested: worker={}, cancelled={}", workerId, isCancelled);
        writeIntents.release(workerId);
        store.saveWorker(runtime.snapshot());
        return isCancelled;
    }

    /**
     * Snapshots of all live workers.
     *
     * @return snapshot per live worker
     */
    public List<WorkerSnapshot> workers() {
        List<WorkerSnapshot> snapshots = new ArrayList<>(workers.size());
        for (WorkerRuntime runtime : workers.values()) {
            snapshots.add(runtime.snapshot());
        }
        return snapshots;
    }

    /**
     * Look up one live worker runtime.
     *
     * @param workerId worker identifier
     * @return the live worker, or empty when the id is {@code null} or unknown
     */
    public Optional<WorkerRuntime> worker(String workerId) {
        return workerId == null ? Optional.empty() : Optional.ofNullable(workers.get(workerId));
    }

    /**
     * Live worker runtimes; running workers continue when dispatch is paused.
     *
     * @return snapshot of the live worker runtimes
     */
    public List<WorkerRuntime> runtimes() {
        return new ArrayList<>(workers.values());
    }

    /**
     * Contract signed at admission, when the worker still exists.
     *
     * @param workerId worker identifier
     * @return the admission contract, or empty when the worker is gone
     */
    public Optional<ProgressContract> contract(String workerId) {
        return worker(workerId).map(WorkerRuntime::contract);
    }

    /**
     * Pause new dispatches; running workers are not affected.
     */
    public void pauseDispatch() {
        isDispatchPaused = true;
        Loggers.AGENT.info("worker dispatch paused");
    }

    /**
     * Resume dispatches.
     */
    public void resumeDispatch() {
        isDispatchPaused = false;
        Loggers.AGENT.info("worker dispatch resumed: active={}, queued={}", workers.size(), queued.size());
    }

    /**
     * Whether new dispatches are paused.
     *
     * @return {@code true} while {@link #pauseDispatch()} is in effect
     */
    public boolean isDispatchPaused() {
        return isDispatchPaused;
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

    /**
     * Number of live workers.
     *
     * @return count of currently registered workers
     */
    public int activeCount() {
        return workers.size();
    }

    @Override
    public void close() {
        Loggers.AGENT.info("worker supervisor closing: active={}, queued={}", workers.size(), queued.size());
        isClosing = true;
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
        activeSlots.decrementAndGet();
        // This callback runs inside a CompletableFuture handler: a thrown failure would be
        // swallowed silently, so the remaining handling is contained and logged instead.
        Optional<Throwable> failure = IsolatedActions.runIsolated(() -> handleTerminal(runtime));
        if (failure.isPresent()) {
            Loggers.AGENT.error("worker terminal handling failed: worker={}", runtime.workerId(),
                    failure.get());
        }
    }

    private void handleTerminal(WorkerRuntime runtime) {
        writeIntents.release(runtime.workerId());
        fingerprintOwner.values().removeIf(value -> value.equals(runtime.workerId()));
        WorkerSnapshot snapshot = runtime.snapshot();
        Loggers.AGENT.info("worker terminal: worker={}, state={}, task={}",
                snapshot.workerId(), snapshot.state(), snapshot.taskId());
        store.saveWorker(snapshot);
        saveTaskView(snapshot);
        if (!isClosing) {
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
        QueuedSpec next = queued.poll();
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
     *
     * @param spec worker description
     * @param contract proposed contract
     * @return hexadecimal fingerprint of the task material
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

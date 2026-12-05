/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.harness.superagent.api.AgentInput;
import com.openjiuwen.harness.superagent.api.SuperAgentConfig;
import com.openjiuwen.harness.superagent.api.SuperAgentEvent;
import com.openjiuwen.harness.superagent.api.SuperAgentState;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.api.spi.AgentFactoryPort;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener;
import com.openjiuwen.harness.superagent.api.spi.ContextCompactionPort;
import com.openjiuwen.harness.superagent.api.spi.CuratedMemoryPort;
import com.openjiuwen.harness.superagent.api.spi.TriggerSource;
import com.openjiuwen.harness.superagent.api.spi.UserDeliveryPort;
import com.openjiuwen.harness.superagent.master.MasterExecutionGuard;
import com.openjiuwen.harness.superagent.master.MasterTools;
import com.openjiuwen.harness.superagent.delivery.ChannelResponsePolicy;
import com.openjiuwen.harness.superagent.delivery.DeliveryDispatcher;
import com.openjiuwen.harness.superagent.sentinel.Intervention;
import com.openjiuwen.harness.superagent.sentinel.SentinelConfig;
import com.openjiuwen.harness.superagent.sentinel.SentinelJudge;
import com.openjiuwen.harness.superagent.sentinel.SentinelRuntime;
import com.openjiuwen.harness.superagent.sentinel.WorkerObservation;
import com.openjiuwen.harness.superagent.store.SuperAgentStore;
import com.openjiuwen.harness.superagent.store.FileSuperAgentStore;
import com.openjiuwen.harness.superagent.store.StateRecovery;
import com.openjiuwen.harness.superagent.thread.EventFanout;
import com.openjiuwen.harness.superagent.thread.ThreadRegistry;
import com.openjiuwen.harness.superagent.tools.AsyncExecTool;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry;
import com.openjiuwen.harness.superagent.tools.TaskStatusTool;
import com.openjiuwen.harness.superagent.tools.TaskStopTool;
import com.openjiuwen.harness.superagent.tools.WorkerReportTool;
import com.openjiuwen.harness.superagent.trigger.DedupStore;
import com.openjiuwen.harness.superagent.trigger.ProgrammaticFilter;
import com.openjiuwen.harness.superagent.trigger.RateLimiter;
import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TriggerIngress;
import com.openjiuwen.harness.superagent.trigger.TriggerQueue;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;
import com.openjiuwen.harness.superagent.worker.ContractSigner;
import com.openjiuwen.harness.superagent.worker.WorkerReportChannel;
import com.openjiuwen.harness.superagent.worker.WorkerTelemetry;
import com.openjiuwen.harness.superagent.worker.WriteIntentRegistry;
import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.foundation.tool.Tool;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Composition root for the super agent domains.
 *
 * <p>Wires one master, the worker supervisor, the trigger inbox, delivery,
 * the curated memory and the sentinel into a single startable service. The host binds
 * only the ports it can really provide; missing ports are not faked.</p>
 *
 * <p>Start order is top-down and shutdown is its reverse, so ports are always
 * closed after their consumers.</p>
 *
 * @since 0.1.17
 */
public final class SuperAgentService implements AutoCloseable {

    private static final String MASTER_ID = "master";
    private static final String MASTER_SESSION_KEY = "autonomy:master";
    private static final String MASTER_THREAD = "autonomy-master";
    private static final String MASTER_TOOL_THREAD = "autonomy-master-tools";
    private static final int MASTER_TOOL_THREADS = 2;

    private final SuperAgentConfig config;
    private final AgentFactoryPort factory;
    private final SuperAgentRuntimeImpl runtime;
    private final SuperAgentStore store;
    private final TriggerQueue queue;
    private final ThreadRegistry threads = new ThreadRegistry();
    private final EventFanout fanout = new EventFanout(threads);
    private final WorkerReportChannel reports;
    private final WorkerSupervisor supervisor;
    private final DeliveryDispatcher delivery;
    private final ProgrammaticFilter filter;
    private final TriggerIngress ingress;
    private final SentinelRuntime sentinel;
    private final CuratedMemoryPort curatedMemory;
    private final ContextCompactionPort contextCompaction;
    private final String channelId;
    private final String targetId;
    private final String sessionKey;
    private final List<TriggerSource> sources;
    private final ExecutorService masterExecutor;
    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    /** Numbers user turns in submission order; an interrupt drops every turn up to its current number. */
    private final AtomicLong userTurnSequence = new AtomicLong();
    /** Highest user turn an interrupt covered; turns above it were submitted after that interrupt. */
    private volatile long interruptedThrough;
    /** Runs the Master's read-only tool calls off the master thread; {@code null} until the Master gets tools. */
    private volatile ExecutorService masterToolExecutor;
    /** Budget of the Master's read-only tools; {@code null} for a control-only Master. */
    private volatile MasterExecutionGuard executionGuard;
    private final Clock clock;
    private final InterjectionClassifier interjectionClassifier;
    private final BooleanSupplier stateStoreProbe;
    private final AgentStreamListener streamListener;
    private final Path workspaceRoot;

    private volatile MasterSession master;
    private volatile boolean stopping;

    private SuperAgentService(Builder builder) {
        this.config = Objects.requireNonNull(builder.config, "config must not be null");
        this.factory = Objects.requireNonNull(builder.factory, "factory must not be null");
        this.clock = builder.clock == null ? Clock.systemUTC() : builder.clock;
        this.streamListener = builder.streamListener;
        this.workspaceRoot = builder.workspaceRoot;
        this.runtime = new SuperAgentRuntimeImpl(config);
        this.store = resolveStore(builder);
        this.queue = new TriggerQueue();
        this.reports = new WorkerReportChannel(queue, Duration.ofSeconds(5), clock, null,
                this::scheduleDrain);
        this.supervisor = new WorkerSupervisor(factory, new ContractSigner(),
                new WriteIntentRegistry(), store, reports, config.maxWorkers(),
                this::onWorkerStarted, config.maxBackgroundTasks(), config.backgroundTimeout());
        this.supervisor.setStreamListener(this.streamListener);
        this.delivery = builder.deliveryPort == null
                ? null
                : new DeliveryDispatcher(builder.deliveryPort, new ChannelResponsePolicy(),
                        builder.deliveryTextSanitizer);
        this.channelId = valueOrDefault(builder.channelId, "default");
        this.targetId = valueOrDefault(builder.targetId, "default");
        this.sessionKey = valueOrDefault(builder.sessionKey, MASTER_SESSION_KEY);
        this.curatedMemory = builder.curatedMemory;
        this.contextCompaction = builder.contextCompaction;
        this.sources = builder.sources == null ? List.of() : List.copyOf(builder.sources);
        this.masterExecutor = OpenJiuwenExecutors.newSingleThreadExecutor(MASTER_THREAD, true);
        this.interjectionClassifier = new InterjectionClassifier(builder.interjectionModel);
        this.stateStoreProbe = builder.stateStoreProbe;
        ProgrammaticFilter.Policy policy = builder.filterPolicy == null
                ? ProgrammaticFilter.Policy.defaults() : builder.filterPolicy;
        this.filter = new ProgrammaticFilter(policy, new DedupStore(Duration.ofMinutes(10), 4096, clock),
                new RateLimiter(clock), threads::isSubscribed);
        this.ingress = new TriggerIngress(filter, this::routeToMaster, fanout::fanout);
        SentinelConfig sentinelConfig = builder.sentinelConfig == null
                ? SentinelConfig.defaults() : builder.sentinelConfig;
        this.sentinel = new SentinelRuntime(sentinelConfig, this::observations, this::contract,
                this::applyIntervention, ignored -> Optional.empty(), builder.sentinelJudge, clock);
        if (curatedMemory != null) {
            supervisor.setSpecDecorator(this::injectMemory);
        }
        supervisor.setOnTerminal(worker -> publishWorkerState(worker, worker.state()));
        runtime.addEventListener(builder.lifecycleListener);
    }

    private void publishWorkerState(WorkerRuntime worker, WorkerState state) {
        runtime.publish(new SuperAgentEvent.WorkerStateChanged(clock.instant(), worker.workerId(),
                worker.contract() == null ? null : worker.contract().taskId(),
                worker.context().spec().title(), state, worker.context().sessionId()));
    }

    /**
     * Start the service. Idempotent for the underlying runtime.
     */
    public void start() {
        Loggers.AGENT.info("autonomy service starting: maxWorkers={}, maxBackgroundTasks={}, "
                        + "stateStore={}, triggerSources={}, memory={}",
                config.maxWorkers(), config.maxBackgroundTasks(), config.stateStoreType(),
                sources.size(), curatedMemory != null);
        stopping = false;
        runtime.start();
        try {
            probeStateStore();
            StateRecovery.Report recovery = new StateRecovery(clock).recover(store);
            for (var snapshot : recovery.recovered()) {
                reports.backgroundResult(snapshot.workerId(), snapshot.taskId(),
                        "Task was interrupted by a restart; state was recovered and marked STALLED. "
                                + "Ask the user whether to retry.");
            }
            List<Tool> executionTools = config.isMasterExecutionEnabled()
                    ? executionToolsOf(factory) : List.of();
            // The host builds the system prompt from the same list, so the prompt never names a
            // tool the Master does not have.
            var masterAgent = factory.createMasterAgent(MASTER_ID, executionTools);
            executionGuard = createExecutionGuard(executionTools);
            master = new MasterSession(MASTER_ID, masterAgent, sessionKey, supervisor, delivery, channelId,
                    targetId, streamListener, workspaceRoot, executionGuard);
            for (var tool : MasterTools.create(master)) {
                masterAgent.registerHarnessTool(tool);
            }
            if (executionGuard != null) {
                // The whole set is refused when one name is off the whitelist, before any is registered.
                for (Tool tool : executionGuard.guardAll(executionTools)) {
                    masterAgent.registerHarnessTool(tool);
                }
            }
            if (curatedMemory != null) {
                curatedMemory.masterMemoryTool().ifPresent(masterAgent::registerHarnessTool);
            }
            if (contextCompaction != null) {
                masterAgent.addRail(contextCompaction.turnRail());
            }
            sentinel.start();
            for (TriggerSource source : sources) {
                source.start(this::ingest);
            }
            Loggers.AGENT.info("autonomy service started: session={}, triggerSources={}",
                    sessionKey, sources.size());
        } catch (RuntimeException error) {
            close();
            throw error;
        }
    }

    /** Stop the service and release every port in reverse order. */
    public void stop() {
        Loggers.AGENT.info("autonomy service stopping: activeWorkers={}", supervisor.activeCount());
        stopping = true;
        for (int index = sources.size() - 1; index >= 0; index--) {
            try {
                sources.get(index).stop();
            } catch (RuntimeException error) {
                Loggers.AGENT.warning("trigger source stop failed", error);
            }
        }
        sentinel.stop();
        masterExecutor.shutdownNow();
        MasterSession current = master;
        if (current != null) {
            current.close();
            master = null;
        }
        // Created before the master session, so it is closed after it. An abandoned tool call
        // still holding a thread is interrupted here rather than outliving the service.
        ExecutorService toolExecutor = masterToolExecutor;
        if (toolExecutor != null) {
            OpenJiuwenExecutors.shutdownNow(toolExecutor);
            masterToolExecutor = null;
            executionGuard = null;
        }
        supervisor.close();
        runtime.stop();
        Loggers.AGENT.info("autonomy service stopped");
    }

    @Override
    public void close() {
        stop();
    }

    /** Current lifecycle state. */
    public SuperAgentState state() {
        return runtime.state();
    }

    /**
     * Accept one environment trigger.
     *
     * @param trigger trigger
     * @return fast-path decision
     */
    public ProgrammaticFilter.FilterResult ingest(Trigger trigger) {
        return ingress.accept(trigger);
    }

    /**
     * Submit a user request to the master.
     *
     * @param userId user identifier
     * @param text request text
     * @param workspace absolute workspace root
     * @return future completing with the master output
     */
    public CompletableFuture<String> submitUserRequest(String userId, String text, Path workspace) {
        return submitUserRequest(null, userId, channelId, text, TrustLevel.TRUSTED_OWNER, workspace);
    }

    /**
     * Submit a user request with tenant and trust information.
     *
     * @param tenantId tenant identifier, or {@code null} for the default tenant
     * @param userId user identifier
     * @param channelId channel the request arrived on
     * @param text request text
     * @param trust trust level derived from the channel and identity
     * @param workspace absolute workspace root
     * @return future completing with the master output, or failing with a
     *         {@link TurnInterruptedException} when the user interrupts the turn
     */
    public CompletableFuture<String> submitUserRequest(String tenantId, String userId, String channelId,
                                                      String text, TrustLevel trust, Path workspace) {
        Loggers.AGENT.info("autonomy user request accepted: user={}, tenant={}, channel={}, trust={}, chars={}",
                userId, tenantId, channelId, trust, text == null ? 0 : text);
        long sequence = userTurnSequence.incrementAndGet();
        return CompletableFuture.supplyAsync(() -> {
            if (sequence <= interruptedThrough) {
                // Submitted before the user interrupted, so it must not run after the stop.
                throw new TurnInterruptedException("master turn was interrupted before it started");
            }
            MasterSession current = requireMaster();
            AgentInput.UserRequest request = new AgentInput.UserRequest(
                    "user-" + Instant.now().toEpochMilli(), tenantId, userId, channelId, text,
                    List.of(Trigger.ContentPart.text(text)), workspace, trust, Map.of());
            return turn(current, request, text);
        }, masterExecutor);
    }

    /**
     * Interrupt the Master on behalf of the user.
     *
     * <p>The running turn is aborted, and every user turn that was submitted but
     * has not started is dropped. A turn submitted after this call runs normally.</p>
     */
    public void interruptMaster() {
        interruptedThrough = userTurnSequence.get();
        MasterSession current = master;
        if (current != null) {
            current.interrupt();
        }
        Loggers.AGENT.info("autonomy master interrupted: through turn={}", interruptedThrough);
    }

    private static List<Tool> executionToolsOf(AgentFactoryPort factory) {
        List<Tool> tools = factory.createMasterExecutionTools();
        return tools == null ? List.of() : List.copyOf(tools);
    }

    private MasterExecutionGuard createExecutionGuard(List<Tool> executionTools) {
        if (executionTools.isEmpty()) {
            return null;
        }
        // The master thread waits for one call at a time, so nothing ever queues on this pool. The
        // second thread only keeps one abandoned call from blocking the calls of a later turn.
        masterToolExecutor = OpenJiuwenExecutors.newFixedThreadPool(MASTER_TOOL_THREAD, MASTER_TOOL_THREADS, true);
        return new MasterExecutionGuard(config, masterToolExecutor);
    }

    /** Supervisor, for hosts that expose worker tools or task views. */
    public WorkerSupervisor supervisor() {
        return supervisor;
    }

    /** Persistent state, for task-board projections. */
    public SuperAgentStore store() {
        return store;
    }

    /** Thread subscriptions, for hosts that bind workers to issue/PR threads. */
    public ThreadRegistry threads() {
        return threads;
    }

    /** Sentinel, for hosts that expose intervention history. */
    public SentinelRuntime sentinel() {
        return sentinel;
    }

    /** Resume dispatches after a governor pause. */
    public void resumeDispatch() {
        supervisor.resumeDispatch();
    }

    /** Run one sentinel inspection synchronously. */
    public void tickSentinel() {
        sentinel.tick();
    }

    private void onWorkerStarted(WorkerRuntime worker) {
        Loggers.AGENT.info("autonomy worker started: worker={}, kind={}", worker.workerId(),
                worker.context().spec().kind());
        publishWorkerState(worker, WorkerState.RUNNING);
        fanout.bind(worker.workerId(), trigger -> interject(worker, trigger));
        registerWorkerTools(worker);
    }

    private SuperAgentStore resolveStore(Builder builder) {
        if (builder.store != null) {
            return builder.store;
        }
        if (config.stateStoreType() == SuperAgentConfig.StateStoreType.REDIS) {
            if (!builder.allowFileFallback) {
                throw new IllegalArgumentException("state.store=redis requires a host-provided SuperAgentStore "
                        + "(for example KvSuperAgentStore over a Redis BaseKVStore); pass store(...) or set "
                        + "state.store=file");
            }
            Loggers.AGENT.warning("state.store=redis requested without a store; falling back to file state. "
                    + "This is an explicit degradation, not a silent one.");
        }
        return new FileSuperAgentStore(config.dataDir().resolve("autonomy"));
    }

    private void probeStateStore() {
        if (stateStoreProbe == null) {
            return;
        }
        boolean healthy;
        try {
            healthy = stateStoreProbe.getAsBoolean();
        } catch (RuntimeException error) {
            throw new IllegalStateException("state store health probe failed; check Redis connectivity, "
                    + "credentials and the Jedis dependency on the classpath", error);
        }
        if (!healthy) {
            throw new IllegalStateException("state store health probe failed; refusing to start with a "
                    + "backend that cannot persist state. Check Redis connectivity and credentials, or "
                    + "explicitly fall back to state.store=file");
        }
    }

    private void registerWorkerTools(WorkerRuntime worker) {
        var agent = worker.context().agent();
        AsyncProcessRegistry registry = worker.context().asyncProcesses();
        registry.setCompletionListener(outcome -> onBackgroundResult(worker, outcome));
        agent.registerHarnessTool(new AsyncExecTool(registry));
        agent.registerHarnessTool(new TaskStatusTool(registry));
        agent.registerHarnessTool(new TaskStopTool(registry));
        agent.registerHarnessTool(new WorkerReportTool(worker.workerId(),
                worker.contract() == null ? null : worker.contract().taskId(), reports::onResult));
        if (contextCompaction != null) {
            agent.addRail(contextCompaction.newSessionRail());
        }
    }

    /**
     * Deliver a background command result to the worker, or to the Master when the
     * worker has already stopped.
     *
     * <p>The running case uses {@code steer}, so the result lands at the next loop
     * boundary and the tool-call/ToolMessage pairing invariant is preserved.</p>
     */
    private void onBackgroundResult(WorkerRuntime worker, AsyncProcessRegistry.AsyncOutcome outcome) {
        String summary = renderBackgroundResult(outcome);
        Loggers.AGENT.info("autonomy background result: worker={}, handle={}, status={}",
                worker.workerId(), outcome.handleId(), outcome.status());
        runtime.publish(new SuperAgentEvent.BackgroundResult(clock.instant(), worker.workerId(),
                outcome.handleId(), outcome.status().name()));
        if (worker.isRunning() && worker.interject(summary)) {
            return;
        }
        reports.backgroundResult(worker.workerId(), summary);
    }

    private static String renderBackgroundResult(AsyncProcessRegistry.AsyncOutcome outcome) {
        StringBuilder text = new StringBuilder("[BACKGROUND RESULT ").append(outcome.handleId()).append("] ")
                .append("status=").append(outcome.status().name().toLowerCase(java.util.Locale.ROOT))
                .append(" exit=").append(outcome.exitCode())
                .append(" duration_ms=").append(outcome.durationMillis());
        if (outcome.message() != null && !outcome.message().isBlank()) {
            text.append(System.lineSeparator()).append("message: ").append(outcome.message());
        }
        if (outcome.output() != null && !outcome.output().isBlank()) {
            text.append(System.lineSeparator()).append(outcome.output());
        }
        return text.toString();
    }

    private void routeToMaster(Trigger trigger) {
        if (stopping) {
            return;
        }
        Loggers.AGENT.info("autonomy trigger routed to master queue: id={}, pending={}",
                trigger.triggerId(), queue.size());
        queue.offer(TriggerQueue.Lane.USER_DIRECT, trigger);
        scheduleDrain();
    }

    private void interject(WorkerRuntime worker, Trigger trigger) {
        if (stopping) {
            return;
        }
        String text = firstText(trigger);
        if (text.isBlank()) {
            return;
        }
        InterjectionClassifier.Interjection interjection = interjectionClassifier.classify(text);
        Loggers.AGENT.info("autonomy interjection: worker={}, type={}, trigger={}",
                worker.workerId(), interjection.type(), trigger.triggerId());
        switch (interjection.type()) {
            case CANCEL -> supervisor.cancel(worker.workerId());
            case BTW -> Loggers.AGENT.info("interjection recorded without steering worker {}",
                    worker.workerId());
            case CORRECTION, AUGMENT, URGENT_QUESTION -> {
                if (!worker.interject(text)) {
                    Loggers.AGENT.info("worker {} did not accept interjection", worker.workerId());
                }
            }
            default -> throw new IllegalStateException("unexpected interjection " + interjection.type());
        }
    }

    private void scheduleDrain() {
        if (stopping) {
            return;
        }
        if (drainScheduled.compareAndSet(false, true)) {
            try {
                masterExecutor.execute(this::drainOnce);
            } catch (java.util.concurrent.RejectedExecutionException error) {
                drainScheduled.set(false);
            }
        }
    }

    private void drainOnce() {
        try {
            while (!stopping && !queue.isEmpty()) {
                List<Trigger> batch = queue.drain();
                if (batch.isEmpty()) {
                    return;
                }
                Loggers.AGENT.info("autonomy master turn start: triggerBatch={}, pending={}",
                        batch.size(), queue.size());
                turn(requireMaster(), new AgentInput.TriggerBatch(batch, clock.instant()),
                        batchText(batch));
            }
        } catch (RuntimeException error) {
            Loggers.AGENT.error("master turn failed", error);
        } finally {
            drainScheduled.set(false);
            if (!stopping && !queue.isEmpty()) {
                scheduleDrain();
            }
        }
    }

    private MasterSession requireMaster() {
        MasterSession current = master;
        if (current == null) {
            throw new IllegalStateException("autonomy service is not started");
        }
        return current;
    }

    private String turn(MasterSession current, AgentInput input, String userText) {
        if (curatedMemory != null) {
            curatedMemory.beginTurn();
        }
        // The master answers the user directly, so it must see what the workers see: the
        // curated memory, placed in front of the user's words as background data. Reports
        // and trigger batches carry no user text, so it is not attached to them.
        String output = current.turn(withMasterMemory(input, userText));
        Loggers.AGENT.info("autonomy master turn completed: chars={}", output == null ? 0 : output);
        return output;
    }

    /** Metadata key under which the memory block travels to the master's rendered input. */
    public static final String MASTER_MEMORY_METADATA_KEY = "autonomy.master.memory";

    /**
     * Attach the memory block a user turn should see.
     *
     * <p>Only a {@link AgentInput.UserRequest} with non-blank text gets the block;
     * every other input is returned unchanged. The block is carried in the request's
     * {@code metadata} rather than by rewriting {@code text}, so the stored user turn,
     * the delivery receipt and the DLP scan all still see exactly what the user typed.</p>
     *
     * @param input the turn's input
     * @param userText the user's text, already extracted by the caller
     * @return the input, with the memory block attached when there is one
     */
    private AgentInput withMasterMemory(AgentInput input, String userText) {
        if (!(input instanceof AgentInput.UserRequest request) || userText == null || userText.isBlank()) {
            return input;
        }
        if (curatedMemory == null) {
            Loggers.AGENT.info("master memory not attached: session={}, reason=no curated memory store",
                    sessionKey);
            return input;
        }
        String snapshot = curatedMemory.promptSnapshot();
        StringBuilder block = new StringBuilder();
        append(block, snapshot);
        if (block.length() == 0) {
            Loggers.AGENT.info("master memory not attached: session={}, reason=curated memory is empty",
                    sessionKey);
            return input;
        }
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(request.metadata());
        metadata.put(MASTER_MEMORY_METADATA_KEY, block.toString());
        // Sizes only: the block holds the user's profile, which must not reach the log.
        Loggers.AGENT.info("master memory attached: session={}, snapshotChars={}, blockChars={}",
                sessionKey, snapshot.length(), block.length());
        return new AgentInput.UserRequest(request.requestId(), request.tenantId(), request.userId(),
                request.channelId(), request.text(), request.parts(), request.workspace(), request.trust(),
                Map.copyOf(metadata));
    }

    private static String batchText(List<Trigger> batch) {
        StringBuilder text = new StringBuilder();
        for (Trigger trigger : batch) {
            String part = firstText(trigger);
            if (!part.isBlank()) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(part);
            }
        }
        return text.toString();
    }

    private List<WorkerObservation> observations() {
        Instant now = clock.instant();
        List<WorkerObservation> out = new ArrayList<>();
        for (WorkerRuntime worker : supervisor.runtimes()) {
            WorkerTelemetry.Snapshot telemetry = worker.telemetry().snapshot();
            // No milestone producer is wired yet; the latest activity is the only
            // progress signal, so an actively working task is not reported as idle.
            Instant progressAt = telemetry.lastMilestoneAt().isAfter(telemetry.lastActivityAt())
                    ? telemetry.lastMilestoneAt() : telemetry.lastActivityAt();
            out.add(new WorkerObservation(
                    worker.workerId(),
                    worker.context().spec().kind(),
                    worker.state(),
                    telemetry.stepsSinceLastArtifact(),
                    telemetry.repeatedFingerprints(),
                    telemetry.consecutiveModelErrors(),
                    0.0d,
                    nonNegative(Duration.between(progressAt, now)),
                    nonNegative(Duration.between(telemetry.startedAt(), now)),
                    telemetry.writtenPaths(),
                    List.of(),
                    null,
                    1,
                    0.0d,
                    telemetry.lastActivityAt()));
        }
        return out;
    }

    private Optional<ProgressContract> contract(String workerId) {
        return supervisor.contract(workerId).filter(Objects::nonNull);
    }

    private boolean applyIntervention(Intervention intervention) {
        Loggers.AGENT.info("autonomy intervention received: type={}",
                intervention.getClass().getSimpleName());
        if (intervention instanceof Intervention.Steer steer) {
            return supervisor.worker(steer.workerId())
                    .map(worker -> worker.interject(steer.message()))
                    .orElse(false);
        }
        if (intervention instanceof Intervention.Restart restart) {
            return restart(restart);
        }
        if (intervention instanceof Intervention.Escalate escalate) {
            return escalate(escalate);
        }
        if (intervention instanceof Intervention.Abort abort) {
            return supervisor.cancel(abort.workerId());
        }
        if (intervention instanceof Intervention.PauseDispatch) {
            supervisor.pauseDispatch();
            return true;
        }
        return false;
    }

    private boolean restart(Intervention.Restart restart) {
        Optional<WorkerRuntime> worker = supervisor.worker(restart.workerId());
        if (worker.isEmpty() || worker.get().contract() == null) {
            return false;
        }
        ProgressContract contract = worker.get().contract();
        WorkerSpec spec = worker.get().context().spec();
        supervisor.cancel(restart.workerId());
        return supervisor.dispatch(spec.title(), spec, contract).status()
                == com.openjiuwen.harness.superagent.api.DispatchResult.DispatchStatus.ACCEPTED;
    }

    private boolean escalate(Intervention.Escalate escalate) {
        if (delivery == null) {
            return false;
        }
        return delivery.deliver(channelId, sessionKey, targetId,
                "需要你决定：" + escalate.reason(), escalate.workerId(), false);
    }

    private WorkerSpec injectMemory(WorkerSpec spec) {
        if (curatedMemory == null) {
            return spec;
        }
        String curated = curatedMemory.promptSnapshot();
        if (curated.isBlank()) {
            return spec;
        }
        return new WorkerSpec(spec.workerId(), spec.kind(), spec.title(), spec.workspace(),
                curated + System.lineSeparator() + System.lineSeparator() + spec.initialTask(),
                spec.allowedTools(), spec.modeProfile(), spec.modelProfile(), spec.metadata());
    }

    private static void append(StringBuilder prefix, String block) {
        if (prefix.length() > 0) {
            prefix.append(System.lineSeparator()).append(System.lineSeparator());
        }
        prefix.append(block);
    }

    private static Duration nonNegative(Duration value) {
        return value == null || value.isNegative() ? Duration.ZERO : value;
    }

    private static String firstText(Trigger trigger) {
        for (Trigger.ContentPart part : trigger.content()) {
            if (part.text() != null && !part.text().isBlank()) {
                return part.text();
            }
        }
        return "";
    }

    private static String valueOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /** Builder for {@link SuperAgentService}. */
    public static final class Builder {

        private final SuperAgentConfig config;
        private final AgentFactoryPort factory;
        private SuperAgentStore store;
        private UserDeliveryPort deliveryPort;
        private ProgrammaticFilter.Policy filterPolicy;
        private SentinelConfig sentinelConfig;
        private SentinelJudge sentinelJudge;
        private List<TriggerSource> sources = List.of();
        private Clock clock;
        private String channelId;
        private String targetId;
        private String sessionKey;
        private Consumer<SuperAgentEvent> lifecycleListener;
        private AgentStreamListener streamListener;
        private Function<String, Optional<InterjectionClassifier.InterjectionClass>> interjectionModel;
        private BooleanSupplier stateStoreProbe;
        private boolean allowFileFallback;
        private CuratedMemoryPort curatedMemory;
        private ContextCompactionPort contextCompaction;
        private UnaryOperator<String> deliveryTextSanitizer;
        private Path workspaceRoot;

        private Builder(SuperAgentConfig config, AgentFactoryPort factory) {
            this.config = config;
            this.factory = factory;
        }

        public Builder store(SuperAgentStore value) {
            this.store = value;
            return this;
        }

        /**
         * Bind a startup health probe for the state backend.
         *
         * @param probe returns {@code true} when the backend is reachable
         * @return this builder
         */
        public Builder stateStoreProbe(BooleanSupplier probe) {
            this.stateStoreProbe = probe;
            return this;
        }

        /**
         * Allow an explicit file fallback when Redis is requested without a store.
         *
         * @param value {@code true} to degrade with a warning instead of failing
         * @return this builder
         */
        public Builder allowFileFallback(boolean value) {
            this.allowFileFallback = value;
            return this;
        }

        /**
         * Bind the host's curated memory port.
         *
         * <p>The port supplies the prompt snapshot injected into master turns and
         * worker specs, and the memory tool registered on the master agent.</p>
         *
         * @param memory curated memory port, or {@code null} to run without curated memory
         * @return this builder
         */
        public Builder curatedMemory(CuratedMemoryPort memory) {
            this.curatedMemory = memory;
            return this;
        }

        /**
         * Enable context-window compaction.
         *
         * <p>The port supplies the rail attached to the master agent and one rail
         * per worker agent, each compressing the model context when it is over budget.</p>
         *
         * @param compaction compaction port, or {@code null} to run without compaction
         * @return this builder
         */
        public Builder contextCompaction(ContextCompactionPort compaction) {
            this.contextCompaction = compaction;
            return this;
        }

        /**
         * Sanitize user-facing delivery text before it leaves the engine.
         *
         * <p>The sanitizer runs on every text the delivery dispatcher shapes, so a
         * host can strip host-specific markers (for example memory fences) from
         * model output. The default returns the text unchanged.</p>
         *
         * @param sanitizer text sanitizer, or {@code null} for no sanitization
         * @return this builder
         */
        public Builder deliveryTextSanitizer(UnaryOperator<String> sanitizer) {
            this.deliveryTextSanitizer = sanitizer;
            return this;
        }

        /**
         * Set the workspace root used for validating file delivery from the master.
         *
         * @param workspaceRoot absolute workspace root, or {@code null} to disable file delivery
         * @return this builder
         */
        public Builder workspaceRoot(Path workspaceRoot) {
            this.workspaceRoot = workspaceRoot;
            return this;
        }

        public Builder delivery(UserDeliveryPort value) {
            this.deliveryPort = value;
            return this;
        }

        public Builder filterPolicy(ProgrammaticFilter.Policy value) {
            this.filterPolicy = value;
            return this;
        }

        public Builder sentinel(SentinelConfig value, SentinelJudge judge) {
            this.sentinelConfig = value;
            this.sentinelJudge = judge;
            return this;
        }

        public Builder sources(List<TriggerSource> value) {
            this.sources = value;
            return this;
        }

        public Builder clock(Clock value) {
            this.clock = value;
            return this;
        }

        public Builder channel(String value, String deliveryTarget, String session) {
            this.channelId = value;
            this.targetId = deliveryTarget;
            this.sessionKey = session;
            return this;
        }

        public Builder onLifecycle(Consumer<SuperAgentEvent> listener) {
            this.lifecycleListener = listener;
            return this;
        }

        /**
         * Bind a slow-path interjection classifier.
         *
         * @param model returns a class for text the keyword rules cannot decide
         * @return this builder
         */
        public Builder interjectionModel(
                Function<String, Optional<InterjectionClassifier.InterjectionClass>> model) {
            this.interjectionModel = model;
            return this;
        }

        /**
         * Bind an incremental model-output listener for the Master and Workers.
         *
         * @param listener listener, or {@code null} to disable stream forwarding
         * @return this builder
         */
        public Builder streamListener(AgentStreamListener listener) {
            this.streamListener = listener;
            return this;
        }

        /** Build the service. */
        public SuperAgentService build() {
            return new SuperAgentService(this);
        }
    }

    /**
     * Start a builder.
     *
     * @param config runtime configuration
     * @param factory agent factory
     * @return builder
     */
    public static Builder builder(SuperAgentConfig config, AgentFactoryPort factory) {
        return new Builder(config, factory);
    }
}

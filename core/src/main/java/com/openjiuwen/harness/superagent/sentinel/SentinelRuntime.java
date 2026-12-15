/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.sentinel.detectors.ArtifactStagnationDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.BudgetBurnDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.InfraDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.LoopFingerprintDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.NoProgressDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.ScopeViolationDetector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * L1 sentinel runtime: deterministic inspection of running workers.
 *
 * <p>The runtime reads observations instead of subscribing to streams, applies
 * deterministic detectors, and emits interventions through a host-bound sink.
 * It is deliberately boring: no model call on the tick path, no direct state
 * mutation, no interference with the run-budget rail's force-finish decision.</p>
 *
 * <p>Escalation order is {@code steer -> restart -> escalate -> abort}. A
 * deterministic {@link Severity#VIOLATION} is the only signal that may abort
 * without a model verdict.</p>
 *
 * @since 0.1.17
 */
public final class SentinelRuntime implements AutoCloseable {
    /** Thread name of the inspection loop. */
    public static final String THREAD_NAME = "superagent-sentinel";

    /** Identifier used for interventions that concern the sentinel itself. */
    public static final String SENTINEL_ID = "sentinel";

    private static final Logger LOG = LoggerFactory.getLogger(SentinelRuntime.class);

    /** Applied interventions that may pass before the sentinel escalates. */
    private static final int INTERVENTIONS_BEFORE_ESCALATION = 3;

    private final SentinelConfig config;
    private final Supplier<List<WorkerObservation>> observations;
    private final Function<String, Optional<ProgressContract>> contracts;
    private final InterventionSink sink;
    private final CheckpointLocator checkpoints;
    private final SentinelJudge judge;
    private final Clock clock;
    private final List<LivenessDetector> detectors;
    private final Map<String, Instant> cooldowns = new ConcurrentHashMap<>();
    private final Map<String, Integer> failuresSinceProgress = new ConcurrentHashMap<>();
    private final List<InterventionRecord> history = new ArrayList<>();
    private final Object historyLock = new Object();

    private ScheduledExecutorService executor;
    private volatile Instant lastTickAt;
    private volatile int interventionsThisHour;
    private volatile Instant hourWindowStart;
    private volatile boolean isRunning;

    /**
     * Create a sentinel runtime.
     *
     * @param config configuration
     * @param observations returns one observation per active worker
     * @param contracts resolves the contract of a worker
     * @param sink applies interventions
     * @param checkpoints locates a checkpoint for restarts; may return empty
     * @param judge optional model judge; {@code null} keeps the sentinel deterministic
     * @param clock clock used for cooldown and hourly windows
     */
    public SentinelRuntime(SentinelConfig config,
                           Supplier<List<WorkerObservation>> observations,
                           Function<String, Optional<ProgressContract>> contracts,
                           InterventionSink sink,
                           CheckpointLocator checkpoints,
                           SentinelJudge judge,
                           Clock clock) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.observations = Objects.requireNonNull(observations, "observations must not be null");
        this.contracts = Objects.requireNonNull(contracts, "contracts must not be null");
        this.sink = Objects.requireNonNull(sink, "sink must not be null");
        this.checkpoints = checkpoints == null ? workerId -> Optional.empty() : checkpoints;
        this.judge = judge;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.detectors = List.of(
                new LoopFingerprintDetector(config.loopFingerprintSteps()),
                new ArtifactStagnationDetector(config.artifactStagnationSteps()),
                new BudgetBurnDetector(config.budgetBurnRatio(), 3),
                new NoProgressDetector(config.minProgressWindowRatio()),
                new InfraDetector(),
                new ScopeViolationDetector(null));
        this.hourWindowStart = this.clock.instant();
    }

    /**
     * Start the inspection loop. Idempotent.
     */
    public synchronized void start() {
        if (isRunning) {
            return;
        }
        if (!config.isEnabled()) {
            LOG.info("sentinel disabled by configuration");
            return;
        }
        if (executor == null) {
            // The shared factory names, daemonizes and supervises the tick thread; containment
            // of tick failures happens inside safeTick, not by letting the thread die.
            executor = OpenJiuwenExecutors.newScheduledThreadPool(THREAD_NAME, 1, true);
        }
        executor.scheduleWithFixedDelay(this::safeTick, 0L, config.tick().toMillis(), TimeUnit.MILLISECONDS);
        isRunning = true;
        LOG.info("sentinel started: tickMs={}, maxInterventionsPerHour={}",
                config.tick().toMillis(), config.maxInterventionsPerHour());
    }

    /**
     * Stop the inspection loop. Idempotent.
     */
    public synchronized void stop() {
        isRunning = false;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        LOG.info("sentinel stopped");
    }

    /**
     * Whether the loop is active.
     *
     * @return {@code true} while the inspection loop is started and not stopped
     */
    public boolean isRunning() {
        return isRunning;
    }

    /**
     * Run one inspection synchronously.
     *
     * <p>Exposed so the host can drive ticks from its own scheduler and so tests
     * do not need sleeps.</p>
     */
    public void tick() {
        lastTickAt = clock.instant();
        List<WorkerObservation> snapshot;
        try {
            snapshot = observations.get();
        } catch (IllegalStateException | IllegalArgumentException e) {
            LOG.error("sentinel could not read observations", e);
            return;
        }
        if (snapshot == null || snapshot.isEmpty()) {
            return;
        }
        for (WorkerObservation observation : snapshot) {
            Optional<Throwable> failure = IsolatedActions.runIsolated(() -> inspect(observation));
            if (failure.isPresent()) {
                Throwable error = failure.get();
                if (error instanceof Error fatal) {
                    throw fatal;
                }
                LOG.error("sentinel inspection failed for worker {}", observation.workerId(), error);
            }
        }
    }

    /**
     * Immutable intervention history, oldest first.
     *
     * @return snapshot of the applied interventions
     */
    public List<InterventionRecord> history() {
        synchronized (historyLock) {
            return List.copyOf(history);
        }
    }

    /**
     * Interventions applied in the current hour window.
     *
     * @return count within the rolling hour window
     */
    public int interventionsThisHour() {
        return interventionsThisHour;
    }

    @Override
    public void close() {
        stop();
    }

    private void safeTick() {
        // The sentinel must never take the master down with it; IsolatedActions contains any
        // failure without catching an exception base class here.
        Optional<Throwable> failure = IsolatedActions.runIsolated(this::tick);
        if (failure.isPresent()) {
            Throwable error = failure.get();
            if (error instanceof Error fatal) {
                throw fatal;
            }
            LOG.error("sentinel tick failed", error);
        }
    }

    private void inspect(WorkerObservation observation) {
        if (observation.isTerminal()) {
            failuresSinceProgress.remove(observation.workerId());
            return;
        }
        Optional<ProgressContract> contract = contracts.apply(observation.workerId());
        if (contract.isEmpty()) {
            return;
        }
        List<StallSignal> signals = new ArrayList<>();
        for (LivenessDetector detector : detectors) {
            Optional<Throwable> failure = IsolatedActions.runIsolated(
                    () -> detector.evaluate(observation, contract.get()).ifPresent(signals::add));
            if (failure.isPresent()) {
                Throwable error = failure.get();
                if (error instanceof Error fatal) {
                    throw fatal;
                }
                LOG.warn("detector {} failed for worker {}", detector.id(), observation.workerId(), error);
            }
        }
        if (signals.isEmpty()) {
            failuresSinceProgress.remove(observation.workerId());
            return;
        }
        Optional<StallSignal> violation = signals.stream()
                .filter(signal -> signal.severity() == Severity.VIOLATION)
                .findFirst();
        if (violation.isPresent()) {
            apply(new Intervention.Abort(observation.workerId(), violation.get().evidence(),
                    violation.get().detectorId()), observation);
            return;
        }
        Severity worst = worst(signals);
        StallSignal primary = signals.stream()
                .filter(signal -> signal.severity() == worst)
                .findFirst()
                .orElseThrow();
        if (worst == Severity.STALLED) {
            handleStalled(observation, contract.get(), signals, primary);
            return;
        }
        if (worst == Severity.SUSPECT) {
            steer(observation, primary, "suspected stall: " + primary.evidence());
        }
    }

    private void handleStalled(WorkerObservation observation, ProgressContract contract,
                               List<StallSignal> signals, StallSignal primary) {
        Optional<SentinelVerdict> verdict = judge == null
                ? Optional.empty()
                : judge.judge(observation, contract, signals);
        if (verdict.isEmpty()) {
            steer(observation, primary, "stalled: " + primary.evidence());
            return;
        }
        switch (verdict.get()) {
            case CONTINUE -> LOG.debug("judge allows worker {} to continue", observation.workerId());
            case STEER -> steer(observation, primary, "judge requested steering: " + primary.evidence());
            case RESTART -> restart(observation, primary);
            case ESCALATE -> escalate(observation, primary, "judge requested escalation");
            case ABORT -> {
                if (config.isModelVerdictRequiredForAbort() || hasViolation(signals)) {
                    apply(new Intervention.Abort(observation.workerId(), primary.evidence(),
                            primary.detectorId()), observation);
                } else {
                    steer(observation, primary, "abort declined: model verdict required");
                }
            }
        }
    }

    private void restart(WorkerObservation observation, StallSignal signal) {
        Optional<String> checkpoint = checkpoints.latestCheckpoint(observation.workerId());
        if (checkpoint.isEmpty()) {
            steer(observation, signal, "restart requested but no checkpoint is available");
            return;
        }
        apply(new Intervention.Restart(observation.workerId(), signal.evidence(), signal.detectorId(),
                checkpoint.get()), observation);
    }

    private void steer(WorkerObservation observation, StallSignal signal, String message) {
        int failures = failuresSinceProgress.getOrDefault(observation.workerId(), 0);
        if (failures >= INTERVENTIONS_BEFORE_ESCALATION) {
            failuresSinceProgress.remove(observation.workerId());
            escalate(observation, signal, "three interventions without progress");
            return;
        }
        boolean isApplied = apply(new Intervention.Steer(observation.workerId(), signal.evidence(),
                signal.detectorId(), message), observation);
        if (isApplied) {
            failuresSinceProgress.merge(observation.workerId(), 1, Integer::sum);
        }
    }

    private void escalate(WorkerObservation observation, StallSignal signal, String reason) {
        apply(new Intervention.Escalate(observation.workerId(), reason, signal.detectorId()), observation);
    }

    private boolean apply(Intervention intervention, WorkerObservation observation) {
        String key = observation.workerId() + ':' + intervention.detectorId();
        Instant now = clock.instant();
        if (intervention instanceof Intervention.Steer) {
            Instant until = cooldowns.get(key);
            if (until != null && now.isBefore(until)) {
                record(intervention, false, "cooldown");
                return false;
            }
        }
        if (!interventionsThisHour(now)) {
            record(intervention, false, "hourly intervention cap reached");
            return false;
        }
        IsolatedActions.IsolatedOutcome<Boolean> applied = IsolatedActions.callIsolated(
                () -> sink.apply(intervention));
        boolean isApplied;
        String outcome;
        if (applied.hasFailure()) {
            Throwable error = applied.failure();
            if (error instanceof Error fatal) {
                throw fatal;
            }
            LOG.warn("intervention {} for worker {} failed", intervention.getClass().getSimpleName(),
                    intervention.workerId(), error);
            isApplied = false;
            outcome = "failed: " + error.getClass().getSimpleName();
        } else {
            isApplied = applied.value();
            outcome = isApplied ? "applied" : "rejected by host";
        }
        if (isApplied && intervention instanceof Intervention.Steer) {
            cooldowns.put(key, now.plus(config.cooldown()));
        }
        LOG.info("sentinel intervention: worker={}, type={}, outcome={}",
                intervention.workerId(), intervention.getClass().getSimpleName(), outcome);
        record(intervention, isApplied, outcome);
        return isApplied;
    }

    private boolean interventionsThisHour(Instant now) {
        synchronized (historyLock) {
            if (Duration.between(hourWindowStart, now).compareTo(Duration.ofHours(1)) >= 0) {
                hourWindowStart = now;
                interventionsThisHour = 0;
            }
            if (interventionsThisHour >= config.maxInterventionsPerHour()) {
                return false;
            }
            interventionsThisHour++;
            return true;
        }
    }

    private void record(Intervention intervention, boolean isApplied, String outcome) {
        synchronized (historyLock) {
            history.add(new InterventionRecord(intervention, clock.instant(), isApplied, outcome));
        }
    }

    private static boolean hasViolation(List<StallSignal> signals) {
        return signals.stream().anyMatch(signal -> signal.severity() == Severity.VIOLATION);
    }

    private static Severity worst(List<StallSignal> signals) {
        Severity worst = Severity.INFO;
        for (StallSignal signal : signals) {
            if (signal.severity().ordinal() > worst.ordinal()) {
                worst = signal.severity();
            }
        }
        return worst;
    }

    /** Applies one intervention; returns whether the host accepted it. */
    public interface InterventionSink {
        /**
         * Apply an intervention.
         *
         * @param intervention intervention
         * @return {@code true} when applied
         */
        boolean apply(Intervention intervention);
    }

    /** Locates the latest checkpoint of a worker. */
    public interface CheckpointLocator {
        /**
         * Find a checkpoint.
         *
         * @param workerId worker identifier
         * @return checkpoint identifier, or empty
         */
        Optional<String> latestCheckpoint(String workerId);
    }
}

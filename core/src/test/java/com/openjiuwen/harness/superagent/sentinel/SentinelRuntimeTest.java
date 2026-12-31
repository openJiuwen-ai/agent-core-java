/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.sentinel.detectors.ArtifactStagnationDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.NoProgressDetector;
import com.openjiuwen.harness.superagent.sentinel.detectors.ScopeViolationDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SentinelRuntimeTest {

    private static final Instant START = Instant.parse("2026-11-18T10:00:00Z");

    @TempDir
    Path workspace;

    private MutableClock clock;
    private RecordingSink sink;
    private List<WorkerObservation> snapshot;
    private Map<String, ProgressContract> contracts;
    private SentinelRuntime.CheckpointLocator checkpoints;
    private SentinelJudge judge;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(START);
        sink = new RecordingSink();
        snapshot = new ArrayList<>();
        contracts = new HashMap<>();
        checkpoints = workerId -> Optional.empty();
        judge = null;
    }

    @Test
    void disabledConfigurationNeverStartsTheLoop() {
        SentinelRuntime runtime = runtime(config(false, 6, true));

        try {
            runtime.start();
            assertThat(runtime.isRunning()).isFalse();
        } finally {
            runtime.close();
        }
    }

    @Test
    void startIsIdempotentAndStopStopsTheLoop() {
        SentinelRuntime runtime = runtime(config());

        try {
            runtime.start();
            runtime.start();
            assertThat(runtime.isRunning()).isTrue();
        } finally {
            runtime.stop();
        }
        assertThat(runtime.isRunning()).isFalse();
    }

    @Test
    void stalledWorkerIsSteeredWithTheDetectorEvidence() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            List<InterventionRecord> history = runtime.history();
            assertThat(history).hasSize(1);
            InterventionRecord record = history.get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Steer.class);
            assertThat(record.detectorId()).isEqualTo(ArtifactStagnationDetector.ID);
            assertThat(record.isApplied()).isTrue();
            assertThat(record.outcome()).isEqualTo("applied");
            assertThat(record.at()).isEqualTo(START);
            assertThat(((Intervention.Steer) record.intervention()).message())
                    .startsWith("stalled:")
                    .contains("12 steps without a new artifact");
            assertThat(sink.accepted).hasSize(1);
        }
    }

    @Test
    void suspectSignalIsSteeredWithoutEscalation() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").sinceLastMilestone(Duration.ofMinutes(16)).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Steer.class);
            assertThat(record.detectorId()).isEqualTo(NoProgressDetector.ID);
            assertThat(((Intervention.Steer) record.intervention()).message()).startsWith("suspected stall:");
        }
    }

    @Test
    void judgeContinueLeavesTheWorkerAlone() {
        judge = mock(SentinelJudge.class);
        when(judge.judge(any(WorkerObservation.class), any(ProgressContract.class), anyList()))
                .thenReturn(Optional.of(SentinelVerdict.CONTINUE));
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            assertThat(runtime.history()).isEmpty();
            verify(judge).judge(any(WorkerObservation.class), any(ProgressContract.class), anyList());
        }
    }

    @Test
    void judgeRestartUsesTheLatestCheckpoint() {
        judge = judging(SentinelVerdict.RESTART);
        checkpoints = workerId -> Optional.of("ckpt-7");
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Restart.class);
            assertThat(((Intervention.Restart) record.intervention()).checkpointId()).isEqualTo("ckpt-7");
            assertThat(record.isApplied()).isTrue();
        }
    }

    @Test
    void judgeRestartWithoutCheckpointFallsBackToSteering() {
        judge = judging(SentinelVerdict.RESTART);
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Steer.class);
            assertThat(((Intervention.Steer) record.intervention()).message())
                    .contains("no checkpoint is available");
        }
    }

    @Test
    void judgeEscalationHandsTheDecisionToTheUser() {
        judge = judging(SentinelVerdict.ESCALATE);
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Escalate.class);
            assertThat(record.reason()).contains("judge requested escalation");
            assertThat(record.detectorId()).isEqualTo(ArtifactStagnationDetector.ID);
        }
    }

    @Test
    void judgeAbortIsAppliedWhenAModelVerdictIsRequired() {
        judge = judging(SentinelVerdict.ABORT);
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config(true, 6, true))) {
            runtime.tick();

            assertThat(runtime.history().get(0).intervention()).isInstanceOf(Intervention.Abort.class);
        }
    }

    @Test
    void judgeAbortIsDeclinedWhenAModelVerdictIsNotRequired() {
        judge = judging(SentinelVerdict.ABORT);
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config(true, 6, false))) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Steer.class);
            assertThat(((Intervention.Steer) record.intervention()).message())
                    .contains("abort declined: model verdict required");
        }
    }

    @Test
    void scopeViolationAbortsWithoutAModelVerdict() {
        register("w-1", violatingContract("task-1"));
        snapshot.add(observation("w-1")
                .writtenPaths(List.of(workspace.resolve("evil.txt").toAbsolutePath().toString()))
                .build());

        try (SentinelRuntime runtime = runtime(config(true, 6, false))) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.intervention()).isInstanceOf(Intervention.Abort.class);
            assertThat(record.detectorId()).isEqualTo(ScopeViolationDetector.ID);
            assertThat(record.reason()).contains("write outside declared scope");
        }
    }

    @Test
    void cooldownBlocksRepeatedSteeringForTheSameDetector() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();
            runtime.tick();

            List<InterventionRecord> history = runtime.history();
            assertThat(history).hasSize(2);
            assertThat(history.get(0).isApplied()).isTrue();
            assertThat(history.get(1).isApplied()).isFalse();
            assertThat(history.get(1).outcome()).isEqualTo("cooldown");
            assertThat(sink.accepted).hasSize(1);
        }
    }

    @Test
    void threeAppliedInterventionsWithoutProgressEscalate() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            for (int i = 0; i < 3; i++) {
                runtime.tick();
                clock.advance(Duration.ofMinutes(6));
            }

            List<InterventionRecord> history = runtime.history();
            assertThat(history).hasSize(3);
            assertThat(history).allMatch(record -> record.intervention() instanceof Intervention.Steer);
            assertThat(sink.accepted).hasSize(3);

            runtime.tick();

            List<InterventionRecord> after = runtime.history();
            assertThat(after).hasSize(4);
            assertThat(after.get(3).intervention()).isInstanceOf(Intervention.Escalate.class);
            assertThat(after.get(3).reason()).contains("three interventions without progress");
            assertThat(after.get(3).isApplied()).isTrue();
        }
    }

    @Test
    void cooldownSuppressedSteersDoNotCountTowardEscalation() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            for (int i = 0; i < 5; i++) {
                runtime.tick();
            }

            assertThat(runtime.history())
                    .hasSize(5)
                    .noneMatch(record -> record.intervention() instanceof Intervention.Escalate);
        }
    }

    @Test
    void progressResetsTheInterventionStreak() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();
            clock.advance(Duration.ofMinutes(6));

            snapshot.clear();
            snapshot.add(observation("w-1").stepsSinceArtifact(0).build());
            runtime.tick();

            snapshot.clear();
            snapshot.add(observation("w-1").stepsSinceArtifact(12).build());
            for (int i = 0; i < 3; i++) {
                runtime.tick();
                clock.advance(Duration.ofMinutes(6));
            }

            assertThat(runtime.history())
                    .noneMatch(record -> record.intervention() instanceof Intervention.Escalate);
        }
    }

    @Test
    void hourlyCapRecordsButDoesNotApplyFurtherInterventions() {
        SentinelConfig config = config(true, 1, true);
        register("w-1", contract("task-1"));
        register("w-2", contract("task-2"));
        snapshot.add(observation("w-1").sinceLastMilestone(Duration.ofMinutes(16)).build());
        snapshot.add(observation("w-2").sinceLastMilestone(Duration.ofMinutes(16)).build());

        try (SentinelRuntime runtime = runtime(config)) {
            runtime.tick();

            List<InterventionRecord> history = runtime.history();
            assertThat(history).hasSize(2);
            assertThat(history.get(0).isApplied()).isTrue();
            assertThat(history.get(1).isApplied()).isFalse();
            assertThat(history.get(1).outcome()).isEqualTo("hourly intervention cap reached");
            assertThat(runtime.interventionsThisHour()).isEqualTo(1);
        }
    }

    @Test
    void hourWindowResetsAfterOneHour() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").sinceLastMilestone(Duration.ofMinutes(16)).build());

        try (SentinelRuntime runtime = runtime(config(true, 1, true))) {
            runtime.tick();
            clock.advance(Duration.ofMinutes(61));
            runtime.tick();

            List<InterventionRecord> history = runtime.history();
            assertThat(history).hasSize(2);
            assertThat(history).allMatch(InterventionRecord::isApplied);
            assertThat(runtime.interventionsThisHour()).isEqualTo(1);
        }
    }

    @Test
    void hostRejectionIsAudited() {
        sink.accept = false;
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.isApplied()).isFalse();
            assertThat(record.outcome()).isEqualTo("rejected by host");
        }
    }

    @Test
    void hostFailureIsAuditedWithoutBreakingTheTick() {
        sink.failure = new IllegalStateException("sink exploded");
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            InterventionRecord record = runtime.history().get(0);
            assertThat(record.isApplied()).isFalse();
            assertThat(record.outcome()).startsWith("failed: IllegalStateException");
        }
    }

    @Test
    void terminalWorkerIsSkippedEvenWhenAContractExists() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").state(WorkerState.COMPLETED).stepsSinceArtifact(99).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            assertThat(runtime.history()).isEmpty();
        }
    }

    @Test
    void workerWithoutContractIsSkipped() {
        snapshot.add(observation("w-1").stepsSinceArtifact(99).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();

            assertThat(runtime.history()).isEmpty();
        }
    }

    @Test
    void observationSupplierFailureDoesNotBreakTheTick() {
        SentinelRuntime runtime = new SentinelRuntime(config(), () -> {
            throw new IllegalStateException("store unavailable");
        }, workerId -> Optional.empty(), sink, checkpoints, judge, clock);

        try (runtime) {
            runtime.tick();

            assertThat(runtime.history()).isEmpty();
        }
    }

    @Test
    void historyIsAnImmutableSnapshot() {
        register("w-1", contract("task-1"));
        snapshot.add(observation("w-1").stepsSinceArtifact(12).build());

        try (SentinelRuntime runtime = runtime(config())) {
            runtime.tick();
            List<InterventionRecord> history = runtime.history();

            assertThatThrownBy(() -> history.add(history.get(0)))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void interventionsThisHourStartsAtZero() {
        try (SentinelRuntime runtime = runtime(config())) {
            assertThat(runtime.interventionsThisHour()).isZero();
            assertThat(runtime.history()).isEmpty();
        }
    }

    @Test
    void closeStopsTheInspectionLoop() {
        SentinelRuntime runtime = runtime(config());
        runtime.start();

        runtime.close();

        assertThat(runtime.isRunning()).isFalse();
    }

    private SentinelRuntime runtime(SentinelConfig config) {
        return new SentinelRuntime(config, () -> List.copyOf(snapshot),
                workerId -> Optional.ofNullable(contracts.get(workerId)), sink, checkpoints, judge, clock);
    }

    private void register(String workerId, ProgressContract contract) {
        contracts.put(workerId, contract);
    }

    private static SentinelConfig config() {
        return config(true, 6, true);
    }

    private static SentinelConfig config(boolean enabled, int maxInterventionsPerHour,
                                         boolean isModelVerdictRequiredForAbort) {
        return new SentinelConfig(enabled, Duration.ofHours(1), 5, 12, 3.0d, 0.5d,
                maxInterventionsPerHour, isModelVerdictRequiredForAbort, true, Duration.ofMinutes(5));
    }

    private static SentinelJudge judging(SentinelVerdict verdict) {
        SentinelJudge judgeMock = mock(SentinelJudge.class);
        when(judgeMock.judge(any(WorkerObservation.class), any(ProgressContract.class), anyList()))
                .thenReturn(Optional.of(verdict));
        return judgeMock;
    }

    private static ProgressContract contract(String taskId) {
        return new ProgressContract(taskId, List.of(), Duration.ofMinutes(30),
                ProgressContract.ActionScope.empty(), ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");
    }

    private static ProgressContract violatingContract(String taskId) {
        return new ProgressContract(taskId, List.of(), Duration.ofMinutes(30),
                new ProgressContract.ActionScope(List.of("src"), List.of(), List.of()),
                ProgressContract.Reversibility.LOCAL_UNCOMMITTED, "done");
    }

    private static Obs observation(String workerId) {
        return new Obs(workerId);
    }

    /** Fixed-clock stand-in that tests can advance explicitly. */
    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Recording host sink with configurable acceptance and failure. */
    private static final class RecordingSink implements SentinelRuntime.InterventionSink {

        private final List<Intervention> accepted = new ArrayList<>();
        private boolean accept = true;
        private RuntimeException failure;

        @Override
        public boolean apply(Intervention intervention) {
            if (failure != null) {
                throw failure;
            }
            if (!accept) {
                return false;
            }
            accepted.add(intervention);
            return true;
        }
    }

    /** Fluent observation builder with healthy defaults. */
    private static final class Obs {

        private final String workerId;
        private WorkerState state = WorkerState.RUNNING;
        private int stepsSinceArtifact;
        private int repeatedFingerprints;
        private int modelErrors;
        private double budgetBurnRatio = 1.0d;
        private Duration sinceLastMilestone = Duration.ZERO;
        private List<String> writtenPaths = List.of();

        private Obs(String workerId) {
            this.workerId = workerId;
        }

        private Obs state(WorkerState value) {
            this.state = value;
            return this;
        }

        private Obs stepsSinceArtifact(int value) {
            this.stepsSinceArtifact = value;
            return this;
        }

        private Obs sinceLastMilestone(Duration value) {
            this.sinceLastMilestone = value;
            return this;
        }

        private Obs writtenPaths(List<String> value) {
            this.writtenPaths = value;
            return this;
        }

        private WorkerObservation build() {
            return new WorkerObservation(workerId, WorkerKind.SOLO_AGENT, state, stepsSinceArtifact,
                    repeatedFingerprints, modelErrors, budgetBurnRatio, sinceLastMilestone,
                    Duration.ofMinutes(10), writtenPaths, List.of(), null, 1, 0.0d, START);
        }
    }
}

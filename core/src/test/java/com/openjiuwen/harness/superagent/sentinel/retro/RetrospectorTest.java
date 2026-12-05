/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.retro;

import com.openjiuwen.harness.superagent.sentinel.Intervention;
import com.openjiuwen.harness.superagent.sentinel.InterventionRecord;
import com.openjiuwen.harness.superagent.sentinel.SentinelConfig;
import com.openjiuwen.harness.superagent.sentinel.verifier.VerificationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class RetrospectorTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final Retrospector retrospector = new Retrospector(SentinelConfig.defaults(), CLOCK);

    @Test
    void emptyBatchProducesAnEmptyReport() {
        Retrospector.RetroReport report = retrospector.analyze(List.of());

        assertThat(report.playbooks()).isEmpty();
        assertThat(report.thresholdProposals()).isEmpty();
        assertThat(report.policyCandidates()).isEmpty();
        assertThat(report.generatedAt()).isEqualTo(NOW);
        assertThat(retrospector.analyze(null).playbooks()).isEmpty();
    }

    @Test
    void appliedSteerOnAnAcceptedEpisodeProducesAPlaybook() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("loop-fingerprint", true))));

        assertThat(report.playbooks()).hasSize(1);
        PlaybookCandidate candidate = report.playbooks().get(0);
        assertThat(candidate.id()).startsWith("pb-");
        assertThat(candidate.title()).contains("loop-fingerprint");
        assertThat(candidate.trigger()).isEqualTo("evidence");
        assertThat(candidate.steps()).hasSize(3);
        assertThat(candidate.evidence()).containsExactly("task-1");
        assertThat(candidate.createdAt()).isEqualTo(NOW);
    }

    @Test
    void playbookIdsAreDeterministicForTheSameEpisode() {
        List<Retrospector.Episode> episodes = List.of(
                episode("task-1", true, accepted(), steer("loop-fingerprint", true)));

        String first = retrospector.analyze(episodes).playbooks().get(0).id();
        String second = retrospector.analyze(episodes).playbooks().get(0).id();

        assertThat(first).isEqualTo(second);
    }

    @Test
    void unappliedSteerProducesNoPlaybook() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("loop-fingerprint", false))));

        assertThat(report.playbooks()).isEmpty();
    }

    @Test
    void nonSteerInterventionProducesNoPlaybook() {
        InterventionRecord restart = new InterventionRecord(
                new Intervention.Restart("w-1", "stalled", "infra", "ckpt-1"), NOW, true, "applied");

        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), restart)));

        assertThat(report.playbooks()).isEmpty();
        assertThat(report.thresholdProposals()).isEmpty();
    }

    @Test
    void rejectedEpisodeProducesAPolicyCandidate() {
        VerificationResult.Reject verification = new VerificationResult.Reject(
                List.of("build: exit code 1"), List.of("FAIL build"));

        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", false, verification)));

        assertThat(report.policyCandidates()).hasSize(1);
        assertThat(report.policyCandidates().get(0))
                .contains("task task-1 failed verification")
                .contains("missing [build: exit code 1]");
    }

    @Test
    void unverifiableEpisodeIsDescribedWithItsReason() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-2", false, new VerificationResult.Unverifiable("manual question"))));

        assertThat(report.policyCandidates().get(0))
                .contains("failed verification")
                .contains("unverifiable: manual question");
    }

    @Test
    void acceptedEpisodeWithNoVerificationAndNoInterventionsProducesNothing() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-3", true, null)));

        assertThat(report.playbooks()).isEmpty();
        assertThat(report.thresholdProposals()).isEmpty();
        assertThat(report.policyCandidates()).isEmpty();
    }

    @Test
    void repeatedDetectorWithoutFailuresProposesALessSensitiveThreshold() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("loop-fingerprint", true)),
                episode("task-2", true, accepted(), steer("loop-fingerprint", true))));

        assertThat(report.thresholdProposals()).hasSize(1);
        ThresholdProposal proposal = report.thresholdProposals().get(0);
        assertThat(proposal.detectorId()).isEqualTo("loop-fingerprint");
        assertThat(proposal.currentValue()).isEqualTo(5.0d);
        assertThat(proposal.proposedValue()).isCloseTo(6.25d, within(1.0e-9d));
        assertThat(proposal.sampleSize()).isEqualTo(2);
        assertThat(proposal.reason()).contains("no verification failure followed 2 interventions");
        assertThat(proposal.createdAt()).isEqualTo(NOW);
    }

    @Test
    void singleInterventionIsNotEnoughForAThresholdProposal() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("loop-fingerprint", true))));

        assertThat(report.thresholdProposals()).isEmpty();
    }

    @Test
    void aRejectedEpisodeSuppressesTheProposalForItsDetector() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("loop-fingerprint", true)),
                episode("task-2", false, new VerificationResult.Reject(List.of("check"), List.of()),
                        steer("loop-fingerprint", true))));

        assertThat(report.thresholdProposals()).isEmpty();
        assertThat(report.policyCandidates()).hasSize(1);
    }

    @Test
    void rejectedEpisodesWithoutDetectorSignalsProposeAMoreSensitiveNoProgressWindow() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", false, new VerificationResult.Reject(List.of("check"), List.of())),
                episode("task-2", false, new VerificationResult.Reject(List.of("check"), List.of()))));

        assertThat(report.thresholdProposals()).hasSize(1);
        ThresholdProposal proposal = report.thresholdProposals().get(0);
        assertThat(proposal.detectorId()).isEqualTo("no-progress");
        assertThat(proposal.currentValue()).isEqualTo(0.5d);
        assertThat(proposal.proposedValue()).isCloseTo(0.4d, within(1.0e-9d));
        assertThat(proposal.sampleSize()).isEqualTo(2);
        assertThat(proposal.reason()).contains("rejected episodes had no detector signal");
    }

    @Test
    void budgetBurnProposalUsesTheConfiguredRatio() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("budget-burn", true)),
                episode("task-2", true, accepted(), steer("budget-burn", true))));

        ThresholdProposal proposal = report.thresholdProposals().get(0);
        assertThat(proposal.currentValue()).isEqualTo(3.0d);
        assertThat(proposal.proposedValue()).isCloseTo(3.75d, within(1.0e-9d));
    }

    @Test
    void artifactStagnationProposalUsesTheConfiguredSteps() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("artifact-stagnation", true)),
                episode("task-2", true, accepted(), steer("artifact-stagnation", true))));

        ThresholdProposal proposal = report.thresholdProposals().get(0);
        assertThat(proposal.currentValue()).isEqualTo(12.0d);
        assertThat(proposal.proposedValue()).isCloseTo(15.0d, within(1.0e-9d));
    }

    @Test
    void unknownDetectorFallsBackToAUnitThreshold() {
        Retrospector.RetroReport report = retrospector.analyze(List.of(
                episode("task-1", true, accepted(), steer("custom-detector", true)),
                episode("task-2", true, accepted(), steer("custom-detector", true))));

        ThresholdProposal proposal = report.thresholdProposals().get(0);
        assertThat(proposal.currentValue()).isEqualTo(1.0d);
        assertThat(proposal.proposedValue()).isCloseTo(1.25d, within(1.0e-9d));
    }

    @Test
    void episodeDefaultsMissingCollectionsAndDuration() {
        Retrospector.Episode episode = new Retrospector.Episode("task-1", null, null, true, null);

        assertThat(episode.interventions()).isEmpty();
        assertThat(episode.duration()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void episodeRejectsBlankTaskId(String taskId) {
        assertThatThrownBy(() -> new Retrospector.Episode(taskId, List.of(), null, true, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("taskId");
    }

    @Test
    void reportDefaultsMissingCollections() {
        Retrospector.RetroReport report = new Retrospector.RetroReport(null, null, null, null);

        assertThat(report.playbooks()).isEmpty();
        assertThat(report.thresholdProposals()).isEmpty();
        assertThat(report.policyCandidates()).isEmpty();
        assertThat(report.generatedAt()).isNotNull();
    }

    private static VerificationResult accepted() {
        return new VerificationResult.Accept(List.of("PASS build"));
    }

    private static InterventionRecord steer(String detectorId, boolean applied) {
        return new InterventionRecord(new Intervention.Steer("w-1", "evidence", detectorId, "change course"),
                NOW, applied, applied ? "applied" : "rejected by host");
    }

    private static Retrospector.Episode episode(String taskId, boolean accepted, VerificationResult verification,
                                                InterventionRecord... records) {
        return new Retrospector.Episode(taskId, List.of(records), verification, accepted,
                Duration.ofMinutes(3));
    }
}

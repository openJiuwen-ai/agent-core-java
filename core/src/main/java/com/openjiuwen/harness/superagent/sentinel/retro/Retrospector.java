/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.retro;

import com.openjiuwen.harness.superagent.sentinel.Intervention;
import com.openjiuwen.harness.superagent.sentinel.InterventionRecord;
import com.openjiuwen.harness.superagent.sentinel.SentinelConfig;
import com.openjiuwen.harness.superagent.sentinel.verifier.VerificationResult;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * L3 retrospection: distill episodes into candidates.
 *
 * <p>The retrospector runs off the hot path and only produces candidates. It may
 * propose a playbook, a detector threshold, or a policy change, but it must
 * never mutate production configuration by itself.</p>
 *
 * @since 0.1.17
 */
public final class Retrospector {
    private static final double LESS_SENSITIVE_FACTOR = 1.25d;
    private static final double MORE_SENSITIVE_FACTOR = 0.8d;
    private static final int MIN_INTERVENTIONS_FOR_PROPOSAL = 2;

    private final SentinelConfig config;
    private final Clock clock;

    /**
     * Create a retrospector.
     *
     * @param config current sentinel configuration, used to read thresholds
     * @param clock clock used for timestamps
     */
    public Retrospector(SentinelConfig config, Clock clock) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Analyze a batch of finished episodes.
     *
     * @param episodes finished episodes
     * @return candidates; never {@code null}
     */
    public RetroReport analyze(List<Episode> episodes) {
        if (episodes == null || episodes.isEmpty()) {
            return new RetroReport(List.of(), List.of(), List.of(), clock.instant());
        }
        Map<String, List<Episode>> byDetector = new HashMap<>();
        List<PlaybookCandidate> playbooks = new ArrayList<>();
        List<String> policyCandidates = new ArrayList<>();

        for (Episode episode : episodes) {
            for (InterventionRecord record : episode.interventions()) {
                String detectorId = record.intervention().detectorId();
                byDetector.computeIfAbsent(detectorId, key -> new ArrayList<>()).add(episode);
                if (record.isApplied() && record.intervention() instanceof Intervention.Steer steer
                        && episode.isAccepted()) {
                    playbooks.add(playbook(episode, steer));
                }
            }
            if (!episode.isAccepted()) {
                policyCandidates.add("task " + episode.taskId() + " failed verification: "
                        + describe(episode.verification()));
            }
        }

        List<ThresholdProposal> proposals = new ArrayList<>();
        byDetector.forEach((detectorId, affected) -> {
            long rejected = affected.stream().filter(episode -> !episode.isAccepted()).count();
            if (affected.size() >= MIN_INTERVENTIONS_FOR_PROPOSAL && rejected == 0L) {
                proposals.add(propose(detectorId, affected.size(), LESS_SENSITIVE_FACTOR,
                        "no verification failure followed " + affected.size() + " interventions"));
            }
        });
        long rejectedTotal = episodes.stream().filter(episode -> !episode.isAccepted()).count();
        if (rejectedTotal > 0L && byDetector.isEmpty()) {
            proposals.add(new ThresholdProposal("no-progress", 0.5d, scale(0.5d, MORE_SENSITIVE_FACTOR),
                    rejectedTotal + " rejected episodes had no detector signal", (int) rejectedTotal,
                    clock.instant()));
        }
        return new RetroReport(playbooks, proposals, policyCandidates, clock.instant());
    }

    /**
     * Scales a threshold by a sensitivity factor without binary floating-point rounding.
     *
     * @param value threshold to scale
     * @param factor sensitivity multiplier
     * @return the scaled threshold
     */
    private static double scale(double value, double factor) {
        return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(factor)).doubleValue();
    }

    private ThresholdProposal propose(String detectorId, int sampleSize, double factor, String reason) {
        double current = currentThreshold(detectorId);
        return new ThresholdProposal(detectorId, current, scale(current, factor), reason, sampleSize,
                clock.instant());
    }

    private double currentThreshold(String detectorId) {
        return switch (detectorId) {
            case "loop-fingerprint" -> config.loopFingerprintSteps();
            case "artifact-stagnation" -> config.artifactStagnationSteps();
            case "budget-burn" -> config.budgetBurnRatio();
            case "no-progress" -> config.minProgressWindowRatio();
            default -> 1.0d;
        };
    }

    private PlaybookCandidate playbook(Episode episode, Intervention.Steer steer) {
        return new PlaybookCandidate(
                "pb-" + digest(episode.taskId() + '|' + steer.detectorId()),
                "Recovered from " + steer.detectorId(),
                steer.reason(),
                List.of("detect " + steer.detectorId(), "steer the worker with the evidence",
                        "re-verify acceptance"),
                List.of(episode.taskId()),
                clock.instant());
    }

    private static String describe(VerificationResult verification) {
        if (verification == null) {
            return "no verification";
        }
        if (verification instanceof VerificationResult.Reject reject) {
            return "missing " + reject.missing();
        }
        if (verification instanceof VerificationResult.Unverifiable unverifiable) {
            return "unverifiable: " + unverifiable.reason();
        }
        return "accepted";
    }

    private static String digest(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(12);
            for (int i = 0; i < 6 && i < hash.length; i++) {
                builder.append(String.format(Locale.ROOT, "%02x", hash[i]));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    /**
     * One finished episode.
     *
     * @param taskId task identifier
     * @param interventions interventions applied during the task
     * @param verification final verification outcome
     * @param isAccepted whether the task was accepted
     * @param duration wall-clock duration
     * @since 0.1.17
     */
    public record Episode(String taskId, List<InterventionRecord> interventions,
            VerificationResult verification, boolean isAccepted, Duration duration) {

        public Episode {
            if (taskId == null || taskId.isBlank()) {
                throw new IllegalArgumentException("taskId must not be blank");
            }
            interventions = interventions == null ? List.of() : List.copyOf(interventions);
            duration = duration == null ? Duration.ZERO : duration;
        }
    }

    /**
     * Retrospection output.
     *
     * @param playbooks playbook candidates
     * @param thresholdProposals threshold proposals
     * @param policyCandidates policy suggestions
     * @param generatedAt generation time
     */
    public record RetroReport(List<PlaybookCandidate> playbooks, List<ThresholdProposal> thresholdProposals,
            List<String> policyCandidates, Instant generatedAt) {

        public RetroReport {
            playbooks = playbooks == null ? List.of() : List.copyOf(playbooks);
            thresholdProposals = thresholdProposals == null ? List.of() : List.copyOf(thresholdProposals);
            policyCandidates = policyCandidates == null ? List.of() : List.copyOf(policyCandidates);
            generatedAt = generatedAt == null ? Instant.now() : generatedAt;
        }
    }
}

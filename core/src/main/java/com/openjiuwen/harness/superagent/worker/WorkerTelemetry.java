/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-worker progress telemetry gathered by the observation rail.
 *
 * <p>Counters are cheap and monotonic; the sentinel reads snapshots and never
 * mutates them.</p>
 *
 * @since 0.1.17
 */
public final class WorkerTelemetry {
    private static final int MAX_WRITTEN_PATHS = 256;

    private final String workerId;
    private final AtomicInteger steps = new AtomicInteger();
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final AtomicInteger modelErrors = new AtomicInteger();
    private final AtomicInteger consecutiveModelErrors = new AtomicInteger();
    private final AtomicInteger repeatedFingerprints = new AtomicInteger();
    private final AtomicInteger artifacts = new AtomicInteger();
    private final AtomicInteger stepsAtLastArtifact = new AtomicInteger();
    private final Set<String> writtenPaths = ConcurrentHashMap.newKeySet();

    private volatile Instant lastActivityAt = Instant.now();
    private volatile Instant lastMilestoneAt = Instant.now();
    private final Instant startedAt = Instant.now();
    private volatile String lastFingerprint;

    public WorkerTelemetry(String workerId) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        this.workerId = workerId;
    }

    /**
     * Record one loop iteration.
     */
    public void recordStep() {
        steps.incrementAndGet();
        lastActivityAt = Instant.now();
    }

    /**
     * Record one tool invocation.
     *
     * @param fingerprint stable hash of tool name and arguments
     */
    public void recordToolCall(String fingerprint) {
        toolCalls.incrementAndGet();
        lastActivityAt = Instant.now();
        String previous = lastFingerprint;
        if (fingerprint != null && fingerprint.equals(previous)) {
            repeatedFingerprints.incrementAndGet();
        } else {
            repeatedFingerprints.set(0);
        }
        lastFingerprint = fingerprint;
    }

    /**
     * Record a new artifact; resets the artifact-stagnation baseline.
     */
    public void recordArtifact() {
        artifacts.incrementAndGet();
        stepsAtLastArtifact.set(steps.get());
        lastActivityAt = Instant.now();
    }

    /**
     * Record a path the worker wrote.
     *
     * @param path normalized path, ignored when blank
     */
    public void recordWrittenPath(String path) {
        if (path == null || path.isBlank() || writtenPaths.size() >= MAX_WRITTEN_PATHS) {
            return;
        }
        writtenPaths.add(path.strip());
    }

    /**
     * Paths written so far, bounded to avoid unbounded growth.
     *
     * @return a copy of the normalized paths written by this worker
     */
    public List<String> writtenPaths() {
        return new ArrayList<>(writtenPaths);
    }

    /**
     * Record a model-side failure.
     */
    public void recordModelError() {
        modelErrors.incrementAndGet();
        consecutiveModelErrors.incrementAndGet();
        lastActivityAt = Instant.now();
    }

    /**
     * Record a successful model call; clears the consecutive error count.
     */
    public void recordModelSuccess() {
        consecutiveModelErrors.set(0);
    }

    /**
     * Record that a milestone was reached; resets the stagnation baseline.
     */
    public void recordMilestone() {
        lastMilestoneAt = Instant.now();
        lastActivityAt = Instant.now();
    }

    public String workerId() {
        return workerId;
    }

    /**
     * Immutable snapshot for the sentinel and host UIs.
     *
     * @return an immutable point-in-time snapshot of this worker's telemetry
     */
    public Snapshot snapshot() {
        int currentSteps = steps.get();
        return new Snapshot(workerId, currentSteps, toolCalls.get(), modelErrors.get(),
                consecutiveModelErrors.get(), repeatedFingerprints.get(), artifacts.get(),
                Math.max(0, currentSteps - stepsAtLastArtifact.get()),
                lastActivityAt, lastMilestoneAt, startedAt, writtenPaths());
    }

    /** Telemetry snapshot. */
    public record Snapshot(String workerId, int steps, int toolCalls, int modelErrors,
        int consecutiveModelErrors, int repeatedFingerprints, int artifacts,
        int stepsSinceLastArtifact, Instant lastActivityAt, Instant lastMilestoneAt,
        Instant startedAt, List<String> writtenPaths) {
    }
}

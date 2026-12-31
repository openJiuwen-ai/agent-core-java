/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.project;

import com.openjiuwen.harness.subagent_runtime.SubagentRuntimeConfig;
import com.openjiuwen.harness.subagent_runtime.SubagentSessionManager;
import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-instance projector registry plugged into the runtime core's projection seam.
 *
 * <p>Python's session manager keeps one {@code ActivityProjector} and one
 * {@code TranscriptProjector} per subagent instance. Java keeps the runtime core free of projection
 * rules, so those projectors live here and this class adapts them to
 * {@link SubagentSessionManager.TurnProjectors}: the manager calls the seam with a subagent id and
 * this registry routes to the matching projector, creating it on first use.</p>
 *
 * <p>Instances are only added on demand and are dropped when the instance leaves the index, so the
 * registry never grows beyond the subagents the control saw.</p>
 *
 * @since 0.1.19
 */
public final class SubagentTurnProjectors implements SubagentSessionManager.TurnProjectors {

    private final SubagentRuntimeConfig config;
    private final String parentSessionId;
    private final boolean withActivities;
    private final boolean withTranscript;

    private final Map<String, ActivityProjector> activityProjectors = new ConcurrentHashMap<>();
    private final Map<String, TranscriptProjector> transcriptProjectors = new ConcurrentHashMap<>();

    /**
     * Creates the registry.
     *
     * @param config runtime configuration driving truncation, throttle and queue bounds
     * @param parentSessionId owning parent session id stamped on transcript messages
     * @param withActivities whether activity projection is enabled
     * @param withTranscript whether transcript projection is enabled
     */
    public SubagentTurnProjectors(SubagentRuntimeConfig config, String parentSessionId,
            boolean withActivities, boolean withTranscript) {
        this.config = config == null ? SubagentRuntimeConfig.defaults() : config;
        this.parentSessionId = parentSessionId == null ? "" : parentSessionId;
        this.withActivities = withActivities;
        this.withTranscript = withTranscript;
    }

    /**
     * Returns the activity projector of one instance, creating it on first use.
     *
     * @param subagentId instance id
     * @return projector for that instance
     */
    public ActivityProjector activityProjector(String subagentId) {
        return activityProjectors.computeIfAbsent(subagentId, id -> new ActivityProjector(id, config));
    }

    /**
     * Returns the transcript projector of one instance, creating it on first use.
     *
     * @param subagentId instance id
     * @return projector for that instance
     */
    public TranscriptProjector transcriptProjector(String subagentId) {
        return transcriptProjectors.computeIfAbsent(subagentId, id -> new TranscriptProjector(id, parentSessionId));
    }

    /**
     * Drops the projectors of an instance that left the index.
     *
     * @param subagentId instance id
     */
    public void forget(String subagentId) {
        if (subagentId == null) {
            return;
        }
        activityProjectors.remove(subagentId);
        transcriptProjectors.remove(subagentId);
    }

    // ---------------------------------------------------------------- seam

    @Override
    public void beginTurn(String subagentId, String taskId, String query) {
        if (withActivities) {
            activityProjector(subagentId).resetForTurn(taskId);
        }
    }

    @Override
    public List<SubagentActivity> projectActivities(String subagentId, String taskId, Object chunk) {
        if (!withActivities) {
            return List.of();
        }
        return activityProjector(subagentId).project(chunk, taskId);
    }

    @Override
    public List<SubagentActivity> flushActivities(String subagentId, String taskId) {
        if (!withActivities) {
            return List.of();
        }
        List<SubagentActivity> flushed = activityProjector(subagentId).flushPending(taskId);
        return flushed.isEmpty() ? List.of() : new ArrayList<>(flushed);
    }

    @Override
    public SubagentMessage beginTranscript(String subagentId, String taskId, String query) {
        if (!withTranscript) {
            return null;
        }
        return transcriptProjector(subagentId).beginTurn(taskId, query);
    }

    @Override
    public SubagentMessage projectTranscript(String subagentId, String taskId, Object chunk) {
        if (!withTranscript) {
            return null;
        }
        return transcriptProjector(subagentId).project(chunk, taskId).orElse(null);
    }

    @Override
    public SubagentMessage endTranscript(String subagentId, String taskId, TurnOutputAggregator aggregator) {
        if (!withTranscript) {
            return null;
        }
        return transcriptProjector(subagentId).endTurn(taskId, aggregator);
    }
}

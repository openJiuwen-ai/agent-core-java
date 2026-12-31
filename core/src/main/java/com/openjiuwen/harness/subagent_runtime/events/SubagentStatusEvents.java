/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.events;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * External status view of a subagent instance and its emission to the parent session stream.
 *
 * <p>Mirrors {@code openjiuwen/harness/subagent_runtime/status_events.py} field by field.</p>
 *
 * @since 0.1.19
 */
public final class SubagentStatusEvents {

    /** Event type of a subagent status update. */
    public static final String SUBAGENT_UPDATED_EVENT_TYPE = "subagent_updated";

    /** Close reasons that all collapse to the external {@code parent_ended} reason. */
    private static final Set<String> PARENT_ENDED_CLOSE_REASONS = Set.of(
            "parent_ended",
            "stream_cancelled",
            "aborted",
            "rail_uninit",
            "spawn_failed",
            "test_cleanup"
    );

    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_IDLE = "idle";
    private static final String STATUS_CLOSED = "closed";

    private static final String OUTCOME_COMPLETED = "completed";
    private static final String OUTCOME_CANCELLED = "cancelled";
    private static final String OUTCOME_FAILED = "failed";

    private static final String LIFECYCLE_LIVE = "live";
    private static final String LIFECYCLE_CLOSED = "closed";

    private static final String REASON_MANUAL = "manual";
    private static final String REASON_EVICTED = "evicted";
    private static final String REASON_PARENT_ENDED = "parent_ended";
    private static final String DEFAULT_ERROR_CODE = "ERROR";

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentStatusEvents.class);

    private SubagentStatusEvents() {
    }

    /**
     * Maps an internal status to the persisted turn outcome.
     *
     * @param status internal status
     * @return {@code completed}/{@code cancelled}/{@code failed}, or {@code null}
     */
    public static String resolveTurnOutcome(SubagentStatus status) {
        SubagentStatusKind kind = status == null ? null : status.kind();
        if (kind == SubagentStatusKind.COMPLETED) {
            return OUTCOME_COMPLETED;
        }
        if (kind == SubagentStatusKind.INTERRUPTED) {
            return OUTCOME_CANCELLED;
        }
        if (kind == SubagentStatusKind.ERRORED) {
            return OUTCOME_FAILED;
        }
        return null;
    }

    /**
     * Maps an internal status to the external view fields.
     *
     * @param status internal status, may be {@code null}
     * @return mutable view map with {@code status}, {@code turn_outcome}, {@code closed_reason} and
     *         {@code error}
     */
    public static Map<String, Object> mapStatusToView(SubagentStatus status) {
        SubagentStatusKind kind = status == null ? null : status.kind();
        Map<String, Object> view = new LinkedHashMap<>();
        if (kind == SubagentStatusKind.PENDING_INIT || kind == SubagentStatusKind.RUNNING) {
            view.put("status", STATUS_RUNNING);
            view.put("turn_outcome", null);
            view.put("closed_reason", null);
            view.put("error", null);
            return view;
        }
        if (kind == SubagentStatusKind.COMPLETED) {
            view.put("status", STATUS_IDLE);
            view.put("turn_outcome", OUTCOME_COMPLETED);
            view.put("closed_reason", null);
            view.put("error", null);
            return view;
        }
        if (kind == SubagentStatusKind.INTERRUPTED) {
            view.put("status", STATUS_IDLE);
            view.put("turn_outcome", OUTCOME_CANCELLED);
            view.put("closed_reason", null);
            view.put("error", null);
            return view;
        }
        if (kind == SubagentStatusKind.ERRORED) {
            String code = status.errorCode() == null || status.errorCode().isBlank()
                    ? DEFAULT_ERROR_CODE : status.errorCode();
            String message = status.message() == null || status.message().isBlank()
                    ? code : status.message();
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", code);
            error.put("message", message);
            view.put("status", STATUS_IDLE);
            view.put("turn_outcome", OUTCOME_FAILED);
            view.put("closed_reason", null);
            view.put("error", error);
            return view;
        }
        if (kind == SubagentStatusKind.CLOSED) {
            String reason = status.closeReason() == null || status.closeReason().isBlank()
                    ? REASON_MANUAL : status.closeReason();
            view.put("status", STATUS_CLOSED);
            view.put("turn_outcome", null);
            view.put("closed_reason", normalizeCloseReason(reason));
            view.put("error", null);
            return view;
        }
        if (kind == SubagentStatusKind.NOT_FOUND) {
            view.put("status", STATUS_CLOSED);
            view.put("turn_outcome", null);
            view.put("closed_reason", REASON_MANUAL);
            view.put("error", null);
            return view;
        }
        view.put("status", STATUS_RUNNING);
        view.put("turn_outcome", null);
        view.put("closed_reason", null);
        view.put("error", null);
        return view;
    }

    /**
     * Reports whether a status ends a turn and therefore must be archived and emitted.
     *
     * @param status internal status
     * @return {@code true} for {@code COMPLETED}/{@code INTERRUPTED}/{@code ERRORED}/{@code CLOSED}
     */
    public static boolean isTurnFinished(SubagentStatus status) {
        SubagentStatusKind kind = status == null ? null : status.kind();
        return kind == SubagentStatusKind.COMPLETED
                || kind == SubagentStatusKind.INTERRUPTED
                || kind == SubagentStatusKind.ERRORED
                || kind == SubagentStatusKind.CLOSED;
    }

    /**
     * Reports whether the instance is shut down, not merely idle.
     *
     * @param status internal status
     * @return {@code true} for {@code CLOSED}/{@code NOT_FOUND}
     */
    public static boolean isInstanceClosed(SubagentStatus status) {
        SubagentStatusKind kind = status == null ? null : status.kind();
        return kind == SubagentStatusKind.CLOSED || kind == SubagentStatusKind.NOT_FOUND;
    }

    /**
     * Builds the external status payload.
     *
     * @param subagentId subagent id
     * @param subagentType subagent type
     * @param displayName display name
     * @param role role
     * @param parentSessionId owning parent session id
     * @param taskDescription truncated task description
     * @param createdAtMs creation wall-clock time
     * @param updatedAtMs last update wall-clock time
     * @param closedAtMs close wall-clock time, emitted only when the view is closed
     * @param status internal status
     * @param revision status revision
     * @return mutable payload map
     */
    public static Map<String, Object> buildUpdatedPayload(String subagentId, String subagentType,
            String displayName, String role, String parentSessionId, String taskDescription,
            double createdAtMs, double updatedAtMs, Double closedAtMs, SubagentStatus status,
            int revision) {
        Map<String, Object> view = mapStatusToView(status);
        Object externalStatus = view.get("status");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subagent_id", subagentId);
        payload.put("sub_session_id", subagentId);
        payload.put("parent_session_id", parentSessionId);
        payload.put("subagent_type", subagentType);
        payload.put("display_name", displayName);
        payload.put("role", role);
        payload.put("task_description", taskDescription);
        payload.put("status", externalStatus);
        payload.put("turn_outcome", view.get("turn_outcome"));
        payload.put("closed_at", STATUS_CLOSED.equals(externalStatus) ? closedAtMs : null);
        payload.put("closed_reason", view.get("closed_reason"));
        payload.put("error", view.get("error"));
        payload.put("created_at", createdAtMs);
        payload.put("updated_at", updatedAtMs);
        payload.put("revision", revision);
        payload.putAll(lifecycleFields(externalStatus));
        return payload;
    }

    /**
     * Writes one subagent status update to the parent session stream.
     *
     * @param session parent session, ignored when {@code null}
     * @param projection external status payload
     */
    public static void emitUpdated(AgentSessionApi session, Map<String, Object> projection) {
        if (session == null || projection == null) {
            return;
        }
        try {
            session.writeStream(new OutputSchema(SUBAGENT_UPDATED_EVENT_TYPE, 0,
                    Map.of("subagent_updated", projection)));
        } catch (Exception e) {
            LOGGER.warn("[SubagentStatusEvents] emit failed: {}", e.toString());
        }
    }

    /**
     * Normalizes a close reason to the published vocabulary.
     *
     * @param reason raw close reason
     * @return {@code manual}, {@code evicted} or {@code parent_ended}
     */
    public static String normalizeCloseReason(String reason) {
        if (REASON_MANUAL.equals(reason)) {
            return REASON_MANUAL;
        }
        if (REASON_EVICTED.equals(reason)) {
            return REASON_EVICTED;
        }
        return PARENT_ENDED_CLOSE_REASONS.contains(reason) ? REASON_PARENT_ENDED : REASON_PARENT_ENDED;
    }

    private static Map<String, Object> lifecycleFields(Object externalStatus) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (STATUS_CLOSED.equals(externalStatus)) {
            fields.put("lifecycle", LIFECYCLE_CLOSED);
            fields.put("can_send_input", false);
            fields.put("needs_resume", true);
            return fields;
        }
        if (STATUS_IDLE.equals(externalStatus)) {
            fields.put("lifecycle", LIFECYCLE_LIVE);
            fields.put("can_send_input", true);
            fields.put("needs_resume", false);
            return fields;
        }
        fields.put("lifecycle", LIFECYCLE_LIVE);
        fields.put("can_send_input", false);
        fields.put("needs_resume", false);
        return fields;
    }
}

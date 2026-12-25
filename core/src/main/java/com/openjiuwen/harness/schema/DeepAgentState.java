/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.schema;

import com.openjiuwen.harness.schema.task.TaskPlan;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-invoke mutable DeepAgent state.
 *
 * <p>Mirrors Python's {@code DeepAgentState} in
 * {@code openjiuwen/harness/schema/state.py}.</p>
 */
public final class DeepAgentState {

    public static final String SESSION_STATE_KEY = "deepagent";
    public static final String SESSION_RUNTIME_ATTR = "_deepagent_runtime_state";

    private int iteration;
    private TaskPlan taskPlan;
    private Map<String, Object> stopConditionState;
    private final List<String> pendingFollowUps;
    private final List<String> pendingFollowUpOrigins;
    private PlanModeState planMode;
    private String lastPolledFollowUpOrigin;

    public DeepAgentState() {
        this(0, null, null, List.of(), new PlanModeState());
    }

    public DeepAgentState(
            int iteration,
            TaskPlan taskPlan,
            Map<String, Object> stopConditionState,
            List<String> pendingFollowUps,
            PlanModeState planMode
    ) {
        this.iteration = iteration;
        this.taskPlan = taskPlan;
        this.stopConditionState = stopConditionState == null ? null : new LinkedHashMap<>(stopConditionState);
        this.pendingFollowUps = pendingFollowUps == null ? new ArrayList<>() : new ArrayList<>(pendingFollowUps);
        this.pendingFollowUpOrigins = new ArrayList<>();
        for (int index = 0; index < this.pendingFollowUps.size(); index++) {
            this.pendingFollowUpOrigins.add(null);
        }
        this.planMode = planMode == null ? new PlanModeState() : planMode;
    }

    public int getIteration() {
        return iteration;
    }

    public void setIteration(int iteration) {
        this.iteration = iteration;
    }

    public TaskPlan getTaskPlan() {
        return taskPlan;
    }

    public void setTaskPlan(TaskPlan taskPlan) {
        this.taskPlan = taskPlan;
    }

    public Map<String, Object> getStopConditionState() {
        return stopConditionState == null ? null : new LinkedHashMap<>(stopConditionState);
    }

    public void setStopConditionState(Map<String, Object> stopConditionState) {
        this.stopConditionState = stopConditionState == null ? null : new LinkedHashMap<>(stopConditionState);
    }

    public List<String> getPendingFollowUps() {
        return new ArrayList<>(pendingFollowUps);
    }

    public void addPendingFollowUps(List<String> followUps) {
        if (followUps == null) {
            return;
        }
        for (String followUp : followUps) {
            if (followUp != null && !followUp.isBlank()) {
                pendingFollowUps.add(followUp);
                pendingFollowUpOrigins.add(null);
            }
        }
    }

    /**
     * Adds pending follow-ups together with parallel origin tags.
     *
     * @param followUps follow-up texts
     * @param origins origin values parallel to {@code followUps}; missing entries become {@code null}
     */
    public void addPendingFollowUps(List<String> followUps, List<String> origins) {
        if (followUps == null) {
            return;
        }
        for (int index = 0; index < followUps.size(); index++) {
            String followUp = followUps.get(index);
            if (followUp != null && !followUp.isBlank()) {
                pendingFollowUps.add(followUp);
                String origin = origins != null && index < origins.size() ? origins.get(index) : null;
                pendingFollowUpOrigins.add(origin);
            }
        }
    }

    public boolean hasPendingFollowUps() {
        return !pendingFollowUps.isEmpty();
    }

    public String pollPendingFollowUp() {
        String next = pendingFollowUps.isEmpty() ? null : pendingFollowUps.remove(0);
        if (next != null) {
            lastPolledFollowUpOrigin = pendingFollowUpOrigins.isEmpty() ? null : pendingFollowUpOrigins.remove(0);
        }
        return next;
    }

    /**
     * Returns the origin tag of the most recently polled follow-up.
     *
     * @return origin constant, or {@code null} for genuine user input
     */
    public String getLastPolledFollowUpOrigin() {
        return lastPolledFollowUpOrigin;
    }

    public PlanModeState getPlanMode() {
        return planMode;
    }

    public void setPlanMode(PlanModeState planMode) {
        this.planMode = planMode == null ? new PlanModeState() : planMode;
    }

    public Map<String, Object> toSessionMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("iteration", iteration);
        map.put("task_plan", taskPlan == null ? null : taskPlan.toMap());
        map.put("stop_condition_state", stopConditionState == null ? null : new LinkedHashMap<>(stopConditionState));
        map.put("pending_follow_ups", new ArrayList<>(pendingFollowUps));
        if (!pendingFollowUpOrigins.isEmpty()) {
            map.put("pending_follow_up_origins", new ArrayList<>(pendingFollowUpOrigins));
        }
        map.put("plan_mode", planMode.toMap());
        return map;
    }

    public static DeepAgentState fromSessionMap(Map<String, Object> data) {
        if (data == null || data.isEmpty()) {
            return new DeepAgentState();
        }
        TaskPlan plan = null;
        Object rawPlan = data.get("task_plan");
        if (rawPlan instanceof Map<?, ?> map) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                normalized.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            plan = TaskPlan.fromMap(normalized);
        }
        Map<String, Object> stopState = null;
        Object rawStopState = data.get("stop_condition_state");
        if (rawStopState instanceof Map<?, ?> map) {
            stopState = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                stopState.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        List<String> followUps = new ArrayList<>();
        Object rawFollowUps = data.get("pending_follow_ups");
        if (rawFollowUps instanceof Iterable<?> values) {
            for (Object value : values) {
                followUps.add(String.valueOf(value));
            }
        }
        PlanModeState modeState = PlanModeState.fromMap(castMap(data.get("plan_mode")));
        DeepAgentState restored = new DeepAgentState(
                intValue(data.get("iteration"), 0),
                plan,
                stopState,
                followUps,
                modeState
        );
        Object rawOrigins = data.get("pending_follow_up_origins");
        if (rawOrigins instanceof Iterable<?> values) {
            List<String> origins = new ArrayList<>();
            for (Object value : values) {
                origins.add(value == null ? null : String.valueOf(value));
            }
            restored.pendingFollowUpOrigins.clear();
            for (int index = 0; index < restored.pendingFollowUps.size(); index++) {
                restored.pendingFollowUpOrigins.add(index < origins.size() ? origins.get(index) : null);
            }
        }
        return restored;
    }

    private static Map<String, Object> castMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            normalized.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return normalized;
    }

    private static int intValue(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}

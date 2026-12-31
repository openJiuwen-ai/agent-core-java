/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.project;

import com.openjiuwen.core.common.security.JsonUtils;
import com.openjiuwen.harness.subagent_runtime.ChunkViews;
import com.openjiuwen.harness.subagent_runtime.SubagentRuntimeConfig;
import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Projects subagent stream chunks into bounded activity milestones.
 *
 * <p>Mirrors {@code ActivityProjector} in
 * {@code openjiuwen/harness/subagent_runtime/activity.py}, including its truncation and throttle
 * rules. Two Java specific details differ from the Python source and are deliberate (see the design
 * document §3.7): the Java stream emits {@code tool_output} where Python emits {@code tool_result},
 * so both chunk types are treated as the same milestone; and tool arguments arrive as a rendered
 * string in Java, so a JSON object string is expanded the same way a map is.</p>
 *
 * <p>One instance belongs to one subagent instance and is used from the turn thread only.</p>
 *
 * @since 0.1.19
 */
public final class ActivityProjector {

    private static final String CHUNK_LLM_REASONING = "llm_reasoning";
    private static final String CHUNK_TOOL_CALL = "tool_call";
    private static final String CHUNK_TOOL_RESULT = "tool_result";
    private static final String CHUNK_TOOL_OUTPUT = "tool_output";
    private static final String CHUNK_ERROR = "error";

    /** Chunks that close the current thinking phase. */
    private static final Set<String> PHASE_BOUNDARY_KINDS = Set.of(
            CHUNK_TOOL_CALL, CHUNK_TOOL_RESULT, CHUNK_TOOL_OUTPUT, CHUNK_ERROR);

    private static final String KIND_THINKING = "thinking";
    private static final String KIND_TRUNCATED = "truncated";
    private static final String KIND_TOOL_CALL = "tool_call";
    private static final String KIND_TOOL_RESULT = "tool_result";
    private static final String KIND_ERROR = "error";

    private static final String SUMMARY_TRUNCATED = "activity stream truncated for this turn";
    private static final String DEFAULT_TOOL_NAME = "tool";
    private static final String DEFAULT_ERROR_SUMMARY = "subagent error";
    private static final String TODO_WRITE_TOOL = "todo_write";
    private static final Set<String> FAILED_STATUSES = Set.of("error", "failed", "failure");

    /**
     * Fast gate for "this looks like a JSON object": only such text is parsed, so a plain
     * {@code k=v} argument string is never handed to the JSON reader.
     */
    private static final char JSON_OBJECT_OPEN = '{';

    /** Sentinel returned by the tolerant JSON helpers when parsing fails. */
    private static final Object UNPARSEABLE = new Object();

    private final String subagentId;
    private final SubagentRuntimeConfig config;
    private final StringBuilder thinkingBuffer = new StringBuilder();

    private int seq;
    private int turnCount;
    private boolean truncated;
    private double lastThinkingEmitMs;
    private String currentTaskId = "";
    private int phaseId;
    private boolean phaseOpen;

    /**
     * Creates a projector for one subagent instance.
     *
     * @param subagentId instance id stamped on every projected activity
     * @param config runtime configuration, defaults when {@code null}
     */
    public ActivityProjector(String subagentId, SubagentRuntimeConfig config) {
        this.subagentId = subagentId == null ? "" : subagentId;
        this.config = config == null ? SubagentRuntimeConfig.defaults() : config;
    }

    /**
     * Resets the per-turn projection state.
     *
     * <p>The phase id is deliberately not reset: phase ids stay unique across turns.</p>
     *
     * @param taskId task id of the new turn
     */
    public void resetForTurn(String taskId) {
        this.currentTaskId = taskId == null ? "" : taskId;
        this.turnCount = 0;
        this.truncated = false;
        this.thinkingBuffer.setLength(0);
        this.lastThinkingEmitMs = 0.0d;
        this.phaseOpen = false;
    }

    /**
     * Returns the current thinking phase id.
     *
     * @return phase id, incremented on every new reasoning phase
     */
    public int phaseId() {
        return phaseId;
    }

    /**
     * Maps one stream chunk to the activities it produces, in emit order.
     *
     * @param chunk streamed chunk
     * @param taskId task id of the current turn
     * @return projected activities, empty when the chunk yields none
     */
    public List<SubagentActivity> project(Object chunk, String taskId) {
        String effectiveTaskId = taskId == null ? "" : taskId;
        if (!effectiveTaskId.isEmpty() && !effectiveTaskId.equals(currentTaskId)) {
            resetForTurn(effectiveTaskId);
        }
        String chunkType = ChunkViews.typeOf(chunk);
        Map<String, Object> payload = ChunkViews.payloadOf(chunk);
        if (CHUNK_LLM_REASONING.equals(chunkType)) {
            return projectReasoning(payload, effectiveTaskId);
        }
        if (chunkType == null || !PHASE_BOUNDARY_KINDS.contains(chunkType)) {
            return List.of();
        }
        return projectBoundary(chunkType, payload, effectiveTaskId);
    }

    /**
     * Emits the thinking tail still buffered when a turn ends.
     *
     * @param taskId task id of the turn, the last projected task id when blank
     * @return the tail activity, empty when nothing was buffered
     */
    public List<SubagentActivity> flushPending(String taskId) {
        String effectiveTaskId = taskId == null || taskId.isEmpty() ? currentTaskId : taskId;
        SubagentActivity tail = flushThinking(effectiveTaskId);
        phaseOpen = false;
        return tail == null ? List.of() : List.of(tail);
    }

    // ---------------------------------------------------------------- projection

    private List<SubagentActivity> projectReasoning(Map<String, Object> payload, String taskId) {
        if (truncated) {
            return List.of();
        }
        Object content = payload.get("content");
        if (!(content instanceof String text) || text.isEmpty()) {
            return List.of();
        }
        SubagentActivity marker = enterTruncated(taskId);
        if (marker != null) {
            return List.of(marker);
        }
        if (!phaseOpen) {
            phaseId++;
            phaseOpen = true;
        }
        thinkingBuffer.append(text);

        double nowMs = nowMs();
        boolean bufferFull = thinkingBuffer.length() >= config.activityTextMaxLen();
        boolean throttleElapsed = (nowMs - lastThinkingEmitMs) >= config.activityThrottleMs();
        if (!bufferFull && !throttleElapsed) {
            return List.of();
        }
        return List.of(emitThinking(taskId, nowMs));
    }

    private List<SubagentActivity> projectBoundary(String chunkType, Map<String, Object> payload, String taskId) {
        List<SubagentActivity> activities = new ArrayList<>(2);
        SubagentActivity tail = flushThinking(taskId);
        if (tail != null) {
            activities.add(tail);
        }
        phaseOpen = false;

        SubagentActivity marker = enterTruncated(taskId);
        if (marker != null) {
            activities.add(marker);
            return activities;
        }
        if (CHUNK_TOOL_CALL.equals(chunkType)) {
            activities.add(emit(projectToolCall(payload, taskId)));
        } else if (CHUNK_TOOL_RESULT.equals(chunkType) || CHUNK_TOOL_OUTPUT.equals(chunkType)) {
            activities.add(emit(projectToolResult(payload, taskId)));
        } else {
            activities.add(emit(projectError(payload, taskId)));
        }
        return activities;
    }

    private SubagentActivity enterTruncated(String taskId) {
        int maxPerTurn = config.activityQueueSize();
        if (truncated || turnCount < maxPerTurn) {
            return null;
        }
        truncated = true;
        return make(KIND_TRUNCATED, taskId, SUMMARY_TRUNCATED, null, null, null,
                Integer.valueOf(turnCount - maxPerTurn + 1), null);
    }

    private SubagentActivity emit(SubagentActivity activity) {
        turnCount++;
        return activity;
    }

    private int nextSeq() {
        seq++;
        return seq;
    }

    private SubagentActivity make(String kind, String taskId, String summary, String toolName,
            String toolCallId, Boolean ok, Integer dropped, List<Map<String, String>> todoSnapshot) {
        return SubagentActivity.builder()
                .subagentId(subagentId)
                .taskId(taskId == null ? "" : taskId)
                .seq(nextSeq())
                .kind(kind)
                .summary(ChunkViews.truncate(summary == null ? "" : summary, config.activityTextMaxLen()))
                .toolName(toolName)
                .toolCallId(toolCallId)
                .ok(ok)
                .atMs(nowMs())
                .dropped(dropped)
                .phaseId(phaseId)
                .todoSnapshot(todoSnapshot)
                .build();
    }

    private SubagentActivity projectToolCall(Map<String, Object> payload, String taskId) {
        Map<String, Object> info = toolInfo(payload);
        String toolName = toolNameOf(info);
        String toolCallId = ChunkViews.pickStr(info, "tool_call_id", "toolCallId");
        String argText = argumentText(info);
        String summary = argText.isEmpty() ? toolName : toolName + "(" + argText + ")";
        return make(KIND_TOOL_CALL, taskId, summary, toolName, toolCallId, null, null, null);
    }

    private SubagentActivity projectToolResult(Map<String, Object> payload, String taskId) {
        Map<String, Object> info = toolInfo(payload);
        String toolName = toolNameOf(info);
        String toolCallId = ChunkViews.pickStr(info, "tool_call_id", "toolCallId");
        Boolean ok = deriveOk(info);
        String summary = firstNonBlank(ChunkViews.pickStr(info, "summary"),
                ChunkViews.pickStr(info, "rendered_result"),
                ChunkViews.pickStr(info, "result"),
                toolName);
        List<Map<String, String>> todoSnapshot = null;
        if (TODO_WRITE_TOOL.equals(toolName)) {
            String rendered = firstNonBlank(ChunkViews.pickStr(info, "rendered_result"),
                    ChunkViews.pickStr(info, "result"), null);
            todoSnapshot = parseTodoSnapshot(rendered);
        }
        return make(KIND_TOOL_RESULT, taskId, summary, toolName, toolCallId, ok, null, todoSnapshot);
    }

    private SubagentActivity projectError(Map<String, Object> payload, String taskId) {
        String summary = ChunkViews.pickStr(payload, "error", "message");
        return make(KIND_ERROR, taskId, summary == null ? DEFAULT_ERROR_SUMMARY : summary, null, null, null,
                null, null);
    }

    private SubagentActivity emitThinking(String taskId, double nowMs) {
        String summary = thinkingBuffer.toString();
        thinkingBuffer.setLength(0);
        lastThinkingEmitMs = nowMs;
        return emit(make(KIND_THINKING, taskId, summary, null, null, null, null, null));
    }

    private SubagentActivity flushThinking(String taskId) {
        if (thinkingBuffer.length() == 0) {
            return null;
        }
        if (truncated) {
            thinkingBuffer.setLength(0);
            return null;
        }
        return emitThinking(taskId, nowMs());
    }

    // ---------------------------------------------------------------- shared helpers

    /**
     * Extracts the tool payload nested under {@code tool_call} or {@code tool_result}.
     *
     * <p>Shared with {@link TranscriptProjector}, mirroring the Python module import.</p>
     *
     * @param payload chunk payload
     * @return nested tool info, or the payload itself when nothing is nested
     */
    static Map<String, Object> toolInfo(Map<String, Object> payload) {
        Object candidate = isTruthy(payload.get("tool_call")) ? payload.get("tool_call")
                : (isTruthy(payload.get("tool_result")) ? payload.get("tool_result") : payload);
        return candidate instanceof Map<?, ?> map ? stringKeyed(map) : Map.of();
    }

    /**
     * Renders tool arguments into the one line summary suffix.
     *
     * @param info tool info map
     * @return {@code k=v, k=v} for a map or a JSON object string, otherwise the stripped text
     */
    static String argumentText(Map<String, Object> info) {
        Object arguments = firstTruthy(info.get("arguments"), info.get("args"), info.get("input"));
        if (arguments instanceof Map<?, ?> map) {
            return joinArguments(map);
        }
        if (arguments == null) {
            return "";
        }
        String text = String.valueOf(arguments).strip();
        if (text.isEmpty()) {
            return "";
        }
        if (text.charAt(0) == JSON_OBJECT_OPEN) {
            Object parsed = JsonUtils.safeJsonLoads(text, UNPARSEABLE);
            if (parsed instanceof Map<?, ?> map) {
                return joinArguments(map);
            }
        }
        return text;
    }

    /**
     * Derives the success flag of a tool result.
     *
     * <p>Order: an explicit {@code success} flag, then the inverted {@code is_error}, then the
     * {@code status} name.</p>
     *
     * @param info tool info map
     * @return derived flag, or {@code null} when the payload carries no signal
     */
    static Boolean deriveOk(Map<String, Object> info) {
        Object success = info.get("success");
        if (success != null) {
            return success instanceof Boolean flag ? flag : null;
        }
        if (info.containsKey("is_error")) {
            return !isTruthy(info.get("is_error"));
        }
        Object status = info.get("status");
        if (status != null) {
            return !FAILED_STATUSES.contains(String.valueOf(status).toLowerCase(Locale.ROOT));
        }
        return null;
    }

    /**
     * Reports whether a value is truthy in the Python sense.
     *
     * @param value any value
     * @return {@code false} for {@code null}, false booleans, zero numbers and empty containers
     */
    static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence text) {
            return text.length() > 0;
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    static Map<String, Object> stringKeyed(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    // ---------------------------------------------------------------- private helpers

    private static String toolNameOf(Map<String, Object> info) {
        String name = ChunkViews.pickStr(info, "tool_name", "name");
        return name == null ? DEFAULT_TOOL_NAME : name;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static Object firstTruthy(Object... values) {
        for (Object value : values) {
            if (isTruthy(value)) {
                return value;
            }
        }
        return null;
    }

    private static String joinArguments(Map<?, ?> arguments) {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<?, ?> entry : arguments.entrySet()) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return builder.toString();
    }

    private static List<Map<String, String>> parseTodoSnapshot(String rendered) {
        if (rendered == null || rendered.isBlank()) {
            return null;
        }
        String text = rendered.strip();
        if (text.isEmpty() || text.charAt(0) != JSON_OBJECT_OPEN) {
            return null;
        }
        Object parsed = JsonUtils.safeJsonLoads(text, UNPARSEABLE);
        if (!(parsed instanceof Map<?, ?> map)) {
            return null;
        }
        Object todos = map.get("todos");
        if (!(todos instanceof List<?> list)) {
            return null;
        }
        List<Map<String, String>> snapshot = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            Map<String, String> row = new LinkedHashMap<>();
            for (Map.Entry<?, ?> pair : entry.entrySet()) {
                row.put(String.valueOf(pair.getKey()),
                        pair.getValue() == null ? "" : String.valueOf(pair.getValue()));
            }
            snapshot.add(row);
        }
        return snapshot;
    }

    private static double nowMs() {
        return (double) System.currentTimeMillis();
    }
}

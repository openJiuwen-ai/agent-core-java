/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.project;

import com.openjiuwen.core.common.security.JsonUtils;
import com.openjiuwen.harness.subagent_runtime.ChunkViews;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Projects subagent stream chunks into full-fidelity transcript messages.
 *
 * <p>Mirrors {@code TranscriptProjector} in
 * {@code openjiuwen/harness/subagent_runtime/transcript.py}. Every message carries the reasoning
 * accumulated since the last phase boundary, so a rendered transcript shows what the model thought
 * before each tool call and before the final answer.</p>
 *
 * <p>Like the activity projector, Java receives tool results as {@code tool_output} while Python
 * emits {@code tool_result}; both chunk types are projected to the same {@code chat.tool_result}
 * message.</p>
 *
 * <p>One instance belongs to one subagent instance and is used from the turn thread only.</p>
 *
 * @since 0.1.19
 */
public final class TranscriptProjector {

    private static final String CHUNK_LLM_REASONING = "llm_reasoning";
    private static final String CHUNK_TOOL_CALL = "tool_call";
    private static final String CHUNK_TOOL_RESULT = "tool_result";
    private static final String CHUNK_TOOL_OUTPUT = "tool_output";
    private static final String CHUNK_ERROR = "error";

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";
    private static final String EVENT_CHAT_TOOL_CALL = "chat.tool_call";
    private static final String EVENT_CHAT_TOOL_RESULT = "chat.tool_result";
    private static final String EVENT_CHAT_FINAL = "chat.final";
    private static final String EVENT_CHAT_ERROR = "chat.error";

    private static final String DEFAULT_TOOL_NAME = "tool";
    private static final String DEFAULT_ERROR_SUMMARY = "subagent error";
    private static final String KEY_TOOL_CALL = "tool_call";
    private static final String KEY_TOOL_RESULT = "tool_result";

    private final String subagentId;
    private final String parentSessionId;
    private final StringBuilder reasoningParts = new StringBuilder();

    private int seq;
    private String currentTaskId = "";
    private int phaseId;
    private boolean phaseOpen;
    private boolean sawReasoning;

    /**
     * Creates a projector for one subagent instance.
     *
     * @param subagentId instance id stamped on every message
     * @param parentSessionId owning parent session id stamped on every message
     */
    public TranscriptProjector(String subagentId, String parentSessionId) {
        this.subagentId = subagentId == null ? "" : subagentId;
        this.parentSessionId = parentSessionId == null ? "" : parentSessionId;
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
        this.reasoningParts.setLength(0);
        this.phaseOpen = false;
        this.sawReasoning = false;
    }

    /**
     * Returns the current reasoning phase id.
     *
     * @return phase id, incremented on every new reasoning phase
     */
    public int phaseId() {
        return phaseId;
    }

    /**
     * Opens the transcript of a turn with the user query.
     *
     * @param taskId task id of the turn
     * @param userQuery user query of the turn
     * @return user message, {@code role=user} and an empty event type
     */
    public SubagentMessage beginTurn(String taskId, String userQuery) {
        String effectiveTaskId = taskId == null ? "" : taskId;
        if (!effectiveTaskId.equals(currentTaskId)) {
            resetForTurn(effectiveTaskId);
        }
        return make(effectiveTaskId, ROLE_USER, "", userQuery == null ? "" : userQuery,
                null, null, null, null, null);
    }

    /**
     * Projects one stream chunk into a transcript message.
     *
     * @param chunk streamed chunk
     * @param taskId task id of the current turn
     * @return message, empty when the chunk yields none
     */
    public Optional<SubagentMessage> project(Object chunk, String taskId) {
        String effectiveTaskId = taskId == null ? "" : taskId;
        if (!effectiveTaskId.isEmpty() && !effectiveTaskId.equals(currentTaskId)) {
            resetForTurn(effectiveTaskId);
        }
        String chunkType = ChunkViews.typeOf(chunk);
        Map<String, Object> payload = ChunkViews.payloadOf(chunk);
        if (CHUNK_TOOL_CALL.equals(chunkType)) {
            return Optional.of(projectToolCall(payload, effectiveTaskId));
        }
        if (CHUNK_TOOL_RESULT.equals(chunkType) || CHUNK_TOOL_OUTPUT.equals(chunkType)) {
            return Optional.of(projectToolResult(payload, effectiveTaskId));
        }
        if (CHUNK_LLM_REASONING.equals(chunkType)) {
            accumulateReasoning(payload);
            return Optional.empty();
        }
        if (CHUNK_ERROR.equals(chunkType)) {
            return Optional.of(projectError(payload, effectiveTaskId));
        }
        return Optional.empty();
    }

    /**
     * Closes the transcript of a turn with the aggregated output.
     *
     * @param taskId task id of the turn
     * @param aggregator turn output aggregator, treated as empty when {@code null}
     * @return {@code chat.final}, or {@code chat.error} when the turn declared an error
     */
    public SubagentMessage endTurn(String taskId, TurnOutputAggregator aggregator) {
        TurnOutputAggregator effective = aggregator == null ? new TurnOutputAggregator() : aggregator;
        String reasoning = takePhaseReasoning();
        if (reasoning == null && !sawReasoning) {
            String fallback = effective.reasoningText() == null ? "" : effective.reasoningText().strip();
            reasoning = fallback.isEmpty() ? null : fallback;
        }
        String output = effective.output() == null ? "" : effective.output();
        if (effective.isError()) {
            return make(taskId, ROLE_ASSISTANT, EVENT_CHAT_ERROR,
                    output.isEmpty() ? DEFAULT_ERROR_SUMMARY : output, reasoning, null, null, null, null);
        }
        return make(taskId, ROLE_ASSISTANT, EVENT_CHAT_FINAL, output, reasoning, null, null, null, null);
    }

    // ---------------------------------------------------------------- projection

    private void accumulateReasoning(Map<String, Object> payload) {
        Object content = payload.get("content");
        if (!(content instanceof String text) || text.isEmpty()) {
            return;
        }
        if (!phaseOpen) {
            phaseId++;
            phaseOpen = true;
        }
        sawReasoning = true;
        reasoningParts.append(text);
    }

    private String takePhaseReasoning() {
        String text = reasoningParts.toString().strip();
        reasoningParts.setLength(0);
        phaseOpen = false;
        return text.isEmpty() ? null : text;
    }

    private SubagentMessage projectToolCall(Map<String, Object> payload, String taskId) {
        Map<String, Object> info = ActivityProjector.toolInfo(payload);
        String toolName = toolNameOf(info);
        String toolCallId = ChunkViews.pickStr(info, "tool_call_id", "toolCallId");
        String argText = ActivityProjector.argumentText(info);
        String content = argText.isEmpty() ? toolName : toolName + "(" + argText + ")";
        return make(taskId, ROLE_ASSISTANT, EVENT_CHAT_TOOL_CALL, content, takePhaseReasoning(),
                toolName, toolCallId, null, Map.of(KEY_TOOL_CALL, info));
    }

    private SubagentMessage projectToolResult(Map<String, Object> payload, String taskId) {
        Map<String, Object> info = ActivityProjector.toolInfo(payload);
        String toolName = toolNameOf(info);
        String toolCallId = ChunkViews.pickStr(info, "tool_call_id", "toolCallId");
        Boolean success = ActivityProjector.deriveOk(info);
        String resultText = firstNonBlank(ChunkViews.pickStr(info, "summary"),
                ChunkViews.pickStr(info, "rendered_result"),
                ChunkViews.pickStr(info, "result"));
        if (resultText == null) {
            resultText = info.isEmpty() ? toolName : dumpJson(info, toolName);
        }
        return make(taskId, ROLE_ASSISTANT, EVENT_CHAT_TOOL_RESULT,
                resultText.isEmpty() ? toolName : resultText, takePhaseReasoning(),
                toolName, toolCallId, success, Map.of(KEY_TOOL_RESULT, info));
    }

    private SubagentMessage projectError(Map<String, Object> payload, String taskId) {
        String summary = ChunkViews.pickStr(payload, "error", "message");
        return make(taskId, ROLE_ASSISTANT, EVENT_CHAT_ERROR,
                summary == null ? DEFAULT_ERROR_SUMMARY : summary, takePhaseReasoning(),
                null, null, null, null);
    }

    // ---------------------------------------------------------------- helpers

    private int nextSeq() {
        seq++;
        return seq;
    }

    private SubagentMessage make(String taskId, String role, String eventType, String content,
            String reasoningContent, String toolName, String toolCallId, Boolean success,
            Map<String, Object> extra) {
        Map<String, Object> copiedExtra = extra == null ? null : new LinkedHashMap<>(extra);
        return SubagentMessage.builder()
                .subagentId(subagentId)
                .parentSessionId(parentSessionId)
                .taskId(taskId == null ? "" : taskId)
                .seq(nextSeq())
                .role(role)
                .eventType(eventType)
                .content(content == null ? "" : content)
                .reasoningContent(reasoningContent)
                .toolName(toolName)
                .toolCallId(toolCallId)
                .success(success)
                .extra(copiedExtra)
                .atMs((double) System.currentTimeMillis())
                .phaseId(phaseId)
                .build();
    }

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

    /**
     * Serializes the tool info as a readable tool result.
     *
     * <p>The tolerant overload is deliberate: the non-tolerant {@code safeJsonDumps(obj)} raises
     * on an unserializable payload, and one unreadable tool result must never fail a turn, so the
     * plain tool name is used as the last resort.</p>
     */
    private static String dumpJson(Map<String, Object> info, String fallback) {
        Object dumped = JsonUtils.safeJsonDumps(info, fallback);
        return dumped == null ? fallback : String.valueOf(dumped);
    }
}

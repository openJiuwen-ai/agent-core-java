/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.schema;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Helpers for creating offload messages used by context processors.
 */
public final class OffloadMessages {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final List<String[]> ASSISTANT_FIELD_ALIASES = List.of(
            new String[]{"tool_calls", "toolCalls", "tool_call"},
            new String[]{"usage_metadata", "usageMetadata"},
            new String[]{"finish_reason", "finishReason"},
            new String[]{"parser_content", "parserContent"},
            new String[]{"reasoning_content", "reasoningContent"},
            new String[]{"prompt_token_ids", "promptTokenIds"},
            new String[]{"completion_token_ids", "completionTokenIds"},
            new String[]{"logprobs"},
            new String[]{"response_model", "responseModel"});

    private OffloadMessages() {
    }

    public static BaseMessage createOffloadMessage(String role, String content, String offloadHandle,
                                                   String offloadType) {
        return createOffloadMessage(role, content, offloadHandle, offloadType, Map.of());
    }

    public static BaseMessage createOffloadMessage(String role, String content, String offloadHandle,
                                                   String offloadType, Map<String, Object> kwargs) {
        String safeContent = Objects.requireNonNull(content, "content");
        String safeHandle = Objects.requireNonNull(offloadHandle, "offloadHandle");
        String safeType = Objects.requireNonNull(offloadType, "offloadType");
        Map<String, Object> safeKwargs = new LinkedHashMap<>(kwargs == null ? Map.of() : kwargs);
        safeKwargs.remove("role");
        safeKwargs.remove("content");

        if ("assistant".equals(role)) {
            OffloadAssistantMessage message = new OffloadAssistantMessage(safeContent, safeHandle, safeType);
            applyBaseKwargs(message, safeKwargs);
            applyAssistantKwargs(message, safeKwargs);
            return message;
        }
        if ("tool".equals(role)) {
            String toolCallId = requiredString(safeKwargs.get("tool_call_id"), "tool_call_id");
            OffloadToolMessage message = new OffloadToolMessage(safeContent, safeHandle, safeType, toolCallId);
            applyBaseKwargs(message, safeKwargs);
            return message;
        }
        if ("system".equals(role)) {
            OffloadSystemMessage message = new OffloadSystemMessage(safeContent, safeHandle, safeType);
            applyBaseKwargs(message, safeKwargs);
            return message;
        }
        OffloadUserMessage message = new OffloadUserMessage(safeContent, safeHandle, safeType);
        applyBaseKwargs(message, safeKwargs);
        return message;
    }

    static Map<String, Object> appendOffloadFields(Map<String, Object> result, OffloadMessage message) {
        result.put("offload_type", message.getOffloadType());
        result.put("offload_handle", message.getOffloadHandle());
        return result;
    }

    private static void applyBaseKwargs(BaseMessage message, Map<String, Object> kwargs) {
        if (kwargs.get("name") instanceof String name) {
            message.setName(name);
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        Object rawMetadata = kwargs.get("metadata");
        if (rawMetadata instanceof Map<?, ?> rawMap) {
            rawMap.forEach((key, value) -> metadata.put(String.valueOf(key), value));
        }
        if (!metadata.isEmpty()) {
            message.setMetadata(metadata);
        }
    }

    private static void applyAssistantKwargs(AssistantMessage message, Map<String, Object> kwargs) {
        Object rawToolCalls = rawToolCalls(kwargs);
        if (rawToolCalls instanceof List<?> toolCalls) {
            message.setToolCallsRaw(toolCalls);
        }
        Object rawUsage = firstPresent(kwargs, "usage_metadata", "usageMetadata");
        if (rawUsage instanceof UsageMetadata usageMetadata) {
            message.setUsageMetadata(usageMetadata);
        } else if (rawUsage instanceof Map<?, ?> rawUsageMap) {
            try {
                message.setUsageMetadata(MAPPER.convertValue(rawUsageMap, UsageMetadata.class));
            } catch (IllegalArgumentException ignored) {
                // keep message usable when usage metadata is malformed
            }
        }
        Object responseModel = firstPresent(kwargs, "response_model", "responseModel");
        if (responseModel instanceof String responseModelText) {
            message.setResponseModel(responseModelText);
        }
        Object finishReason = firstPresent(kwargs, "finish_reason", "finishReason");
        if (finishReason instanceof String finishReasonText) {
            message.setFinishReason(finishReasonText);
        }
        if (hasAnyKey(kwargs, "parser_content", "parserContent")) {
            message.setParserContent(firstPresent(kwargs, "parser_content", "parserContent"));
        }
        Object reasoningContent = firstPresent(kwargs, "reasoning_content", "reasoningContent");
        if (reasoningContent instanceof String reasoningContentText) {
            message.setReasoningContent(reasoningContentText);
        }
        List<Integer> promptTokenIds = integerList(firstPresent(kwargs, "prompt_token_ids", "promptTokenIds"));
        if (promptTokenIds != null) {
            message.setPromptTokenIds(promptTokenIds);
        }
        List<Integer> completionTokenIds = integerList(
                firstPresent(kwargs, "completion_token_ids", "completionTokenIds"));
        if (completionTokenIds != null) {
            message.setCompletionTokenIds(completionTokenIds);
        }
        if (kwargs.containsKey("logprobs")) {
            message.setLogprobs(kwargs.get("logprobs"));
        }
    }

    /**
     * Copies assistant-specific fields from {@code map} into offload kwargs.
     *
     * @param kwargs target kwargs map
     * @param source source map (for example a {@code modelDump()} result)
     * @return the same kwargs map for chaining
     */
    public static Map<String, Object> mergeAssistantFields(Map<String, Object> kwargs,
                                                           Map<?, ?> source) {
        if (kwargs == null || source == null) {
            return kwargs;
        }
        for (String[] aliases : ASSISTANT_FIELD_ALIASES) {
            Object value = firstPresent(source, aliases);
            if (value != null) {
                kwargs.putIfAbsent(aliases[0], value);
            }
        }
        return kwargs;
    }

    /**
     * Copies assistant-specific fields from an {@link AssistantMessage} into offload kwargs.
     *
     * @param kwargs target kwargs map
     * @param source source assistant message
     * @return the same kwargs map for chaining
     */
    public static Map<String, Object> mergeAssistantFields(Map<String, Object> kwargs,
                                                           AssistantMessage source) {
        if (kwargs == null || source == null) {
            return kwargs;
        }
        return mergeAssistantFields(kwargs, source.modelDump());
    }

    /**
     * Resolves the raw tool-call payload from a dumped message map, accepting plural
     * {@code tool_calls}/{@code toolCalls} as well as singular {@code tool_call} forms.
     *
     * @param map dumped message map
     * @return list of raw tool calls, or {@code null} when none are present
     */
    public static Object rawToolCalls(Map<?, ?> map) {
        if (map == null) {
            return null;
        }
        Object toolCalls = map.get("tool_calls");
        if (toolCalls == null) {
            toolCalls = map.get("toolCalls");
        }
        if (toolCalls == null) {
            toolCalls = map.get("tool_call");
        }
        if (toolCalls instanceof Map<?, ?>) {
            return List.of(toolCalls);
        }
        return toolCalls;
    }

    private static Object firstPresent(Map<?, ?> dump, String... keys) {
        for (String key : keys) {
            Object value = dump.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static boolean hasAnyKey(Map<?, ?> dump, String... keys) {
        for (String key : keys) {
            if (dump.containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Recreates an offload message from a restored message and its dumped map when the dump
     * carries {@code offload_handle}/{@code offload_type} metadata.
     *
     * @param message restored message carrying the plain content, may be {@code null}
     * @param source  dumped message map, may be {@code null}
     * @return an offload message when the offload fields are valid, otherwise the original message
     */
    public static BaseMessage rebuildOffloadMessage(BaseMessage message, Map<?, ?> source) {
        if (message == null || source == null) {
            return message;
        }
        Object handle = source.get("offload_handle");
        Object type = source.get("offload_type");
        if (!(handle instanceof String offloadHandle) || !(type instanceof String offloadType)
                || offloadHandle.isBlank() || offloadType.isBlank()
                || !(message.getContent() instanceof String content)) {
            return message;
        }
        Map<String, Object> kwargs = new LinkedHashMap<>();
        if (message.getName() != null) {
            kwargs.put("name", message.getName());
        }
        if (message.getMetadata() != null && !message.getMetadata().isEmpty()) {
            kwargs.put("metadata", new LinkedHashMap<>(message.getMetadata()));
        }
        if (message instanceof ToolMessage toolMessage && toolMessage.getToolCallId() != null) {
            kwargs.put("tool_call_id", toolMessage.getToolCallId());
        }
        if (message instanceof AssistantMessage) {
            mergeAssistantFields(kwargs, source);
        }
        try {
            return createOffloadMessage(message.getRole(), content, offloadHandle, offloadType, kwargs);
        } catch (IllegalArgumentException ignored) {
            // Keep the restored plain message when the offload payload is incomplete.
            return message;
        }
    }

    /**
     * Restores assistant-specific fields from a dumped map onto an existing assistant message.
     *
     * @param message target assistant message
     * @param dump    dumped message map
     */
    public static void restoreAssistantFields(AssistantMessage message, Map<?, ?> dump) {
        if (message == null || dump == null) {
            return;
        }
        Object rawToolCalls = rawToolCalls(dump);
        if (rawToolCalls instanceof List<?> toolCalls) {
            message.setToolCallsRaw(toolCalls);
        }
        Object reasoningContent = firstPresent(dump, "reasoning_content", "reasoningContent");
        if (reasoningContent != null) {
            message.setReasoningContent(String.valueOf(reasoningContent));
        }
        Object finishReason = firstPresent(dump, "finish_reason", "finishReason");
        if (finishReason != null) {
            message.setFinishReason(String.valueOf(finishReason));
        }
        Object responseModel = firstPresent(dump, "response_model", "responseModel");
        if (responseModel != null) {
            message.setResponseModel(String.valueOf(responseModel));
        }
        if (hasAnyKey(dump, "parser_content", "parserContent")) {
            message.setParserContent(firstPresent(dump, "parser_content", "parserContent"));
        }
        if (hasAnyKey(dump, "logprobs")) {
            message.setLogprobs(dump.get("logprobs"));
        }
        List<Integer> promptTokenIds = integerList(firstPresent(dump, "prompt_token_ids", "promptTokenIds"));
        if (promptTokenIds != null) {
            message.setPromptTokenIds(promptTokenIds);
        }
        List<Integer> completionTokenIds = integerList(
                firstPresent(dump, "completion_token_ids", "completionTokenIds"));
        if (completionTokenIds != null) {
            message.setCompletionTokenIds(completionTokenIds);
        }
        Object rawUsage = firstPresent(dump, "usage_metadata", "usageMetadata");
        if (rawUsage instanceof UsageMetadata usageMetadata) {
            message.setUsageMetadata(usageMetadata);
        } else if (rawUsage instanceof Map<?, ?> usageMap) {
            try {
                message.setUsageMetadata(MAPPER.convertValue(usageMap, UsageMetadata.class));
            } catch (IllegalArgumentException ignored) {
                // keep message usable when usage metadata is malformed
            }
        }
    }

    private static String requiredString(Object value, String name) {
        if (value instanceof String text) {
            return text;
        }
        throw new IllegalArgumentException(name + " is required");
    }

    private static List<Integer> integerList(Object value) {
        if (!(value instanceof List<?> rawList)) {
            return null;
        }
        List<Integer> result = new ArrayList<>();
        for (Object item : rawList) {
            if (item instanceof Number number) {
                result.add(number.intValue());
            }
        }
        return result;
    }
}

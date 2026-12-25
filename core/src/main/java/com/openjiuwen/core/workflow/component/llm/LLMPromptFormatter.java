/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.workflow.component.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Formats prompts for LLM components, injecting format instructions
 * (markdown / JSON schema) into the last user message.
 * <p>
 * Mirrors Python's {@code openjiuwen.core.workflow.components.llm.llm_comp.LLMPromptFormatter}.
  * Python file: {@code openjiuwen/core/workflow/components/llm/llm_comp.py}.
 */
public final class LLMPromptFormatter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String DEFAULT_MARKDOWN_INSTRUCTION =
            "Please return the answer in markdown format.\n"
            + "- For headings, use number signs (#).\n"
            + "- For list items, start with dashes (-).\n"
            + "- To emphasize text, wrap it with asterisks (*).\n"
            + "- For code or commands, surround them with backticks (`).\n"
            + "- For quoted text, use greater than signs (>).\n"
            + "- For links, wrap the text in square brackets [], followed by the URL in parentheses ().\n"
            + "- For images, use square brackets [] for the alt text, followed by the image URL in parentheses ().\n"
            + "The question is: ${query}.";

    private static final String DEFAULT_JSON_INSTRUCTION =
            "Carefully consider the user's question to ensure your answer is logical and makes sense.\n"
            + "- Make sure your explanation is concise and easy to understand, not verbose.\n"
            + "- Strictly return the answer in valid JSON format only, and "
            + "\"DO NOT ADD ANY COMMENTS BEFORE OR AFTER IT\" to ensure it could be formatted "
            + "as a JSON instance that conforms to the JSON schema below.\n"
            + "Here is the JSON schema: ${json_schema}.\n"
            + "The question is: ${query}.";

    private LLMPromptFormatter() {
    }

    /**
     * Format prompt history with response format instructions.
     *
     * @param history        list of messages
     * @param responseFormat response format config
     * @param outputConfig   output config
     * @return formatted message list
     */
    public static List<BaseMessage> formatPrompt(List<BaseMessage> history,
                                                  Map<String, Object> responseFormat,
                                                  Map<String, Object> outputConfig) {
        String resType = responseFormat.get("type") instanceof String type ? type : null;
        if ("text".equals(resType)) {
            return history;
        }
        Integer lastUserIdx = findLastUserIndex(history);
        if (lastUserIdx == null) {
            return history;
        }
        String query = getContentAsString(history.get(lastUserIdx));
        String prompt = buildFormatPrompt(resType, query, responseFormat, outputConfig);
        if (prompt == null) {
            return history;
        }
        return replaceLastUserContent(history, lastUserIdx, prompt);
    }

    private static String buildFormatPrompt(String resType, String query,
                                            Map<String, Object> responseFormat,
                                            Map<String, Object> outputConfig) {
        if ("markdown".equals(resType)) {
            String instruction = instructionOrDefault(
                    responseFormat, "markdownInstruction", DEFAULT_MARKDOWN_INSTRUCTION);
            return instruction.replace("${query}", query);
        }
        if ("json".equals(resType)) {
            return buildJsonPrompt(query, responseFormat, outputConfig);
        }
        return null;
    }

    private static String buildJsonPrompt(String query, Map<String, Object> responseFormat,
                                          Map<String, Object> outputConfig) {
        Object configType = outputConfig.get("type");
        Map<String, Object> jsonSchema;
        if (configType instanceof String && "object".equals(configType)) {
            jsonSchema = outputConfig;
        } else {
            jsonSchema = SchemaGenerator.generateJsonSchema(outputConfig);
        }
        String instruction = instructionOrDefault(
                responseFormat, "jsonInstruction", DEFAULT_JSON_INSTRUCTION);
        try {
            String schemaStr = MAPPER.writeValueAsString(jsonSchema);
            return instruction.replace("${json_schema}", schemaStr).replace("${query}", query);
        } catch (JsonProcessingException ignored) {
            return instruction.replace("${query}", query);
        }
    }

    private static String instructionOrDefault(Map<String, Object> config, String key,
                                               String defaultValue) {
        Object value = config.get(key);
        return value instanceof String text ? text : defaultValue;
    }

    private static List<BaseMessage> replaceLastUserContent(List<BaseMessage> history,
                                                            int lastUserIdx, String prompt) {
        BaseMessage target = history.get(lastUserIdx);
        Object updatedContent = updatedUserContent(target.getContent(), prompt);
        BaseMessage replacement = copyWithContent(target, updatedContent);
        try {
            history.set(lastUserIdx, replacement);
            return history;
        } catch (UnsupportedOperationException ignored) {
            List<BaseMessage> mutable = new ArrayList<>(history);
            mutable.set(lastUserIdx, replacement);
            return mutable;
        }
    }

    private static Object updatedUserContent(Object originalContent, String prompt) {
        if (!(originalContent instanceof List<?> parts)) {
            return prompt;
        }
        List<Object> merged = new ArrayList<>();
        for (Object part : parts) {
            if (!isTextPart(part)) {
                merged.add(part);
            }
        }
        merged.add(Map.of("type", "text", "text", prompt));
        return merged;
    }

    private static boolean isTextPart(Object part) {
        if (part instanceof String) {
            return true;
        }
        if (!(part instanceof Map<?, ?> map)) {
            return false;
        }
        Object type = map.get("type");
        if ("text".equals(type) || "input_text".equals(type)) {
            return true;
        }
        return type == null && map.get("text") != null && !ContextUtils.hasMediaPart(map);
    }

    private static BaseMessage copyWithContent(BaseMessage target, Object content) {
        if (target instanceof AssistantMessage assistant) {
            return copyAssistant(assistant, content);
        }
        if (target instanceof ToolMessage tool) {
            return copyTool(tool, content);
        }
        if (target instanceof SystemMessage system) {
            return copySystem(system, content);
        }
        if (target instanceof UserMessage user) {
            return copyUser(user, content);
        }
        return BaseMessage.builder()
                .role(target.getRole())
                .name(target.getName())
                .content(content)
                .metadata(target.getMetadata() == null ? null : new LinkedHashMap<>(target.getMetadata()))
                .build();
    }

    private static BaseMessage copyAssistant(AssistantMessage source, Object content) {
        return AssistantMessage.builder()
                .role(source.getRole())
                .name(source.getName())
                .content(content)
                .toolCalls(source.getToolCalls())
                .reasoningContent(source.getReasoningContent())
                .usageMetadata(source.getUsageMetadata())
                .responseModel(source.getResponseModel())
                .finishReason(source.getFinishReason())
                .parserContent(source.getParserContent())
                .promptTokenIds(source.getPromptTokenIds())
                .completionTokenIds(source.getCompletionTokenIds())
                .logprobs(source.getLogprobs())
                .metadata(source.getMetadata() == null ? null : new LinkedHashMap<>(source.getMetadata()))
                .build();
    }

    private static BaseMessage copyTool(ToolMessage source, Object content) {
        return ToolMessage.builder()
                .role(source.getRole())
                .name(source.getName())
                .content(content)
                .toolCallId(source.getToolCallId())
                .metadata(source.getMetadata() == null ? null : new LinkedHashMap<>(source.getMetadata()))
                .build();
    }

    private static BaseMessage copySystem(SystemMessage source, Object content) {
        return SystemMessage.builder()
                .role(source.getRole())
                .name(source.getName())
                .content(content)
                .metadata(source.getMetadata() == null ? null : new LinkedHashMap<>(source.getMetadata()))
                .build();
    }

    private static BaseMessage copyUser(UserMessage source, Object content) {
        return UserMessage.builder()
                .role(source.getRole())
                .name(source.getName())
                .content(content)
                .metadata(source.getMetadata() == null ? null : new LinkedHashMap<>(source.getMetadata()))
                .build();
    }

    private static Integer findLastUserIndex(List<BaseMessage> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (ContextUtils.isRealUserMessage(history.get(i))) {
                return i;
            }
        }
        return null;
    }

    private static String getContentAsString(BaseMessage message) {
        return ContextUtils.extractTextOrFallback(message.getContent());
    }
}

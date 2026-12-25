/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.context;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/**
 * Utility helpers for manipulating and parsing conversation contexts.
 *
 * <p>Mirrors Python's {@code ContextUtils} in
 * {@code openjiuwen/core/context_engine/context/context_utils.py}.</p>
 */
public final class ContextUtils {
    public static final String CONTEXT_MESSAGE_ID_KEY = "context_message_id";
    public static final int DEFAULT_CONTEXT_MAX_TOKENS = 200000;
    public static final String OPENROUTER_MODELS_URL = "https://openrouter.ai/api/v1/models";
    public static final long OPENROUTER_MODEL_CACHE_TTL_SECONDS = 3600L;
    public static final Map<String, Integer> MODEL_DEFAULT_CONTEXT_WINDOW_TOKENS = buildDefaultContextWindowTokens();

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final List<String> MEDIA_WRAPPER_KEYS = List.of(
            "image_url", "video_url", "audio_url", "image", "video", "audio",
            "input_image", "input_video", "input_audio");
    private static final Object OPENROUTER_CACHE_LOCK = new Object();
    private static Map<String, Integer> openRouterModelContextWindowTokens = new LinkedHashMap<>();
    private static long openRouterModelContextWindowTokensFetchedAtNanos;

    private ContextUtils() {
    }

    public static Optional<ModelContextWindow> parseOpenrouterModel(Object model) {
        Map<String, Object> modelMap = asStringObjectMap(model);
        if (modelMap.isEmpty()) {
            return Optional.empty();
        }
        Object modelId = modelMap.get("id");
        Object contextLength = modelMap.get("context_length");
        if (!(modelId instanceof String id) || id.isBlank()) {
            return Optional.empty();
        }
        Integer length = positiveInteger(contextLength);
        if (length == null) {
            return Optional.empty();
        }
        return Optional.of(new ModelContextWindow(id, length));
    }

    public static Map<String, Integer> parseOpenrouterModelContextWindowTokens(List<?> models) {
        Map<String, Integer> fetchedTokens = new LinkedHashMap<>();
        Map<String, Integer> aliasTokens = new LinkedHashMap<>();
        Set<String> ambiguousAliases = new HashSet<>();
        for (Object model : models == null ? List.of() : models) {
            Optional<ModelContextWindow> parsedModel = parseOpenrouterModel(model);
            if (parsedModel.isEmpty()) {
                continue;
            }
            String modelId = parsedModel.get().modelId();
            int contextLength = parsedModel.get().contextLength();
            fetchedTokens.put(modelId, contextLength);
            if (!modelId.contains("/")) {
                continue;
            }
            String alias = modelId.substring(modelId.indexOf('/') + 1);
            if (aliasTokens.containsKey(alias)) {
                ambiguousAliases.add(alias);
            } else {
                aliasTokens.put(alias, contextLength);
            }
        }
        aliasTokens.forEach((alias, contextLength) -> {
            if (!ambiguousAliases.contains(alias)) {
                fetchedTokens.put(alias, contextLength);
            }
        });
        return fetchedTokens;
    }

    public static Map<String, Integer> fetchOpenrouterModelContextWindowTokens(double timeoutSeconds) {
        long now = System.nanoTime();
        synchronized (OPENROUTER_CACHE_LOCK) {
            if (openRouterModelContextWindowTokensFetchedAtNanos != 0
                    && now - openRouterModelContextWindowTokensFetchedAtNanos
                    < Duration.ofSeconds(OPENROUTER_MODEL_CACHE_TTL_SECONDS).toNanos()) {
                return new LinkedHashMap<>(openRouterModelContextWindowTokens);
            }
        }

        synchronized (OPENROUTER_CACHE_LOCK) {
            now = System.nanoTime();
            if (openRouterModelContextWindowTokensFetchedAtNanos != 0
                    && now - openRouterModelContextWindowTokensFetchedAtNanos
                    < Duration.ofSeconds(OPENROUTER_MODEL_CACHE_TTL_SECONDS).toNanos()) {
                return new LinkedHashMap<>(openRouterModelContextWindowTokens);
            }
            try {
                Duration timeout = Duration.ofMillis(Math.max(1L, Math.round(timeoutSeconds * 1000.0d)));
                HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
                HttpRequest request = HttpRequest.newBuilder(URI.create(OPENROUTER_MODELS_URL))
                        .timeout(timeout)
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 400) {
                    throw new IllegalStateException("response status must be < 400");
                }
                Map<String, Object> payload = JSON_MAPPER.readValue(response.body(),
                        new TypeReference<Map<String, Object>>() {
                        });
                Object data = payload.get("data");
                if (!(data instanceof List<?> models)) {
                    throw new IllegalStateException("response data must be a list");
                }
                Map<String, Integer> fetchedTokens = parseOpenrouterModelContextWindowTokens(models);
                if (fetchedTokens.isEmpty()) {
                    throw new IllegalStateException("response does not contain valid model context windows");
                }
                openRouterModelContextWindowTokens = new LinkedHashMap<>(fetchedTokens);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException | java.io.IOException ignored) {
                // Python logs and returns cached or empty values on request/parse failure.
            } finally {
                openRouterModelContextWindowTokensFetchedAtNanos = now;
            }
            return new LinkedHashMap<>(openRouterModelContextWindowTokens);
        }
    }

    public static Map<String, Integer> buildModelContextWindowTokens(Map<String, Integer> modelContextWindowTokens,
                                                                     boolean enableOpenrouterModelContextWindowTokens,
                                                                     double openrouterRequestTimeout) {
        Map<String, Integer> resolvedTokens = new LinkedHashMap<>();
        if (enableOpenrouterModelContextWindowTokens) {
            resolvedTokens.putAll(fetchOpenrouterModelContextWindowTokens(openrouterRequestTimeout));
        }
        if (modelContextWindowTokens != null) {
            resolvedTokens.putAll(modelContextWindowTokens);
        }
        return resolvedTokens;
    }

    public static void validateMessages(Object messages) {
        if (messages instanceof BaseMessage) {
            return;
        }
        if (messages instanceof List<?> list) {
            for (Object message : list) {
                if (!(message instanceof BaseMessage)) {
                    throw invalidMessageError();
                }
            }
            return;
        }
        throw invalidMessageError();
    }

    public static List<BaseMessage> ensureContextMessageIds(List<BaseMessage> messages) {
        List<BaseMessage> ensured = new ArrayList<>(messages == null ? List.of() : messages);
        for (BaseMessage message : ensured) {
            Map<String, Object> metadata = message.getMetadata();
            if (metadata == null) {
                metadata = new LinkedHashMap<>();
                message.setMetadata(metadata);
            }
            Object existingId = metadata.get(CONTEXT_MESSAGE_ID_KEY);
            if (!(existingId instanceof String text) || text.isBlank()) {
                metadata.put(CONTEXT_MESSAGE_ID_KEY, UUID.randomUUID().toString().replace("-", ""));
            }
        }
        return ensured;
    }

    public static void validateAndFixContextWindow(ContextWindow contextWindow) {
        List<BaseMessage> messages = contextWindow.getContextMessages();
        if (messages.isEmpty()) {
            return;
        }
        int firstNonTool = 0;
        while (firstNonTool < messages.size() && messages.get(firstNonTool) instanceof ToolMessage) {
            firstNonTool++;
        }
        if (firstNonTool == messages.size()) {
            contextWindow.setContextMessages(List.of());
            return;
        }
        if (firstNonTool > 0) {
            contextWindow.setContextMessages(messages.subList(firstNonTool, messages.size()));
        }
    }

    /**
     * Returns the last {@code size} messages without splitting tool-call groups.
     *
     * <p>Only applies when a count cut actually happens ({@code messages.size() > size}).
     * If the list already fits in {@code size}, it is returned unchanged — including a
     * lone trailing {@link ToolMessage} — because no mid-group truncation occurred.</p>
     *
     * <p>When a cut would start on orphan {@link ToolMessage}s (owning assistant was
     * dropped), those leading tools are skipped. If the entire cut window is only
     * tools, the result is empty; use {@code ModelContext.peekLastMessage()} for
     * physical-tail control flow.</p>
     *
     * @param messages source messages; {@code null} treated as empty
     * @param size maximum messages to keep; {@code <= 0} yields an empty list
     * @return a new list of at most {@code size} messages
     *
     * @since 0.1.17
     */
    public static List<BaseMessage> alignedTail(List<BaseMessage> messages, int size) {
        if (size <= 0 || messages == null || messages.isEmpty()) {
            return new ArrayList<>();
        }
        if (messages.size() <= size) {
            // No count cut — do not rewrite an intact buffer (e.g. tool-only context).
            return new ArrayList<>(messages);
        }
        int naiveStart = messages.size() - size;
        int start = skipLeadingOrphanToolMessages(messages, naiveStart);
        if (start >= messages.size()) {
            return new ArrayList<>();
        }
        if (start > naiveStart) {
            int dropped = start - naiveStart;
            Loggers.CONTEXT_ENGINE.warning(
                    "context buffer trim dropped {} leading message(s) including tool results"
                            + " to keep tool-call groups intact",
                    dropped);
        }
        return new ArrayList<>(messages.subList(start, messages.size()));
    }

    /**
     * Advances {@code start} past consecutive {@link ToolMessage}s that would be
     * orphans after a count-based cut (owning assistant is not in the kept slice).
     *
     * @param messages full message list
     * @param start candidate start index of the kept suffix
     * @return adjusted start index in {@code [start, messages.size()]}
     */
    static int skipLeadingOrphanToolMessages(List<BaseMessage> messages, int start) {
        int index = Math.max(0, start);
        while (index < messages.size() && messages.get(index) instanceof ToolMessage) {
            index++;
        }
        return index;
    }

    public static int resolveContextMax(String modelName, Integer fallbackContextWindowTokens,
                                        Map<String, Integer> modelContextWindowTokens) {
        if (fallbackContextWindowTokens != null && fallbackContextWindowTokens > 0) {
            return fallbackContextWindowTokens;
        }
        if (modelName != null && !modelName.isBlank()) {
            Integer configuredValue = modelContextWindowTokens == null ? null : modelContextWindowTokens.get(modelName);
            if (configuredValue != null && configuredValue > 0) {
                return configuredValue;
            }
            Integer builtinValue = MODEL_DEFAULT_CONTEXT_WINDOW_TOKENS.get(modelName);
            if (builtinValue != null && builtinValue > 0) {
                return builtinValue;
            }
        }
        return DEFAULT_CONTEXT_MAX_TOKENS;
    }

    public static boolean isCompressionProcessor(Object processor) {
        String processorType = invokeString(processor, "processorType")
                .or(() -> invokeString(processor, "processor_type"))
                .orElse("");
        String moduleName = processor == null ? "" : processor.getClass().getName().toLowerCase();
        String lowerType = processorType.toLowerCase();
        return lowerType.contains("compressor")
                || lowerType.contains("compact")
                || moduleName.contains(".processor.compressor.");
    }

    public static Optional<Integer> findLastAiMessageWithoutToolCall(List<BaseMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return Optional.empty();
        }
        for (int index = messages.size() - 1; index >= 0; index--) {
            BaseMessage message = messages.get(index);
            if ("assistant".equals(message.getRole())
                    && !ContextMessageOrigin.isSynthetic(message)
                    && !hasToolCalls(message)) {
                return Optional.of(index);
            }
        }
        return Optional.empty();
    }

    /**
     * Extracts human-readable text from a message content value.
     *
     * <p>String content is returned as-is; multimodal part lists keep only text parts so image or
     * video base64 payloads never leak into text prompts, summaries or memory extraction. Other
     * values fall back to their string form.</p>
     *
     * @param content message content, may be {@code null}
     * @return extracted text, never {@code null}
     */
    public static String extractTextContent(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof Map<?, ?> map) {
            Object type = map.get("type");
            if (type == null || "text".equals(type) || "input_text".equals(type)) {
                Object text = map.get("text");
                return text == null ? "" : String.valueOf(text);
            }
            // Non-text content parts (image/video/audio or unknown media carriers) carry no
            // human-readable text; never stringify them because that expands base64 payloads.
            return "";
        }
        if (content instanceof List<?> parts) {
            StringBuilder builder = new StringBuilder();
            for (Object part : parts) {
                String text = extractPartText(part);
                if (text.isEmpty()) {
                    continue;
                }
                if (builder.length() > 0) {
                    builder.append('\n');
                }
                builder.append(text);
            }
            return builder.toString();
        }
        return String.valueOf(content);
    }

    private static String extractPartText(Object part) {
        if (part instanceof String value) {
            return value;
        }
        if (!(part instanceof Map<?, ?> map)) {
            return "";
        }
        Object type = map.get("type");
        if (type != null && !"text".equals(type) && !"input_text".equals(type)) {
            return "";
        }
        Object value = map.get("text");
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Extracts text from structured query-like content while rejecting scalar values that should
     * not be coerced to strings.
     *
     * <p>Content block maps and multimodal part lists are reduced to their text parts; structured
     * business maps and lists keep their full string form instead of collapsing to an empty
     * string.</p>
     *
     * @param value candidate query value, may be {@code null}
     * @return extracted text, or an empty string when {@code value} is not text, a list or a map
     */
    public static String extractStructuredText(Object value) {
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof List<?> || value instanceof Map<?, ?>) {
            return extractTextOrFallback(value);
        }
        return "";
    }

    /**
     * Extracts readable text from a message or query value without dropping structured payloads.
     *
     * <p>Content block maps and multimodal part lists only expose text parts so media base64
     * payloads never leak into prompts, summaries or memory. Structured business maps and lists
     * fall back to {@link String#valueOf(Object)} so readable fields are preserved instead of
     * being silently cleared.</p>
     *
     * @param value candidate value, may be {@code null}
     * @return readable text, never {@code null}
     */
    public static String extractTextOrFallback(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Map<?, ?> map) {
            return isContentBlockMap(map) ? extractTextContent(map) : String.valueOf(map);
        }
        if (value instanceof List<?> list) {
            return isContentBlockList(list) ? extractTextContent(list) : String.valueOf(list);
        }
        return String.valueOf(value);
    }

    /**
     * Returns whether {@code list} is a content part list rather than a structured business list.
     *
     * <p>A list qualifies when it contains at least one content block and every other element is
     * either text or another map; mixed text/media lists therefore stay text-only without
     * expanding media base64 payloads.</p>
     *
     * @param list candidate value, may be {@code null}
     * @return {@code true} when {@code list} is a content part list
     */
    public static boolean isContentBlockList(List<?> list) {
        if (list == null || list.isEmpty()) {
            return false;
        }
        boolean hasContentBlock = false;
        for (Object item : list) {
            if (item instanceof String) {
                continue;
            }
            if (item instanceof Map<?, ?> map) {
                if (isContentBlockMap(map)) {
                    hasContentBlock = true;
                }
                continue;
            }
            return false;
        }
        return hasContentBlock;
    }

    /**
     * Returns whether {@code part} is a content part map carrying image, video or audio data.
     *
     * @param part candidate content part, may be {@code null}
     * @return {@code true} for media content part maps
     */
    public static boolean hasMediaPart(Object part) {
        if (!(part instanceof Map<?, ?> map)) {
            return false;
        }
        if (isMediaContentType(map.get("type"))) {
            return true;
        }
        if (isMediaDataUrl(map.get("url"))) {
            return true;
        }
        for (String key : MEDIA_WRAPPER_KEYS) {
            Object nested = map.get(key);
            if (nested instanceof Map<?, ?> nestedMap && isMediaDataUrl(nestedMap.get("url"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMediaDataUrl(Object value) {
        return value instanceof String text && (text.startsWith("data:image/")
                || text.startsWith("data:video/") || text.startsWith("data:audio/"));
    }

    /**
     * Returns whether any element of {@code parts} is a media content part.
     *
     * @param parts content parts, may be {@code null}
     * @return {@code true} when at least one part carries image, video or audio data
     */
    public static boolean hasMediaParts(List<?> parts) {
        if (parts == null) {
            return false;
        }
        for (Object part : parts) {
            if (hasMediaPart(part)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether a content map is a text or media part (including bare maps carrying only a
     * {@code text} field).
     *
     * @param map content map, may be {@code null}
     * @return {@code true} for text or media content maps
     */
    public static boolean isTextOrMediaMap(Map<?, ?> map) {
        if (map == null) {
            return false;
        }
        Object type = map.get("type");
        if (type == null) {
            if (!(map.get("text") instanceof String)) {
                return false;
            }
            for (Object key : map.keySet()) {
                if ("text".equals(key)) {
                    continue;
                }
                if ("type".equals(key) && map.get("type") == null) {
                    continue;
                }
                return false;
            }
            return true;
        }
        return hasMediaPart(map) || "text".equals(type) || "input_text".equals(type);
    }

    /**
     * Returns whether {@code map} is a genuine text or media content block rather than a
     * business map that merely carries a {@code text} key.
     *
     * <p>Media payloads are accepted as content blocks. Text content blocks must only contain
     * {@code type}/{@code text} fields so that structured business maps keep all their fields.</p>
     *
     * @param map candidate value, may be {@code null}
     * @return {@code true} when {@code map} is a text or media content block
     */
    public static boolean isContentBlockMap(Map<?, ?> map) {
        if (map == null || map.isEmpty()) {
            return false;
        }
        if (hasMediaPart(map)) {
            return true;
        }
        Object type = map.get("type");
        if (type != null && !"text".equals(type) && !"input_text".equals(type)) {
            return false;
        }
        if (!(map.get("text") instanceof String)) {
            return false;
        }
        for (Object key : map.keySet()) {
            if (!"type".equals(key) && !"text".equals(key)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns whether a map is explicitly typed as a text or media content part.
     *
     * @param map candidate content map, may be {@code null}
     * @return {@code true} when {@code type} is a known text or media part type
     */
    public static boolean isContentPart(Map<?, ?> map) {
        if (map == null) {
            return false;
        }
        Object type = map.get("type");
        return type != null && (isMediaContentType(type) || "text".equals(type) || "input_text".equals(type));
    }

    /**
     * Returns whether {@code message} is genuine user input rather than a runtime-injected
     * {@code role=user} message (steering, multimodal tool result, compression memory block, ...).
     *
     * <p>An explicit {@code metadata["message_origin"]} marker wins. Messages without a marker
     * (histories persisted before origin tagging) fall back to a conservative whitelist of known
     * internal names and prefixes; multimodal content is never guessed from its shape.</p>
     *
     * @param message message to classify, may be {@code null}
     * @return {@code true} only for genuine user input
     */
    public static boolean isRealUserMessage(BaseMessage message) {
        if (message == null || !"user".equals(message.getRole())) {
            return false;
        }
        String origin = ContextMessageOrigin.origin(message);
        if (origin != null) {
            return ContextMessageOrigin.REAL_USER.equals(origin);
        }
        if (ContextMessageOrigin.MULTIMODAL_SKILL_MESSAGE_NAME.equals(message.getName())) {
            return false;
        }
        if (message.getContent() instanceof String text) {
            for (String prefix : ContextMessageOrigin.LEGACY_SYNTHETIC_PREFIXES) {
                if (text.startsWith(prefix)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Classifies a {@code role=user} message payload (for example a dumped map or event frame) as
     * runtime-injected rather than genuine user input.
     *
     * @param name        message name, may be {@code null}
     * @param metadata    message metadata map, may be {@code null}
     * @param contentText extracted message text, may be {@code null}
     * @return {@code true} when the payload carries a synthetic origin marker, legacy prefix or skill name
     */
    public static boolean isSyntheticUserPayload(Object name, Object metadata, String contentText) {
        if (ContextMessageOrigin.MULTIMODAL_SKILL_MESSAGE_NAME.equals(String.valueOf(name))) {
            return true;
        }
        if (metadata instanceof Map<?, ?> metadataMap) {
            Object origin = metadataMap.get(ContextMessageOrigin.METADATA_KEY);
            if (origin != null) {
                return !ContextMessageOrigin.REAL_USER.equals(String.valueOf(origin));
            }
        }
        if (contentText != null) {
            for (String prefix : ContextMessageOrigin.LEGACY_SYNTHETIC_PREFIXES) {
                if (contentText.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Map-based overload of {@link #isSyntheticUserMessage(BaseMessage)} for dumped or event messages.
     *
     * @param message message map, may be {@code null}
     * @return {@code true} when the map represents a runtime-injected {@code role=user} message
     */
    public static boolean isSyntheticUserMap(Map<?, ?> message) {
        if (message == null || !"user".equals(String.valueOf(message.get("role")))) {
            return false;
        }
        return isSyntheticUserPayload(message.get("name"), message.get("metadata"),
                extractTextContent(message.get("content")));
    }

    /**
     * Returns whether a {@link BaseMessage} is a runtime-injected {@code role=user} message.
     *
     * @param message message to classify, may be {@code null}
     * @return {@code true} when {@code message} is a runtime-injected {@code role=user} message
     */
    public static boolean isSyntheticUserMessage(BaseMessage message) {
        return message != null && "user".equals(message.getRole()) && !isRealUserMessage(message);
    }

    /**
     * Returns whether {@code message} is runtime-injected context instead of a genuine dialogue turn.
     *
     * <p>Synthetic user messages and assistant messages carrying a non-real origin marker are both
     * treated as context.</p>
     *
     * @param message message to classify, may be {@code null}
     * @return {@code true} for synthetic user messages and synthetic assistant messages
     */
    public static boolean isSyntheticHistoryMessage(BaseMessage message) {
        if (message == null) {
            return false;
        }
        return isSyntheticUserMessage(message)
                || ("assistant".equals(message.getRole()) && ContextMessageOrigin.isSynthetic(message));
    }

    /**
     * Finds the index of the latest genuine user message.
     *
     * @param messages conversation messages, may be {@code null}
     * @return index of the last message satisfying {@link #isRealUserMessage(BaseMessage)}
     */
    public static OptionalInt findLastRealUserMessageIndex(List<BaseMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return OptionalInt.empty();
        }
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (isRealUserMessage(messages.get(index))) {
                return OptionalInt.of(index);
            }
        }
        return OptionalInt.empty();
    }

    public static List<BaseMessage> replaceMessages(List<BaseMessage> messages, List<BaseMessage> targetMessages,
                                                    int startIndex, int endIndex) {
        if (startIndex < 0 || endIndex >= messages.size() || startIndex > endIndex) {
            throw new IndexOutOfBoundsException("Invalid start/end index");
        }
        List<BaseMessage> result = new ArrayList<>(messages.size() - (endIndex - startIndex + 1)
                + targetMessages.size());
        result.addAll(messages.subList(0, startIndex));
        result.addAll(targetMessages);
        result.addAll(messages.subList(endIndex + 1, messages.size()));
        return result;
    }

    public static String formatReloadedMessages(String offloadHandle, List<BaseMessage> messages) {
        StringBuilder formattedContent = new StringBuilder("reload messages with handle=")
                .append(offloadHandle)
                .append(":\n");
        for (int index = 0; index < messages.size(); index++) {
            formattedContent.append("message ").append(index + 1).append(": ")
                    .append(writeJson(messages.get(index).modelDump()));
            if (index != messages.size() - 1) {
                formattedContent.append('\n');
            }
        }
        return formattedContent.toString();
    }

    public static List<DialogueRound> findAllDialogueRound(List<BaseMessage> messages) {
        List<DialogueRound> rounds = new ArrayList<>();
        int index = messages.size() - 1;
        while (index >= 0) {
            Integer assistantIndex = null;
            int roundEnd = index;
            while (index >= 0) {
                BaseMessage candidate = messages.get(index);
                if ("assistant".equals(candidate.getRole())
                        && !ContextMessageOrigin.isSynthetic(candidate)) {
                    break;
                }
                index--;
            }
            if (index >= 0) {
                BaseMessage message = messages.get(index);
                if (!hasToolCalls(message)) {
                    assistantIndex = index;
                }
                index--;
            } else {
                index = roundEnd;
            }
            while (index >= 0 && !isRealUserMessage(messages.get(index))) {
                index--;
            }
            if (index < 0) {
                break;
            }
            int foundUserIndex = index;
            int userIndex = findContiguousUserGroupStart(messages, foundUserIndex);
            if (rounds.isEmpty()) {
                for (int lastRoundIndex = messages.size() - 1; lastRoundIndex > foundUserIndex; lastRoundIndex--) {
                    if (isRealUserMessage(messages.get(lastRoundIndex))) {
                        rounds.add(new DialogueRound(findContiguousUserGroupStart(messages, lastRoundIndex), null));
                        break;
                    }
                }
            }
            rounds.add(new DialogueRound(userIndex, assistantIndex));
            index = userIndex - 1;
        }
        return rounds;
    }

    /**
     * Finds the first message to retain when a dialogue window exceeds its round limit.
     *
     * @param messages context history, including any prefix before the first user message
     * @param roundLimit positive number of dialogue rounds to retain
     * @return the first retained user index, or {@code -1} when no trimming is needed
     * @throws IllegalArgumentException when {@code roundLimit} is not positive
     */
    public static int findLastNDialogueRound(List<BaseMessage> messages, int roundLimit) {
        if (roundLimit <= 0) {
            throw new IllegalArgumentException("roundLimit must be positive");
        }
        List<DialogueRound> rounds = findAllDialogueRound(messages);
        if (rounds.size() <= roundLimit) {
            return -1;
        }
        return rounds.get(roundLimit - 1).userIndex();
    }

    public static boolean toolCallMatchesId(Object toolCall, String toolCallId) {
        String id = extractToolCallId(toolCall);
        return toolCallId != null && toolCallId.equals(id);
    }

    /**
     * Extracts the identifier of a single tool call entry (flat object or map).
     *
     * @param toolCall tool call object, may be {@code null}
     * @return tool call id, or {@code null} when absent
     */
    public static String extractToolCallId(Object toolCall) {
        if (toolCall instanceof ToolCall call) {
            return call.getId();
        }
        if (toolCall instanceof Map<?, ?> map) {
            return Optional.ofNullable(map.get("id")).map(String::valueOf).orElse(null);
        }
        return readProperty(toolCall, "id").map(String::valueOf).orElse(null);
    }

    public static Optional<String> extractToolName(Object toolCall) {
        if (toolCall instanceof ToolCall call) {
            return optionalText(call.getName());
        }
        if (toolCall instanceof Map<?, ?> map) {
            Object function = map.get("function");
            if (function instanceof Map<?, ?> functionMap) {
                Optional<String> functionName = optionalText(functionMap.get("name"));
                if (functionName.isPresent()) {
                    return functionName;
                }
            }
            return optionalText(map.get("name"));
        }
        Optional<Object> function = readProperty(toolCall, "function");
        if (function.isPresent()) {
            Optional<String> functionName = readProperty(function.get(), "name").flatMap(ContextUtils::optionalText);
            if (functionName.isPresent()) {
                return functionName;
            }
        }
        return readProperty(toolCall, "name").flatMap(ContextUtils::optionalText);
    }

    public static Optional<Object> resolveToolCallFromMessage(BaseMessage message, List<BaseMessage> contextMessages) {
        if (!(message instanceof ToolMessage toolMessage)) {
            return Optional.empty();
        }
        String toolCallId = toolMessage.getToolCallId();
        if (toolCallId == null || toolCallId.isBlank()) {
            return Optional.empty();
        }
        for (int index = contextMessages.size() - 1; index >= 0; index--) {
            BaseMessage contextMessage = contextMessages.get(index);
            for (Object toolCall : toolCallCandidates(contextMessage)) {
                if (toolCallMatchesId(toolCall, toolCallId)) {
                    return Optional.of(toolCall);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Extracts tool call ids from both plural {@code tool_calls} and singular {@code tool_call} forms.
     *
     * @param message message to inspect
     * @return non-blank tool call ids in declaration order
     */
    public static List<String> extractToolCallIds(BaseMessage message) {
        List<String> ids = new ArrayList<>();
        for (Object candidate : toolCallCandidates(message)) {
            String id = extractToolCallId(candidate);
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * Returns raw tool call entries from both plural {@code tool_calls} and singular {@code tool_call}
     * forms, normalized as {@link ToolCall} instances or maps.
     *
     * @param message message to inspect, may be {@code null}
     * @return tool call candidates in declaration order, never {@code null}
     */
    public static List<Object> extractToolCalls(BaseMessage message) {
        return message == null ? List.of() : toolCallCandidates(message);
    }

    /**
     * Extracts non-blank tool names from both plural and singular tool call forms.
     *
     * @param message message to inspect, may be {@code null}
     * @return tool names in declaration order, never {@code null}
     */
    public static List<String> extractToolCallNames(BaseMessage message) {
        List<String> names = new ArrayList<>();
        for (Object candidate : extractToolCalls(message)) {
            extractToolName(candidate).ifPresent(names::add);
        }
        return names;
    }

    /**
     * Extracts the raw arguments text of a tool call object (supporting flat and nested {@code function} shapes).
     *
     * @param toolCall tool call object, may be {@code null}
     * @return arguments text when available
     */
    public static Optional<String> extractToolArguments(Object toolCall) {
        Optional<Object> direct = readProperty(toolCall, "arguments");
        if (direct.isPresent()) {
            return Optional.of(String.valueOf(direct.get()));
        }
        if (toolCall instanceof Map<?, ?> map) {
            Object function = map.get("function");
            if (function instanceof Map<?, ?> functionMap && functionMap.get("arguments") != null) {
                return Optional.of(String.valueOf(functionMap.get("arguments")));
            }
            if (map.get("arguments") != null) {
                return Optional.of(String.valueOf(map.get("arguments")));
            }
        }
        Optional<Object> function = readProperty(toolCall, "function");
        if (function.isPresent()) {
            return readProperty(function.get(), "arguments").map(String::valueOf);
        }
        return Optional.empty();
    }

    private static List<Object> toolCallCandidates(BaseMessage message) {
        List<Object> candidates = new ArrayList<>();
        if (message instanceof AssistantMessage assistantMessage && assistantMessage.getToolCalls() != null) {
            candidates.addAll(assistantMessage.getToolCalls());
        }
        Object singular = readProperty(message, "tool_call").orElse(null);
        if (singular == null) {
            Map<String, Object> metadata = message == null ? null : message.getMetadata();
            singular = metadata == null ? null : metadata.get("tool_call");
        }
        if (singular != null) {
            addToolCallCandidates(candidates, singular);
        }
        return candidates;
    }

    private static void addToolCallCandidates(List<Object> candidates, Object singular) {
        if (singular instanceof List<?> list) {
            for (Object call : list) {
                addToolCallCandidate(candidates, call);
            }
            return;
        }
        addToolCallCandidate(candidates, singular);
    }

    private static void addToolCallCandidate(List<Object> candidates, Object candidate) {
        String candidateId = extractToolCallId(candidate);
        if (candidateId != null && !candidateId.isBlank()) {
            for (Object existing : candidates) {
                if (candidateId.equals(extractToolCallId(existing))) {
                    return;
                }
            }
            candidates.add(candidate);
            return;
        }
        if (!candidates.contains(candidate)) {
            candidates.add(candidate);
        }
    }

    public static Optional<String> resolveToolNameFromMessage(BaseMessage message, List<BaseMessage> contextMessages) {
        return resolveToolCallFromMessage(message, contextMessages).flatMap(ContextUtils::extractToolName);
    }

    public static int estimateTokens(Object content) {
        if (content instanceof String text) {
            return Math.max(text.length() / 3, 1);
        }
        try {
            return Math.max(JSON_MAPPER.writeValueAsString(content).length() / 3, 1);
        } catch (JsonProcessingException ex) {
            return Math.max(String.valueOf(content).length() / 3, 1);
        }
    }

    public static int estimateMessageTokens(BaseMessage message) {
        return estimateTokens(message == null ? "" : message.getContent());
    }

    static void clearOpenrouterCacheForTest() {
        synchronized (OPENROUTER_CACHE_LOCK) {
            openRouterModelContextWindowTokens = new LinkedHashMap<>();
            openRouterModelContextWindowTokensFetchedAtNanos = 0L;
        }
    }

    private static RuntimeException invalidMessageError() {
        return ErrorHelper.buildError(StatusCode.CONTEXT_MESSAGE_INVALID,
                "error_msg", "messages should be a BaseMessage or a list of BaseMessage");
    }

    private static Integer positiveInteger(Object value) {
        if (value instanceof Number number) {
            int intValue = number.intValue();
            return intValue > 0 && number.doubleValue() == intValue ? intValue : null;
        }
        return null;
    }

    private static int findContiguousUserGroupStart(List<BaseMessage> messages, int userIndex) {
        int index = userIndex;
        while (index - 1 >= 0 && isRealUserMessage(messages.get(index - 1))) {
            index--;
        }
        return index;
    }

    /**
     * Returns whether the message carries tool calls in either supported form.
     *
     * @param message message to inspect, may be {@code null}
     * @return {@code true} when {@code message} carries tool calls in the plural {@code tool_calls}
     * form or the singular {@code tool_call} form
     */
    public static boolean hasToolCalls(BaseMessage message) {
        if (message instanceof AssistantMessage assistantMessage
                && assistantMessage.getToolCalls() != null
                && !assistantMessage.getToolCalls().isEmpty()) {
            return true;
        }
        return hasSingularToolCallProperty(message);
    }

    private static boolean isMediaContentType(Object type) {
        return "image_url".equals(type) || "video_url".equals(type) || "audio_url".equals(type)
                || "image".equals(type) || "input_image".equals(type) || "video".equals(type)
                || "input_video".equals(type) || "audio".equals(type) || "input_audio".equals(type);
    }

    private static boolean hasSingularToolCallProperty(BaseMessage message) {
        if (message == null) {
            return false;
        }
        Optional<Object> directValue = readProperty(message, "tool_call");
        if (directValue.isPresent()) {
            Object value = directValue.get();
            if (value instanceof List<?> list) {
                return !list.isEmpty();
            }
            return true;
        }
        return message.getMetadata() != null && message.getMetadata().containsKey("tool_call")
                && message.getMetadata().get("tool_call") != null;
    }

    private static Optional<String> invokeString(Object target, String methodName) {
        if (target == null) {
            return Optional.empty();
        }
        try {
            Method method = target.getClass().getMethod(methodName);
            Object value = method.invoke(target);
            return optionalText(value);
        } catch (ReflectiveOperationException ex) {
            return Optional.empty();
        }
    }

    private static Optional<Object> readProperty(Object target, String name) {
        if (target == null) {
            return Optional.empty();
        }
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        try {
            Method method = target.getClass().getMethod(getter);
            return Optional.ofNullable(method.invoke(target));
        } catch (ReflectiveOperationException ignored) {
        }
        try {
            Field field = target.getClass().getField(name);
            return Optional.ofNullable(field.get(target));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> optionalText(Object value) {
        if (value instanceof String text && !text.isBlank()) {
            return Optional.of(text);
        }
        return Optional.empty();
    }

    private static String writeJson(Object value) {
        try {
            return JSON_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringObjectMap(Object value) {
        if (value instanceof Map<?, ?> rawMap) {
            Map<String, Object> result = new LinkedHashMap<>();
            rawMap.forEach((key, mapValue) -> result.put(String.valueOf(key), mapValue));
            return result;
        }
        return Map.of();
    }

    private static Map<String, Integer> buildDefaultContextWindowTokens() {
        Map<String, Integer> values = new HashMap<>();
        values.put("glm-5.1", 200000);
        values.put("glm-5", 200000);
        values.put("glm-5-turbo", 200000);
        values.put("glm-4.7", 200000);
        values.put("glm-4.7-flash", 200000);
        values.put("glm-4.7-flashx", 200000);
        values.put("glm-4-long", 1000000);
        values.put("glm-4", 128000);
        values.put("glm-4-9b-chat-1m", 1048576);
        values.put("gpt-6.1-terra", 1050000);
        values.put("gpt-5.5", 1050000);
        values.put("gpt-5.4", 1050000);
        values.put("gpt-5.4-mini", 400000);
        values.put("gpt-5.4-nano", 400000);
        values.put("gpt-5", 400000);
        values.put("gpt-5-mini", 400000);
        values.put("gpt-5-nano", 400000);
        values.put("gpt-4.1", 1047576);
        values.put("gpt-4.1-mini", 1047576);
        values.put("gpt-4.1-nano", 1047576);
        values.put("gpt-4o", 128000);
        values.put("gpt-4o-mini", 128000);
        values.put("gpt-4-turbo", 128000);
        values.put("gpt-3.5-turbo", 16384);
        values.put("deepseek-v4-pro", 1000000);
        values.put("deepseek-v4-flash", 1000000);
        values.put("deepseek-v3", 128000);
        values.put("deepseek-chat", 65536);
        values.put("claude-opus-4-7", 1000000);
        values.put("claude-opus-4-6", 1000000);
        values.put("claude-sonnet-4-6", 1000000);
        values.put("claude-haiku-4-5", 200000);
        values.put("claude-opus-4.6", 1000000);
        values.put("claude-sonnet-4.6", 1000000);
        values.put("claude-haiku-4.5", 200000);
        values.put("gemini-3-pro-preview", 1048576);
        values.put("gemini-3-flash-preview", 1048576);
        values.put("gemini-2.5-pro", 1048576);
        values.put("gemini-2.5-flash", 1048576);
        values.put("llama-4-maverick", 1000000);
        values.put("llama-4-scout", 10000000);
        values.put("qwen3-max", 262144);
        values.put("qwen3.5-plus", 1000000);
        values.put("qwen3.5-flash", 1000000);
        values.put("qwen3-coder-plus", 1000000);
        values.put("qwen3-coder-next", 262144);
        values.put("qwen-max", 262144);
        values.put("qwen-plus", 1000000);
        values.put("qwen-flash", 1000000);
        values.put("qwen-turbo", 8192);
        values.put("qwen-long", 1000000);
        values.put("kimi-k2.5", 262144);
        values.put("MiniMax-M2.7", 204800);
        values.put("MiniMax-M2.7-highspeed", 204800);
        values.put("MiniMax-M2.5", 204800);
        values.put("MiniMax-M2.5-highspeed", 204800);
        values.put("grok-4.3", 1000000);
        values.put("grok-4.3-latest", 1000000);
        values.put("grok-latest", 1000000);
        return Collections.unmodifiableMap(values);
    }

    /**
     * Parsed OpenRouter context-window row.
     *
     * <p>Mirrors Python's {@code _parse_openrouter_model} tuple in
     * {@code openjiuwen/core/context_engine/context/context_utils.py}.</p>
     */
    public record ModelContextWindow(String modelId, int contextLength) {
    }

    /**
     * Dialogue-round boundary.
     *
     * <p>Mirrors Python's {@code find_all_dialogue_round} list entries in
     * {@code openjiuwen/core/context_engine/context/context_utils.py}.</p>
     */
    public record DialogueRound(int userIndex, Integer assistantIndex) {
    }
}

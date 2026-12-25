/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agentevolving.agent_rl.online.gateway;

import com.openjiuwen.core.context.context.ContextUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Message helpers used by gateway runtime.
 * <p>
 * Mirrors Python's module helpers in
 * {@code openjiuwen/agent_evolving/agent_rl/online/gateway/message_utils.py}.
 */
public final class GatewayMessageUtils {

    private GatewayMessageUtils() {
    }

    public static String flattenMessageContent(Object content) {
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof List<?> items) {
            List<String> parts = new ArrayList<>();
            for (Object item : items) {
                if (item instanceof Map<?, ?> map && isTextPart(map)) {
                    Object text = map.get("text");
                    parts.add(text == null ? "" : String.valueOf(text));
                }
            }
            return String.join(" ", parts).trim();
        }
        if (content instanceof Map<?, ?> map) {
            if (!isTextPart(map)) {
                return "";
            }
            Object text = map.get("text");
            return text == null ? "" : String.valueOf(text);
        }
        if (content == null) {
            return "";
        }
        return String.valueOf(content);
    }

    private static boolean isTextPart(Map<?, ?> map) {
        Object type = map.get("type");
        return type == null || "text".equals(String.valueOf(type)) || "input_text".equals(String.valueOf(type));
    }

    public static String extractLastUserInstruction(List<?> messages) {
        if (messages == null) {
            return "";
        }
        for (int index = messages.size() - 1; index >= 0; index--) {
            Object message = messages.get(index);
            if (message instanceof Map<?, ?> map && "user".equals(String.valueOf(map.get("role")))) {
                String text = flattenMessageContent(map.get("content"));
                if (!text.isEmpty() && !isSyntheticUserMessage(map, text)) {
                    return text;
                }
            }
        }
        return "";
    }

    private static boolean isSyntheticUserMessage(Map<?, ?> message, String content) {
        return ContextUtils.isSyntheticUserPayload(message.get("name"), message.get("metadata"), content);
    }
}

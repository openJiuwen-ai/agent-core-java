/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.memory.graph.extraction.prompts;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.prompt.PromptTemplate;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.memory.graph.extraction.prompts.entity_extraction.ExtractionPromptLanguageCn;
import com.openjiuwen.memory.graph.extraction.prompts.entity_extraction.ExtractionPromptLanguageEn;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe prompt template manager for loading extraction prompts.
 * 
 * @since 0.1.7
 */
public final class TemplateManager {
    private static final Pattern PR_PATTERN = Pattern.compile("(?s)`#((?:user)|(?:system)|(?:assistant)|(?:tool))#`");
    private static final String PROMPT_RESOURCE_ROOT = "/com/openjiuwen/memory/graph/extraction/prompts/";
    private static volatile TemplateManager instance;

    /**
     * ConcurrentHashMap<>.
     * 
     * @since 0.1.7
     */
    private final Map<String, PromptTemplate> prompts = new ConcurrentHashMap<>();

    /**
     * TemplateManager.
     * 
     * @since 0.1.7
     */
    private TemplateManager() {
        ExtractionPromptLanguageCn.registerLanguage();
        ExtractionPromptLanguageEn.registerLanguage();
        registerInBulk("cn");
        registerInBulk("en");
    }

    /**
     * getInstance.
     * 
     * @return the result
     * @since 0.1.7
     */
    public static TemplateManager getInstance() {
        if (instance == null) {
            synchronized (TemplateManager.class) {
                if (instance == null) {
                    instance = new TemplateManager();
                }
            }
        }
        return instance;
    }

    /**
     * get.
     * 
     * @param name name
     * @return the result
     * @since 0.1.7
     */
    public PromptTemplate get(String name) {
        return prompts.get(name);
    }

    /**
     * contains.
     * 
     * @param key key
     * @return the result
     * @since 0.1.7
     */
    public boolean contains(String key) {
        return prompts.containsKey(key);
    }

    /**
     * registerInBulk.
     * 
     * @param language language
     * @since 0.1.7
     */
    public void registerInBulk(String language) {
        List<String> names = List.of("entity_extraction_check_missing_" + language,
                "entity_extraction_conversation_" + language, "entity_extraction_dedupe_entity_" + language,
                "entity_extraction_dedupe_relation_" + language, "entity_extraction_document_" + language,
                "entity_extraction_entity_merge_" + language, "entity_extraction_json_" + language,
                "entity_extraction_relation_" + language, "entity_extraction_relation_filter_" + language,
                "entity_extraction_summary_create_" + language, "entity_extraction_timezone_" + language);
        for (String name : names) {
            try (InputStream stream = TemplateManager.class.getResourceAsStream(
                    PROMPT_RESOURCE_ROOT + language + "/" + name + ".pr.md")) {
                if (stream == null) {
                    continue;
                }
                String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                prompts.put(name, PromptTemplate.builder().name(name).content(loadPrContent(content)).build());
            } catch (IOException exception) {
                Loggers.MEMORY.warn("Failed to load prompt template {}: {}", name, exception.getMessage());
            }
        }
    }

    /**
     * loadPrContent.
     * 
     * @param content content
     * @return the result
     * @since 0.1.7
     */
    public static List<BaseMessage> loadPrContent(String content) {
        List<BaseMessage> messages = new ArrayList<>();
        Matcher matcher = PR_PATTERN.matcher(content);
        List<String> sections = new ArrayList<>();
        while (matcher.find()) {
            sections.add(content.substring(matcher.start(), matcher.end()));
        }
        String[] split = PR_PATTERN.split(content);
        List<String> roles = new ArrayList<>();
        Matcher roleMatcher = PR_PATTERN.matcher(content);
        while (roleMatcher.find()) {
            roles.add(roleMatcher.group(1));
        }
        for (int i = 0; i < roles.size(); i++) {
            String role = roles.get(i);
            String body = split[i + 1];
            messages.add(switch (role) {
                case "system" -> SystemMessage.builder().content(body).build();
                case "assistant" -> AssistantMessage.builder().content(body).build();
                case "tool" -> ToolMessage.builder().content(body).build();
                default -> UserMessage.builder().content(body).build();
            });
        }
        return messages;
    }
}

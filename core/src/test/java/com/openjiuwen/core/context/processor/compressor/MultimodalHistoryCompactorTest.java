/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.compressor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Tests retirement of old multimodal tool-result media from context history.
 */
class MultimodalHistoryCompactorTest {
    private static final String DEFAULT_SUMMARY_MARKER = "[Old image or video content cleared]";

    @Test
    void addMessagesKeepsOnlyRecentImageTurns() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(1);
        MultimodalHistoryCompactor processor = new MultimodalHistoryCompactor(config);
        SessionModelContext context = contextWith(processor);

        for (int turn = 1; turn <= 5; turn++) {
            context.addMessages(mediaMessage("image_url", "data:image/png;base64,image-" + turn))
                    .toCompletableFuture()
                    .join();
        }

        assertThat(fullResolutionMediaCount(context.getMessages())).isEqualTo(2);
        assertThat(markerCount(context.getMessages())).isEqualTo(3);
    }

    @Test
    void syntheticToolImagesDoNotEvictRealUserImagesOrFreshToolScreenshots() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(1);
        MultimodalHistoryCompactor processor = new MultimodalHistoryCompactor(config);
        SessionModelContext context = contextWith(processor);

        context.addMessages(mediaMessage("image_url", "data:image/png;base64,real-0"))
                .toCompletableFuture()
                .join();
        context.addMessages(syntheticMediaMessage("image_url", "data:image/png;base64,tool-1"))
                .toCompletableFuture()
                .join();
        context.addMessages(syntheticMediaMessage("image_url", "data:image/png;base64,tool-2"))
                .toCompletableFuture()
                .join();
        context.addMessages(mediaMessage("image_url", "data:image/png;base64,real-3"))
                .toCompletableFuture()
                .join();

        List<BaseMessage> messages = context.getMessages();
        // real-0 and real-3 are two retained real-user turns; tool-1/tool-2 stay with real-0's turn.
        assertThat(markerCount(messages)).isZero();
        assertThat(fullResolutionMediaCount(messages)).isEqualTo(4);
    }

    @Test
    void capsSyntheticMediaWithinSingleTurn() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(1);
        MultimodalHistoryCompactor processor = new MultimodalHistoryCompactor(config);
        SessionModelContext context = contextWith(processor);

        context.addMessages(mediaMessage("image_url", "data:image/png;base64,real-0"))
                .toCompletableFuture()
                .join();
        for (int tool = 1; tool <= 4; tool++) {
            context.addMessages(syntheticMediaMessage("image_url", "data:image/png;base64,tool-" + tool))
                    .toCompletableFuture()
                    .join();
        }

        assertThat(fullResolutionMediaCount(context.getMessages())).isEqualTo(3);
        assertThat(markerCount(context.getMessages())).isEqualTo(2);
        boolean shouldTrigger = processor.triggerAddMessages(context, List.of(), Map.of())
                .toCompletableFuture()
                .join();
        assertThat(shouldTrigger).isFalse();
    }

    @Test
    void toleratesNullMessagesDuringScan() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(1);
        MultimodalHistoryCompactor processor = new MultimodalHistoryCompactor(config);
        SessionModelContext context = contextWith(processor, List.of());

        List<BaseMessage> incoming = new ArrayList<>();
        incoming.add(null);
        incoming.add(mediaMessage("image_url", "data:image/png;base64,first"));
        incoming.add(null);

        assertThat(processor.triggerAddMessages(context, incoming, Map.of())
                .toCompletableFuture().join()).isFalse();
        assertThat(processor.onAddMessages(context, incoming, false, Map.of())
                .toCompletableFuture().join()).isNotNull();

        List<BaseMessage> multipleTurns = new ArrayList<>();
        multipleTurns.add(null);
        multipleTurns.add(mediaMessage("image_url", "data:image/png;base64,turn-1"));
        multipleTurns.add(null);
        multipleTurns.add(mediaMessage("image_url", "data:image/png;base64,turn-2"));
        multipleTurns.add(null);
        multipleTurns.add(mediaMessage("image_url", "data:image/png;base64,turn-3"));
        assertThat(processor.triggerAddMessages(context, multipleTurns, Map.of())
                .toCompletableFuture().join()).isTrue();
    }

    @Test
    void recognizesLegacyStringFormMediaHolder() {
        Map<String, Object> mediaPart = new LinkedHashMap<>();
        mediaPart.put("type", "image_url");
        mediaPart.put("image_url", "data:image/png;base64,AAAA");
        Map<String, Object> videoPart = new LinkedHashMap<>();
        videoPart.put("type", "video_url");
        videoPart.put("video_url", "data:video/mp4;base64,BBBB");

        assertThat(MultimodalHistoryCompactor.isBase64MultimodalPart(mediaPart)).isTrue();
        assertThat(MultimodalHistoryCompactor.isBase64MultimodalPart(videoPart)).isTrue();
        assertThat(MultimodalHistoryCompactor.isBase64MultimodalPart(
                Map.of("type", "image_url", "image_url", "https://example.com/x.png"))).isFalse();
        assertThat(MultimodalHistoryCompactor.isBase64MultimodalPart(
                Map.of("type", "input_audio", "input_audio", "data:audio/wav;base64,CCCC"))).isTrue();
        assertThat(MultimodalHistoryCompactor.isBase64MultimodalPart(
                Map.of("type", "audio", "audio", "data:audio/mpeg;base64,DDDD"))).isTrue();
    }

    @Test
    void addMessagesKeepsOnlyRecentVideoTurns() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(1);
        SessionModelContext context = contextWith(new MultimodalHistoryCompactor(config));

        for (int turn = 1; turn <= 5; turn++) {
            context.addMessages(mediaMessage("video_url", "data:video/mp4;base64,video-" + turn))
                    .toCompletableFuture()
                    .join();
        }

        assertThat(fullResolutionMediaCount(context.getMessages())).isEqualTo(2);
        assertThat(markerCount(context.getMessages())).isEqualTo(3);
    }

    @Test
    void triggerDoesNotRemainActiveAfterCompaction() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(1);
        MultimodalHistoryCompactor processor = new MultimodalHistoryCompactor(config);
        SessionModelContext context = contextWith(processor);

        for (int turn = 1; turn <= 5; turn++) {
            context.addMessages(mediaMessage("image_url", "data:image/png;base64,image-" + turn))
                    .toCompletableFuture()
                    .join();
        }

        boolean shouldTrigger = processor.triggerAddMessages(context, List.of(), Map.of())
                .toCompletableFuture()
                .join();

        assertThat(shouldTrigger).isFalse();
    }

    @Test
    void forceCompressionCompactsAllMediaOutsideRecentTail() {
        MultimodalHistoryCompactorConfig config = new MultimodalHistoryCompactorConfig();
        config.setKeepRecentTurns(2);
        config.setTriggerThreshold(999);
        List<BaseMessage> history = new ArrayList<>();
        for (int turn = 1; turn <= 4; turn++) {
            history.add(mediaMessage("image_url", "data:image/png;base64,image-" + turn));
        }
        SessionModelContext context = contextWith(new MultimodalHistoryCompactor(config), history);

        Object result = context.compressContext(List.of("MultimodalHistoryCompactor"), Map.of())
                .toCompletableFuture()
                .join();

        assertThat(result).isEqualTo(SessionModelContext.ACTIVE_COMPRESSION_RESULT_COMPRESSED);
        assertThat(fullResolutionMediaCount(context.getMessages())).isEqualTo(2);
        assertThat(markerCount(context.getMessages())).isEqualTo(2);
    }

    @Test
    void contextEngineCreatesConfiguredProcessor() {
        Object modelContext = new ContextEngine().createContext(
                "multimodal-compaction-test",
                null,
                List.of(new ContextEngine.ProcessorSpec(
                        "MultimodalHistoryCompactor",
                        new MultimodalHistoryCompactorConfig())),
                List.of(),
                null);
        SessionModelContext context = assertInstanceOf(SessionModelContext.class, modelContext);

        context.addMessages(mediaMessage("image_url", "data:image/png;base64,image"))
                .toCompletableFuture()
                .join();

        assertThat(context.getProcessors()).hasSize(1);
        assertThat(context.getProcessors().get(0)).isInstanceOf(MultimodalHistoryCompactor.class);
    }

    private static SessionModelContext contextWith(MultimodalHistoryCompactor processor) {
        return contextWith(processor, List.of());
    }

    private static SessionModelContext contextWith(MultimodalHistoryCompactor processor, List<BaseMessage> history) {
        return new SessionModelContext(
                "ctx",
                "session",
                new ContextEngineConfig(),
                history,
                List.of(processor),
                messages -> 1);
    }

    private static UserMessage mediaMessage(String partType, String url) {
        Map<String, Object> media = new LinkedHashMap<>();
        media.put("url", url);
        Map<String, Object> mediaPart = new LinkedHashMap<>();
        mediaPart.put("type", partType);
        mediaPart.put(partType, media);
        UserMessage message = new UserMessage();
        message.setContent(List.of(mediaPart));
        return message;
    }

    private static UserMessage syntheticMediaMessage(String blockType, String dataUrl) {
        UserMessage message = mediaMessage(blockType, dataUrl);
        return ContextMessageOrigin.markSynthetic(message, ContextMessageOrigin.TOOL_RESULT);
    }

    private static int fullResolutionMediaCount(List<BaseMessage> messages) {
        return (int) messages.stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .map(UserMessage::getContentAsList)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .filter(MultimodalHistoryCompactor::isBase64MultimodalPart)
                .count();
    }

    private static int markerCount(List<BaseMessage> messages) {
        return (int) messages.stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .map(UserMessage::getContentAsList)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .filter(part -> part instanceof Map<?, ?> map && DEFAULT_SUMMARY_MARKER.equals(map.get("text")))
                .count();
    }
}

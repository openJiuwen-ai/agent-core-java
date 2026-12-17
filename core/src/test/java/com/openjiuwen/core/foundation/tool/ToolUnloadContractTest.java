/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.tool;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Tests for the plugin-unload surface added to {@link Tool} and {@link ToolCard}.
 *
 * <p>These guard the property that made the change safe to land on a shared base class: the new
 * members must be additive. Every existing tool must keep working untouched, and a tool that holds no
 * resources must be closeable without doing anything.</p>
 */
class ToolUnloadContractTest {

    /** A tool that declares no resource handling, standing in for the fifty existing subclasses. */
    private static final class PlainTool extends Tool {

        private PlainTool(ToolCard card) {
            super(card);
        }

        @Override
        protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return "ok";
        }
    }

    /** A tool that tracks whether its teardown ran. */
    private static final class ClosableTool extends Tool {

        private boolean closed;

        private ClosableTool(ToolCard card) {
            super(card);
        }

        @Override
        public void close() throws IOException {
            closed = true;
        }
    }

    @Test
    @DisplayName("close() is a no-op by default so existing tools need no change")
    void closeIsNoOpByDefault() {
        PlainTool tool = new PlainTool(new ToolCard("id", "plain", "desc"));

        assertThatCode(tool::close).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("close() invokes an override")
    void closeInvokesOverride() throws Exception {
        ClosableTool tool = new ClosableTool(new ToolCard("id", "closable", "desc"));

        tool.close();

        assertThat(tool.closed).isTrue();
    }

    @Test
    @DisplayName("tool is unloadable by default")
    void unloadableByDefault() {
        PlainTool tool = new PlainTool(new ToolCard("id", "plain", "desc"));

        assertThat(tool.isUnloadable()).isTrue();
        assertThat(tool.getCard().requiresRestart()).isFalse();
    }

    @Test
    @DisplayName("a tool that pins process state can declare itself non-unloadable")
    void nonUnloadableIsHonoured() {
        ToolCard card = new ToolCard("id", "pinned", "desc");
        card.setUnloadable(false);
        PlainTool tool = new PlainTool(card);

        assertThat(tool.isUnloadable()).isFalse();
        assertThat(card.requiresRestart()).isTrue();
    }

    @Test
    @DisplayName("owning plugin id defaults to null for built-ins")
    void pluginIdDefaultsToNull() {
        PlainTool tool = new PlainTool(new ToolCard("id", "plain", "desc"));

        assertThat(tool.owningPluginId()).isNull();
    }

    @Test
    @DisplayName("owning plugin id is exposed when declared")
    void pluginIdIsExposed() {
        ToolCard card = new ToolCard("id", "plugin-tool", "desc");
        card.setPluginId("com.example.search");

        assertThat(new PlainTool(card).owningPluginId()).isEqualTo("com.example.search");
    }

    @Test
    @DisplayName("builder supports the unload metadata")
    void builderSupportsUnloadMetadata() {
        ToolCard card = ToolCard.builder()
                .id("id")
                .name("built")
                .description("desc")
                .unloadable(false)
                .reloadable(false)
                .pluginId("com.example.p")
                .build();

        assertThat(card.isUnloadable()).isFalse();
        assertThat(card.isReloadable()).isFalse();
        assertThat(card.getPluginId()).isEqualTo("com.example.p");
        assertThat(card.requiresRestart()).isTrue();
    }

    @Test
    @DisplayName("unload metadata participates in equality")
    void unloadMetadataAffectsEquality() {
        ToolCard first = ToolCard.builder().id("id").name("n").description("d").build();
        ToolCard second = ToolCard.builder().id("id").name("n").description("d").build();
        ToolCard third = ToolCard.builder().id("id").name("n").description("d")
                .pluginId("com.example.p").build();

        assertThat(first).isEqualTo(second);
        assertThat(first).isNotEqualTo(third);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaRefTest {

    @Test
    void uriUsesMediaScheme() {
        MediaRef ref = new MediaRef("img-1", "image", Path.of("captures", "one.png"), Duration.ZERO, Map.of());

        assertThat(ref.uri()).isEqualTo("media://img-1");
    }

    @Test
    void appliesDefaultsForKindDurationAndMetadata() {
        MediaRef ref = new MediaRef("audio-1", null, null, null, null);

        assertThat(ref.kind()).isEqualTo("unknown");
        assertThat(ref.duration()).isEqualTo(Duration.ZERO);
        assertThat(ref.metadata()).isEmpty();
        assertThat(ref.localPath()).isNull();
    }

    @Test
    void rejectsBlankIdentifier() {
        assertThatThrownBy(() -> new MediaRef(null, "image", null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("id");
        assertThatThrownBy(() -> new MediaRef("   ", "image", null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("id");
    }

    @Test
    void copiesMetadataDefensively() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("width", 640);

        MediaRef ref = new MediaRef("img-1", "image", null, null, metadata);
        metadata.put("height", 480);

        assertThat(ref.metadata()).containsOnlyKeys("width");
        assertThatThrownBy(() -> ref.metadata().put("height", 480))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void preservesLocalPathAndDuration() {
        Path path = Path.of("captures", "clip.mp4");
        MediaRef ref = new MediaRef("video-1", "video", path, Duration.ofSeconds(12), Map.of());

        assertThat(ref.localPath()).isEqualTo(path);
        assertThat(ref.duration()).isEqualTo(Duration.ofSeconds(12));
        assertThat(ref.kind()).isEqualTo("video");
    }
}

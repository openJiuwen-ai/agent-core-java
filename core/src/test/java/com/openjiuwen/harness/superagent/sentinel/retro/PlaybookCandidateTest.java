/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.retro;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlaybookCandidateTest {

    private static final Instant AT = Instant.parse("2026-11-18T10:00:00Z");

    @ParameterizedTest
    @NullAndEmptySource
    void blankIdIsRejected(String id) {
        assertThatThrownBy(() -> new PlaybookCandidate(id, "title", "trigger", List.of(), List.of(), AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("id");
    }

    @ParameterizedTest
    @ValueSource(strings = {" "})
    void whitespaceIdIsRejected(String id) {
        assertThatThrownBy(() -> new PlaybookCandidate(id, "title", "trigger", List.of(), List.of(), AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("id");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void blankTitleIsRejected(String title) {
        assertThatThrownBy(() -> new PlaybookCandidate("pb-1", title, "trigger", List.of(), List.of(), AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("title");
    }

    @ParameterizedTest
    @ValueSource(strings = {" "})
    void whitespaceTitleIsRejected(String title) {
        assertThatThrownBy(() -> new PlaybookCandidate("pb-1", title, "trigger", List.of(), List.of(), AT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("title");
    }

    @Test
    void missingCollectionsAndTimestampGetSafeDefaults() {
        PlaybookCandidate candidate = new PlaybookCandidate("pb-1", "title", "trigger", null, null, null);

        assertThat(candidate.steps()).isEmpty();
        assertThat(candidate.evidence()).isEmpty();
        assertThat(candidate.createdAt()).isNotNull();
    }

    @Test
    void listsAreDefensivelyCopied() {
        List<String> steps = new ArrayList<>(List.of("detect"));
        PlaybookCandidate candidate = new PlaybookCandidate("pb-1", "title", "trigger", steps, List.of(), AT);

        steps.add("steer");

        assertThat(candidate.steps()).containsExactly("detect");
        assertThatThrownBy(() -> candidate.steps().add("verify"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}

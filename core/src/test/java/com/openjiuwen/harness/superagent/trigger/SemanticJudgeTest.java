/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SemanticJudgeTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void withoutModelReturnsWatchWithZeroConfidence() {
        SemanticJudge judge = new SemanticJudge();

        SemanticJudge.SemanticVerdict verdict = judge.judge(trigger(), "worker-1 running");

        assertThat(verdict.verdict()).isEqualTo(SemanticJudge.Verdict.WATCH);
        assertThat(verdict.confidence()).isZero();
        assertThat(verdict.reason()).isEqualTo("no semantic model configured");
    }

    @Test
    void highConfidenceActIsAccepted() {
        SemanticJudge.Model model = mock(SemanticJudge.Model.class);
        when(model.classify(anyString()))
                .thenReturn(new SemanticJudge.SemanticVerdict(SemanticJudge.Verdict.ACT, 0.92d, "needs action"));

        SemanticJudge.SemanticVerdict verdict = new SemanticJudge(model).judge(trigger(), null);

        assertThat(verdict.verdict()).isEqualTo(SemanticJudge.Verdict.ACT);
        assertThat(verdict.confidence()).isEqualTo(0.92d);
        assertThat(verdict.reason()).isEqualTo("needs action");
    }

    @ParameterizedTest
    @CsvSource({"0.30,WATCH", "0.59,WATCH", "0.60,ACT", "0.95,ACT"})
    void actVerdictIsGatedByConfidence(double confidence, SemanticJudge.Verdict expected) {
        SemanticJudge.Model model = mock(SemanticJudge.Model.class);
        when(model.classify(anyString()))
                .thenReturn(new SemanticJudge.SemanticVerdict(SemanticJudge.Verdict.ACT, confidence, "model reason"));

        SemanticJudge.SemanticVerdict verdict = new SemanticJudge(model).judge(trigger(), null);

        assertThat(verdict.verdict()).isEqualTo(expected);
        assertThat(verdict.confidence()).isEqualTo(confidence);
    }

    @Test
    void nonActVerdictsAreNotGatedByConfidence() {
        SemanticJudge.Model model = mock(SemanticJudge.Model.class);
        when(model.classify(anyString()))
                .thenReturn(new SemanticJudge.SemanticVerdict(SemanticJudge.Verdict.DROP, 0.1d, "noise"));

        assertThat(new SemanticJudge(model).judge(trigger(), null).verdict())
                .isEqualTo(SemanticJudge.Verdict.DROP);

        when(model.classify(anyString()))
                .thenReturn(new SemanticJudge.SemanticVerdict(SemanticJudge.Verdict.WATCH, 0.1d, "later"));

        assertThat(new SemanticJudge(model).judge(trigger(), null).verdict())
                .isEqualTo(SemanticJudge.Verdict.WATCH);
    }

    @Test
    void nullJudgementBecomesWatchWithZeroConfidence() {
        SemanticJudge.Model model = mock(SemanticJudge.Model.class);
        when(model.classify(anyString())).thenReturn(null);

        SemanticJudge.SemanticVerdict verdict = new SemanticJudge(model).judge(trigger(), null);

        assertThat(verdict.verdict()).isEqualTo(SemanticJudge.Verdict.WATCH);
        assertThat(verdict.confidence()).isZero();
        assertThat(verdict.reason()).isEqualTo("empty judgement");
    }

    @Test
    void promptCarriesTriggerFacts() {
        SemanticJudge.Model model = mock(SemanticJudge.Model.class);
        when(model.classify(anyString()))
                .thenReturn(new SemanticJudge.SemanticVerdict(SemanticJudge.Verdict.WATCH, 0.7d, "ok"));

        new SemanticJudge(model).judge(trigger(), "worker-1 running");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).classify(prompt.capture());
        assertThat(prompt.getValue())
                .contains("Source: im.feishu")
                .contains("Thread: im:thread-9")
                .contains("Actor: alice")
                .contains("Content: hello | world")
                .contains("Active tasks: worker-1 running");
    }

    @Test
    void promptOmitsBlankActiveTaskSummary() {
        SemanticJudge.Model model = mock(SemanticJudge.Model.class);
        when(model.classify(anyString()))
                .thenReturn(new SemanticJudge.SemanticVerdict(SemanticJudge.Verdict.WATCH, 0.7d, "ok"));

        new SemanticJudge(model).judge(trigger(), "   ");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model).classify(prompt.capture());
        assertThat(prompt.getValue()).doesNotContain("Active tasks");
    }

    private static Trigger trigger() {
        return new Trigger("t-1", "im.feishu", TriggerKind.IM_MESSAGE, NOW,
                new Trigger.ThreadRef("im", "thread-9", false),
                new Trigger.Actor("alice", "Alice", false),
                List.of(Trigger.ContentPart.text("hello"), Trigger.ContentPart.text("world")),
                Map.of(),
                new Trigger.Provenance(TrustLevel.TRUSTED_OWNER, "ws", List.of(), null),
                "t-1");
    }
}

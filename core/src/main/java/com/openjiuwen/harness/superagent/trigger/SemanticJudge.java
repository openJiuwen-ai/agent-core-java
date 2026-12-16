/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import java.util.List;

/**
 * Semantic slow path.
 *
 * <p>Only candidates that survived the deterministic filter reach this judge.
 * When no model is configured the judge returns {@link Verdict#WATCH}: the
 * system records the event but never acts on it.</p>
 *
 * @since 0.1.17
 */
public final class SemanticJudge {
    private final Model model;

    public SemanticJudge() {
        this(null);
    }

    public SemanticJudge(Model model) {
        this.model = model;
    }

    /**
     * Judge a trigger.
     *
     * @param trigger candidate trigger
     * @param activeTaskSummary summary of active tasks; keeps the judge from re-dispatching
     * @return verdict; {@code WATCH} with zero confidence when no model is bound
     */
    public SemanticVerdict judge(Trigger trigger, String activeTaskSummary) {
        if (model == null) {
            return new SemanticVerdict(Verdict.WATCH, 0.0d, "no semantic model configured");
        }
        String prompt = buildPrompt(trigger, activeTaskSummary);
        SemanticVerdict verdict = model.classify(prompt);
        if (verdict == null) {
            return new SemanticVerdict(Verdict.WATCH, 0.0d, "empty judgement");
        }
        if (verdict.confidence() < 0.6d && verdict.verdict() == Verdict.ACT) {
            return new SemanticVerdict(Verdict.WATCH, verdict.confidence(), verdict.reason());
        }
        return verdict;
    }

    private static String buildPrompt(Trigger trigger, String activeTaskSummary) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("Decide whether this environment event needs action.");
        prompt.append(line("Source", trigger.sourceId()));
        prompt.append(line("Thread", trigger.thread().key()));
        prompt.append(line("Actor", trigger.actor().id()));
        prompt.append(line("Content", joinContent(trigger.content())));
        if (activeTaskSummary != null && !activeTaskSummary.isBlank()) {
            prompt.append(line("Active tasks", activeTaskSummary));
        }
        prompt.append(line("Answer", "ACT, WATCH or DROP with a confidence in [0,1] and a short reason"));
        return prompt.toString();
    }

    private static String line(String label, String value) {
        return System.lineSeparator() + label + ": " + value;
    }

    private static String joinContent(java.util.List<Trigger.ContentPart> parts) {
        StringBuilder content = new StringBuilder();
        for (int index = 0; index < parts.size(); index++) {
            if (index > 0) {
                content.append(" | ");
            }
            content.append(parts.get(index).text());
        }
        return content.toString();
    }

    /** Verdict values; stable identifiers used by metrics and prompts. */
    public enum Verdict {
        ACT,
        WATCH,
        DROP
    }

    /** Judgement with confidence and reason. */
    public record SemanticVerdict(Verdict verdict, double confidence, String reason) {
    }

    /** Model binding used to classify a batch; may be absent. */
    public interface Model {
        /**
         * Classify the given prompt and return a verdict.
         *
         * @param prompt prompt built by the judge
         * @return judgement with confidence and reason
         */
        SemanticVerdict classify(String prompt);
    }
}

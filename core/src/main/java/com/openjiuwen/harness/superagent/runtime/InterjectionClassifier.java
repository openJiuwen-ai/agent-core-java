/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Classifies a user interjection and picks its preemption point.
 *
 * <p>The fast path is keyword-based and free. An optional model fallback only
 * runs when the fast path cannot decide; without it, unknown text is treated as
 * an augment message, which is the safest behaviour.</p>
 *
 * @since 0.1.17
 */
public final class InterjectionClassifier {
    private static final List<String> CANCEL_WORDS = List.of(
            "停", "停止", "停下", "停掉", "取消", "算了", "别做了", "不做了",
            "stop", "cancel", "abort", "stop it");
    private static final List<String> CORRECTION_WORDS = List.of(
            "不对", "不是", "错了", "改成", "应该是", "不要这样", "wrong", "instead", "not right");
    private static final List<String> URGENT_WORDS = List.of(
            "等等", "先问", "先别", "等一下", "wait");
    private static final List<String> BTW_WORDS = List.of(
            "顺便", "另外", "还有", "btw", "by the way", "additionally");

    private final Function<String, Optional<InterjectionClass>> model;

    /**
     * Create a classifier without a model fallback.
     */
    public InterjectionClassifier() {
        this(null);
    }

    /**
     * Create a classifier.
     *
     * @param model optional slow-path classifier
     */
    public InterjectionClassifier(Function<String, Optional<InterjectionClass>> model) {
        this.model = model;
    }

    /**
     * Classify text.
     *
     * @param text user text
     * @return class and preemption point
     */
    public Interjection classify(String text) {
        Optional<InterjectionClass> rule = fast(text);
        if (rule.isPresent()) {
            return of(rule.get(), Source.RULE);
        }
        if (model != null) {
            Optional<InterjectionClass> verdict = model.apply(text);
            if (verdict.isPresent()) {
                return of(verdict.get(), Source.MODEL);
            }
        }
        return of(InterjectionClass.AUGMENT, Source.DEFAULT);
    }

    /**
     * Fast-path classification; empty when no keyword matched.
     *
     * @param text user text
     * @return the matched interjection class, or empty when no keyword matched
     */
    public Optional<InterjectionClass> fast(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (containsAny(lower, CANCEL_WORDS)) {
            return Optional.of(InterjectionClass.CANCEL);
        }
        if (containsAny(lower, URGENT_WORDS)) {
            return Optional.of(InterjectionClass.URGENT_QUESTION);
        }
        if (containsAny(lower, CORRECTION_WORDS)) {
            return Optional.of(InterjectionClass.CORRECTION);
        }
        if (containsAny(lower, BTW_WORDS)) {
            return Optional.of(InterjectionClass.BTW);
        }
        return Optional.empty();
    }

    /** What the user is doing. */
    public enum InterjectionClass {
        CORRECTION,
        AUGMENT,
        CANCEL,
        URGENT_QUESTION,
        BTW
    }

    /** Where the interjection takes effect. */
    public enum Preemption {
        NEXT_TOOL_BOUNDARY,
        NEXT_ITERATION,
        TURN_END,
        IMMEDIATE
    }

    /** How the class was decided. */
    public enum Source {
        RULE,
        MODEL,
        DEFAULT
    }

    /** One classified interjection. */
    public record Interjection(InterjectionClass type, Preemption preemption, Source source) {
    }

    private static Interjection of(InterjectionClass type, Source source) {
        return new Interjection(type, preemptionOf(type), source);
    }

    private static Preemption preemptionOf(InterjectionClass type) {
        return switch (type) {
            case CORRECTION -> Preemption.NEXT_TOOL_BOUNDARY;
            case AUGMENT, BTW -> Preemption.NEXT_ITERATION;
            case CANCEL -> Preemption.IMMEDIATE;
            case URGENT_QUESTION -> Preemption.TURN_END;
        };
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }
}

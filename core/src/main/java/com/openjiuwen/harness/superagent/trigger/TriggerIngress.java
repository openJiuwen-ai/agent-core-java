/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import com.openjiuwen.core.common.logging.Loggers;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Entry point for environment triggers.
 *
 * <p>Applies the deterministic fast path, then routes the survivor either to a
 * subscribed worker (fast) or to the master queue (slow).</p>
 *
 * @since 0.1.17
 */
public final class TriggerIngress {

    private final ProgrammaticFilter filter;
    private final Consumer<Trigger> masterSink;
    private final Consumer<Trigger> workerSink;

    public TriggerIngress(ProgrammaticFilter filter, Consumer<Trigger> masterSink,
                          Consumer<Trigger> workerSink) {
        this.filter = Objects.requireNonNull(filter, "filter must not be null");
        this.masterSink = Objects.requireNonNull(masterSink, "masterSink must not be null");
        this.workerSink = Objects.requireNonNull(workerSink, "workerSink must not be null");
    }

    /**
     * Accept one trigger.
     *
     * @param trigger incoming trigger
     * @return the fast-path decision and the rule that produced it
     */
    public ProgrammaticFilter.FilterResult accept(Trigger trigger) {
        ProgrammaticFilter.FilterResult result = filter.apply(trigger);
        Loggers.AGENT.info("trigger accepted: id={}, source={}, kind={}, decision={}, rule={}",
                trigger.triggerId(), trigger.sourceId(), trigger.kind(), result.decision(), result.rule());
        switch (result.decision()) {
            case DELIVER -> workerSink.accept(trigger);
            case ROUTE -> masterSink.accept(trigger);
            case DROP -> {
                // Dropped triggers are accounted for by the deciding rule; no further action.
            }
            default -> throw new IllegalStateException("unexpected decision: " + result.decision());
        }
        return result;
    }
}

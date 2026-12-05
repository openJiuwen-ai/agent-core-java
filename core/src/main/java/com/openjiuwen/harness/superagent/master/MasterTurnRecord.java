/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.master;

/**
 * How the Master handled one turn, derived from what the turn actually did
 * rather than from what the model said it would do.
 *
 * @param mode where the turn's work went
 * @param outcome how the turn ended
 * @param executionToolCalls read-only tool calls the turn made, including refused ones
 * @param dispatchedTasks workers the turn dispatched
 * @param durationMillis wall-clock length of the turn
 * @since 0.2.5
 */
public record MasterTurnRecord(Mode mode, Outcome outcome, int executionToolCalls, int dispatchedTasks,
                               long durationMillis) {

    /** Where the work of a turn went. */
    public enum Mode {
        /** The turn only replied; it neither ran a tool nor dispatched a worker. */
        REPLY,
        /** The turn ran read-only tools itself and dispatched nothing. */
        EXECUTE,
        /** The turn dispatched workers and ran no tool itself. */
        DISPATCH,
        /** The turn ran read-only tools and also dispatched workers. */
        MIXED,
        /** The turn ran out of its execution budget and handed the work to a worker. */
        HANDOFF
    }

    /** How a turn ended. */
    public enum Outcome {
        /** The turn produced its reply. */
        COMPLETED,
        /** The turn failed with an error. */
        FAILED,
        /** The user interrupted the turn. */
        INTERRUPTED
    }

    /**
     * Derive the mode of a turn from what it did.
     *
     * @param executionToolCalls read-only tool calls the turn made
     * @param dispatchedTasks workers the turn dispatched
     * @param budgetExhausted whether a call was refused because the call limit was reached
     * @return the mode that matches these facts
     */
    public static Mode modeOf(int executionToolCalls, int dispatchedTasks, boolean budgetExhausted) {
        if (executionToolCalls > 0 && dispatchedTasks > 0) {
            return budgetExhausted ? Mode.HANDOFF : Mode.MIXED;
        }
        if (executionToolCalls > 0) {
            return Mode.EXECUTE;
        }
        if (dispatchedTasks > 0) {
            return Mode.DISPATCH;
        }
        return Mode.REPLY;
    }
}

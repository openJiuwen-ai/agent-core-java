/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

import java.util.Map;

/**
 * Receives incremental model output from the Master and Worker agent loops.
 *
 * <p>The super agent runtime forwards raw stream chunks; the host decides how to
 * project them onto its public protocol (Web chat events, logs, task progress).
 * This port deliberately depends on nothing outside the agents layer.</p>
 *
 * @since 0.2.5
 */
@FunctionalInterface
public interface AgentStreamListener {
    /** Master stream. */
    String KIND_MASTER = "master";

    /** Worker stream. */
    String KIND_WORKER = "worker";

    /**
     * Handle one stream chunk.
     *
     * @param scope producer scope
     * @param type chunk type (for example {@code llm_reasoning}, {@code tool_call})
     * @param index chunk index inside the turn
     * @param payload raw chunk payload; never {@code null}
     */
    void onChunk(StreamScope scope, String type, int index, Map<String, Object> payload);

    /**
     * Handle the end of a Master turn that streamed through {@link #onChunk}, after the closing
     * message of that turn, if any, was dispatched.
     *
     * <p>It lets a host hold events back until the turn is complete. The default implementation
     * does nothing.</p>
     *
     * @param scope scope of the ended turn
     */
    default void onTurnEnd(StreamScope scope) {
        // Hosts opt in; there is nothing to release by default.
    }

    /**
     * Identifies which agent produced a chunk.
     *
     * @param kind {@link #KIND_MASTER} or {@link #KIND_WORKER}
     * @param sessionId user-visible session id
     * @param workerId worker id, or {@code null} for the master
     * @param taskId task id bound to the worker, or {@code null}
     * @param isUserTurn whether the master turn serves the user request; background
     *        report/trigger turns are never projected onto a user conversation
     */
    record StreamScope(String kind, String sessionId, String workerId, String taskId,
            boolean isUserTurn) {

        /**
         * Build the master scope for a user-driven turn.
         *
         * @param sessionId user-visible session id
         * @return the master scope
         */
        public static StreamScope master(String sessionId) {
            return master(sessionId, true);
        }

        /**
         * Build the master scope with an explicit user/background marker.
         *
         * @param sessionId user-visible session id
         * @param isUserTurn {@code true} for a user-driven turn
         * @return the master scope
         */
        public static StreamScope master(String sessionId, boolean isUserTurn) {
            return new StreamScope(KIND_MASTER, sessionId, null, null, isUserTurn);
        }

        /**
         * Build a worker scope.
         *
         * @param sessionId user-visible session id
         * @param workerId worker identifier
         * @param taskId task id bound to the worker
         * @return the worker scope
         */
        public static StreamScope worker(String sessionId, String workerId, String taskId) {
            return new StreamScope(KIND_WORKER, sessionId, workerId, taskId, true);
        }
    }
}

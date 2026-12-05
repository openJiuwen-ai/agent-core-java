/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

import com.openjiuwen.harness.rails.DeepAgentRail;

/**
 * Host-provided context compaction for the master and worker agents.
 *
 * <p>The engine attaches one rail to the master agent and one rail to every
 * worker agent it creates; each rail compresses the agent's model context
 * before a model call when the context is over budget. The master shares one
 * compaction state across turns, while every worker gets an isolated
 * session.</p>
 *
 * <p>Hosts that do not pass a port run without compaction.</p>
 *
 * @since 0.1.17
 */
public interface ContextCompactionPort {

    /**
     * The rail attached to the master agent, backed by the shared compaction state.
     *
     * @return a rail that never returns {@code null}
     */
    DeepAgentRail turnRail();

    /**
     * One rail for a freshly created worker agent, backed by an isolated session.
     *
     * @return a rail that never returns {@code null}
     */
    DeepAgentRail newSessionRail();
}

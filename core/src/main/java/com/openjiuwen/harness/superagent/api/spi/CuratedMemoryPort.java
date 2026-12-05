/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.Optional;

/**
 * Host-provided access to curated memory for the long-lived master session.
 *
 * <p>The engine calls {@link #beginTurn()} when a master turn starts and injects
 * the {@link #promptSnapshot() snapshot} into the turn's prompt. The memory tool
 * returned by {@link #masterMemoryTool()} is registered on the master agent so
 * the model can edit the curated files itself.</p>
 *
 * <p>Hosts that do not pass a port run the master without curated memory.</p>
 *
 * @since 0.1.17
 */
public interface CuratedMemoryPort {

    /**
     * Prepare the memory for the turn that is about to run.
     */
    void beginTurn();

    /**
     * Render the curated memory as prompt text.
     *
     * @return the snapshot text injected into the master's prompt
     */
    String promptSnapshot();

    /**
     * The tool the model uses to read and edit the curated memory.
     *
     * @return the master's memory tool, or empty when the host exposes none
     */
    Optional<Tool> masterMemoryTool();
}

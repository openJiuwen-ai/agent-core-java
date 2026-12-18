/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import java.util.concurrent.CompletionStage;

/**
 * Explicitly prepares an immutable, complete selection without changing any agent.
 *
 * @since 0.1.19
 */
public interface RemoteSkillRepository extends SkillRepository {
    /**
     * Prepares the configured selection, reusing a verified copy when available.
     *
     * @return completion with the verified host selection
     */
    CompletionStage<PreparedSkills> prepareAsync();

    /**
     * Rechecks the remote source and verifies the resulting selection.
     *
     * @return completion with the verified host selection
     */
    CompletionStage<PreparedSkills> refreshAsync();
}

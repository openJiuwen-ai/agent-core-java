/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import com.openjiuwen.harness.superagent.api.ProgressContract;

import java.util.List;
import java.util.Optional;

/**
 * Optional model judge used only when deterministic detectors are inconclusive.
 *
 * <p>The judge never grants capabilities and never overrides a deterministic
 * {@link Severity#VIOLATION}.</p>
 *
 * @since 0.1.17
 */
public interface SentinelJudge {

    /**
     * Judge a suspicious worker.
     *
     * @param observation worker observation
     * @param contract contract signed at dispatch time
     * @param signals signals that triggered the judge
     * @return verdict, or empty when no judge is available
     */
    Optional<SentinelVerdict> judge(WorkerObservation observation, ProgressContract contract,
                                    List<StallSignal> signals);
}

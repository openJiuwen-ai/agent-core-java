/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import com.openjiuwen.harness.superagent.api.ProgressContract;

import java.util.Optional;

/**
 * Deterministic, zero-model-cost liveness check.
 *
 * <p>Detectors must be cheap and side-effect free. A detector reports evidence;
 * it never intervenes and never mutates worker state.</p>
 *
 * @since 0.1.17
 */
public interface LivenessDetector {
    /**
     * Stable detector identifier used in audit records.
     *
     * @return the stable detector identifier
     */
    String id();

    /**
     * Evaluate one observation.
     *
     * @param observation worker observation
     * @param contract contract signed at dispatch time
     * @return a signal when the detector fires, otherwise empty
     */
    Optional<StallSignal> evaluate(WorkerObservation observation, ProgressContract contract);
}

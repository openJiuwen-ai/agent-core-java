/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

/**
 * Action the sentinel asks the host to apply.
 *
 * <p>An intervention is a request, not a state mutation. The host applies it
 * through the existing {@code steer}/{@code requestAbort} surface so the
 * sentinel never writes worker state directly.</p>
 *
 * @since 0.1.17
 */
public sealed interface Intervention
        permits Intervention.Steer, Intervention.Restart, Intervention.Escalate,
        Intervention.Abort, Intervention.PauseDispatch {
    /**
     * Target worker or master identifier.
     *
     * @return the identifier of the worker or master this intervention targets
     */
    String workerId();

    /**
     * Human-readable reason.
     *
     * @return the reason for this intervention
     */
    String reason();

    /**
     * Detector that produced the evidence; {@code sentinel-policy} for policy decisions.
     *
     * @return the detector identifier that produced the evidence
     */
    String detectorId();

    /** Ask the worker to change course without restarting it. */
    record Steer(String workerId, String reason, String detectorId, String message) implements Intervention {
    }

    /** Restart the worker from a checkpoint. */
    record Restart(String workerId, String reason, String detectorId, String checkpointId) implements Intervention {
    }

    /** Hand the decision to the user. */
    record Escalate(String workerId, String reason, String detectorId) implements Intervention {
    }

    /** Stop the worker. Irreversible; always audited. */
    record Abort(String workerId, String reason, String detectorId) implements Intervention {
    }

    /** Stop accepting new dispatches; running workers continue. */
    record PauseDispatch(String workerId, String reason, String detectorId) implements Intervention {
    }
}

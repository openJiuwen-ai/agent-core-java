/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

/**
 * Who produced an outgoing message.
 *
 * <p>Attribution is explicit rather than model-written: a user must be able to
 * tell whether a message came from one worker, from a team, or from the
 * master's summary.</p>
 *
 * @param workerId worker identifier, or {@code null}
 * @param workerTitle human-readable worker title, or {@code null}
 * @param teamName team name for team workers, or {@code null}
 * @param viaMaster whether this is the master's summary
 * @since 0.1.17
 */
public record DeliveryActor(String workerId, String workerTitle, String teamName, boolean viaMaster) {

    /** The master itself. */
    public static DeliveryActor master() {
        return new DeliveryActor(null, null, null, true);
    }

    /** A solo worker. */
    public static DeliveryActor worker(String workerId, String title) {
        return new DeliveryActor(workerId, title, null, false);
    }

    /** A team; members stay internal. */
    public static DeliveryActor team(String workerId, String teamName) {
        return new DeliveryActor(workerId, null, teamName, false);
    }
}

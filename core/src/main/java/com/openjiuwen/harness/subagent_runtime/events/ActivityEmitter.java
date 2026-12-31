/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.events;

import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Emits subagent activity milestones to the parent session stream.
 *
 * <p>Mirrors {@code ActivityEmitter} in
 * {@code openjiuwen/harness/subagent_runtime/activity_events.py}: it builds the external payload
 * and hands it to {@link SubagentEventDispatcher}, which owns ordering, the bounded queue and the
 * write-failure circuit breaker. Python needs a per-emitter drain task for that; the Java
 * dispatcher does it once for all three event kinds.</p>
 *
 * @since 0.1.19
 */
public final class ActivityEmitter {

    /** Event type of one subagent activity milestone. */
    public static final String SUBAGENT_ACTIVITY_EVENT_TYPE = "subagent_activity";

    private final SubagentEventDispatcher dispatcher;

    /**
     * Creates an emitter writing through the given dispatcher.
     *
     * @param dispatcher ordered parent-stream dispatcher
     */
    public ActivityEmitter(SubagentEventDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /**
     * Builds the external activity payload.
     *
     * @param activity projected activity, may be {@code null}
     * @return activity map, empty when {@code null}
     */
    public static Map<String, Object> buildActivityPayload(SubagentActivity activity) {
        return activity == null ? new LinkedHashMap<>() : activity.toMap();
    }

    /**
     * Offers one activity milestone to the parent session stream.
     *
     * @param activity projected activity; ignored when {@code null} or the channel is disabled
     */
    public void emit(SubagentActivity activity) {
        if (activity == null || dispatcher == null) {
            return;
        }
        dispatcher.offerActivity(activity);
    }

    /**
     * Reports whether the activity channel stopped after repeated write failures.
     *
     * @return {@code true} once the channel was disabled
     */
    public boolean disabled() {
        return dispatcher != null && dispatcher.activityDisabled();
    }

    /**
     * Returns how many activity events the dispatcher evicted to stay within its bound.
     *
     * @return cumulative drop count
     */
    public int dropped() {
        return dispatcher == null ? 0 : dispatcher.droppedActivities();
    }
}

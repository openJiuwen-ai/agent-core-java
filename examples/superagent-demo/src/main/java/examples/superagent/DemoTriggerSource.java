/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.openjiuwen.harness.superagent.api.spi.TriggerSource;
import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TriggerKind;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A trigger source the demo controls by hand.
 *
 * <p>A real source adapts one transport (IM, scheduler, code platform): it
 * normalizes platform events into {@link Trigger}s and pushes them into the
 * sink the service hands out at start. This demo source holds the sink so the
 * scenario can emit a scheduled-tick trigger at a chosen moment and show the
 * deterministic fast path routing it to the Master.</p>
 */
final class DemoTriggerSource implements TriggerSource {

    /** Stable source identifier used by the fast-path rules. */
    static final String SOURCE_ID = "console.scheduler";

    private volatile Consumer<Trigger> sink;

    @Override
    public String sourceId() {
        return SOURCE_ID;
    }

    @Override
    public void start(Consumer<Trigger> sink) {
        this.sink = sink;
    }

    @Override
    public void stop() {
        sink = null;
    }

    /**
     * Push one trigger into the service's ingress.
     *
     * @param trigger trigger to deliver
     * @return {@code true} when the service had started this source
     */
    boolean emit(Trigger trigger) {
        Consumer<Trigger> current = sink;
        if (current == null) {
            return false;
        }
        current.accept(trigger);
        return true;
    }

    /**
     * Build the scheduled-tick trigger the scenario sends.
     *
     * @param text reminder text the Master will see
     * @param occurredAt time the tick happened
     * @return the trigger
     */
    static Trigger reminder(String text, Instant occurredAt) {
        return new Trigger(
                "trigger-" + occurredAt.toEpochMilli(),
                SOURCE_ID,
                TriggerKind.SCHEDULED_TICK,
                occurredAt,
                new Trigger.ThreadRef("console", ConsoleHost.SESSION, false),
                new Trigger.Actor("demo-scheduler", "demo scheduler", false),
                List.of(Trigger.ContentPart.text(text)),
                Map.of(),
                new Trigger.Provenance(TrustLevel.TRUSTED_INTERNAL, "console", List.of(), null),
                null);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.store;

import com.openjiuwen.harness.superagent.api.TaskView;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.core.common.logging.Loggers;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Reconciles persisted state after a restart.
 *
 * <p>State and compute are separated, so a restart can find "running" workers
 * that no process is actually executing. Leaving them running would make the
 * Master wait forever, so they are marked {@link WorkerState#STALLED} with an
 * explicit reason.</p>
 *
 * <p>This assumes one active Master per store, which the deployment contract
 * requires (4.5.6). Running it against a shared store while another instance is
 * alive would rewrite that instance's live workers.</p>
 *
 * @since 0.1.17
 */
public final class StateRecovery {
    private final Clock clock;

    /**
     * Create a reconciler using the system clock.
     */
    public StateRecovery() {
        this(Clock.systemUTC());
    }

    /**
     * Create a reconciler.
     *
     * @param clock clock used for the recovery timestamp
     */
    public StateRecovery(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Mark orphaned non-terminal workers as stalled.
     *
     * @param store persistent state
     * @return recovery report
     */
    public Report recover(SuperAgentStore store) {
        Instant now = clock.instant();
        List<WorkerSnapshot> recovered = new ArrayList<>();
        int active = 0;
        for (WorkerSnapshot snapshot : store.workers()) {
            if (snapshot.state().isTerminal()) {
                active++;
                continue;
            }
            WorkerSnapshot stalled = new WorkerSnapshot(
                    snapshot.workerId(),
                    snapshot.kind(),
                    WorkerState.STALLED,
                    snapshot.title(),
                    snapshot.workspace(),
                    snapshot.taskId(),
                    "recovered after restart at " + now + "; no process was executing this worker",
                    snapshot.startedAt(),
                    now);
            store.saveWorker(stalled);
            if (stalled.taskId() != null && !stalled.taskId().isBlank()) {
                store.saveTask(new TaskView(stalled.taskId(), stalled.title(), WorkerState.STALLED,
                        List.of(stalled.workerId()), List.of(), now));
            }
            recovered.add(stalled);
        }
        if (!recovered.isEmpty()) {
            Loggers.AGENT.warning("superagent recovery marked " + recovered.size()
                    + " orphaned worker(s) as STALLED");
        }
        return new Report(recovered, active);
    }

    /**
     * Recovery outcome.
     *
     * @param recovered workers marked stalled
     * @param active number of already-terminal workers observed
     */
    public record Report(List<WorkerSnapshot> recovered, int active) {

        public Report {
            recovered = recovered == null ? List.of() : List.copyOf(recovered);
        }

        /**
         * Number of recovered workers.
         *
         * @return the number of workers that were marked stalled by this recovery
         */
        public int recoveredCount() {
            return recovered.size();
        }
    }
}

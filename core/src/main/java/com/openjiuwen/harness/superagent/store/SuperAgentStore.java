/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.store;

import com.openjiuwen.harness.superagent.api.TaskView;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;

import java.util.List;
import java.util.Optional;

/**
 * Durable state for workers and tasks.
 *
 * <p>State lives outside the runtime process so a restart can rebuild what was
 * in flight. Implementations must be safe for concurrent callers.</p>
 *
 * @since 0.1.17
 */
public interface SuperAgentStore {
    /**
     * Saves or updates the durable snapshot of a worker.
     *
     * @param snapshot the worker snapshot to persist
     */
    void saveWorker(WorkerSnapshot snapshot);

    /**
     * Returns the durable snapshot of a worker.
     *
     * @param workerId the worker identifier
     * @return the worker snapshot if present, otherwise an empty optional
     */
    Optional<WorkerSnapshot> worker(String workerId);

    /**
     * Returns all persisted worker snapshots.
     *
     * @return all worker snapshots, never {@code null}
     */
    List<WorkerSnapshot> workers();

    /**
     * Removes the durable snapshot of a worker.
     *
     * @param workerId the worker identifier
     */
    void removeWorker(String workerId);

    /**
     * Saves or updates the durable view of a task.
     *
     * @param view the task view to persist
     */
    void saveTask(TaskView view);

    /**
     * Returns the durable view of a task.
     *
     * @param taskId the task identifier
     * @return the task view if present, otherwise an empty optional
     */
    Optional<TaskView> task(String taskId);

    /**
     * Returns all persisted task views.
     *
     * @return all task views, never {@code null}
     */
    List<TaskView> tasks();
}

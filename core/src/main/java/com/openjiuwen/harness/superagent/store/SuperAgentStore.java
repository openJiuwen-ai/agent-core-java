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

    void saveWorker(WorkerSnapshot snapshot);

    Optional<WorkerSnapshot> worker(String workerId);

    List<WorkerSnapshot> workers();

    void removeWorker(String workerId);

    void saveTask(TaskView view);

    Optional<TaskView> task(String taskId);

    List<TaskView> tasks();
}

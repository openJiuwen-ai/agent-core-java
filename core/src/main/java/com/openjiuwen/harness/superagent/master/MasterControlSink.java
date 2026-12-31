/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.master;

import com.openjiuwen.harness.superagent.api.DispatchResult;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerSpec;

import java.util.List;
import java.util.Map;

/**
 * Actions the master can request through its control tools.
 *
 * <p>Implementations validate and execute; the master only proposes.</p>
 *
 * @since 0.1.17
 */
public interface MasterControlSink {
    /**
     * Dispatch one task to a new worker.
     *
     * @param title worker title
     * @param spec worker description
     * @param contract progress contract for the task
     * @return dispatch result as acknowledged by the runtime
     */
    DispatchResult dispatch(String title, WorkerSpec spec, ProgressContract contract);

    /**
     * Send one reply text to the user on the master channel.
     *
     * @param text reply text
     * @param isFinalReply {@code true} when this reply completes the master turn
     */
    void reply(String text, boolean isFinalReply);

    /**
     * Ask the user a question with selectable options.
     *
     * @param question question text
     * @param options selectable option texts; may be empty for free-form answers
     */
    void ask(String question, List<String> options);

    /**
     * Cancel one running worker.
     *
     * @param workerId worker identifier
     * @return {@code true} when a running worker was cancelled
     */
    boolean cancel(String workerId);

    /**
     * List the current worker snapshots.
     *
     * @return snapshots of all workers owned by this master
     */
    List<WorkerSnapshot> workers();

    /**
     * Deliver files to the user as downloadable attachments.
     *
     * <p>The master calls this after a worker reports that it produced files
     * (e.g. generated images) so that file delivery is funnelled through the
     * master, consistent with {@code reply} and {@code ask}.</p>
     *
     * @param filePaths absolute file paths to deliver
     * @return result map with success status and file descriptors
     */
    Map<String, Object> sendFile(List<String> filePaths);
}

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

    DispatchResult dispatch(String title, WorkerSpec spec, ProgressContract contract);

    void reply(String text, boolean finalReply);

    void ask(String question, List<String> options);

    boolean cancel(String workerId);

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

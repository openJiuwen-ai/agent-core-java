/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.util.List;

/**
 * Structured decision produced by the master.
 *
 * <p>Decisions are data, not free text. The runtime validates and executes them;
 * the master never creates workers or sessions itself.</p>
 *
 * @since 0.1.17
 */
public sealed interface DispatchDecision {
    /**
     * Why the master decided this; recorded for audit.
     *
     * @return the recorded reason; never {@code null}
     */
    String reason();

    /** Dispatch a task to a new worker. */
    record DispatchTask(String title, WorkerSpec spec, ProgressContract contract)
            implements DispatchDecision {
        @Override
        public String reason() {
            return title;
        }
    }

    /** Reply to the user without dispatching. */
    record ReplyUser(String text, String targetId, boolean isFinalReply, String reason)
            implements DispatchDecision {
    }

    /** Ask the user a question and stop this turn. */
    record AskUser(String question, List<String> options, String reason) implements DispatchDecision {
        public AskUser {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    /** Deliver files to the user as downloadable attachments. */
    record SendFile(List<String> filePaths, String reason) implements DispatchDecision {
        public SendFile {
            filePaths = filePaths == null ? List.of() : List.copyOf(filePaths);
        }
    }

    /** Cancel a running worker. */
    record CancelWorker(String workerId, String reason) implements DispatchDecision {
    }

    /** Defer the input; it will be reconsidered in a later turn. */
    record Defer(String reason) implements DispatchDecision {
    }

    /** Do nothing. */
    record Noop(String reason) implements DispatchDecision {
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DispatchContractTest {

    @TempDir
    Path workspace;

    @Test
    void dispatchTaskUsesTitleAsAuditReason() {
        WorkerSpec spec = new WorkerSpec("w-1", WorkerKind.SOLO_AGENT, "fix login", workspace,
                "fix the login page", List.of("exec"), "code", null, Map.of());
        ProgressContract contract = contract();
        DispatchDecision.DispatchTask task =
                new DispatchDecision.DispatchTask("fix login", spec, contract);

        assertThat(task).isInstanceOf(DispatchDecision.class);
        assertThat(task.reason()).isEqualTo("fix login");
        assertThat(task.title()).isEqualTo("fix login");
        assertThat(task.spec()).isSameAs(spec);
        assertThat(task.contract()).isSameAs(contract);
    }

    @Test
    void replyUserCarriesTargetAndFinalFlag() {
        DispatchDecision.ReplyUser reply =
                new DispatchDecision.ReplyUser("build is green", "im-thread-1", true, "answer only");

        assertThat(reply.text()).isEqualTo("build is green");
        assertThat(reply.targetId()).isEqualTo("im-thread-1");
        assertThat(reply.isFinalReply()).isTrue();
        assertThat(reply.reason()).isEqualTo("answer only");
    }

    @Test
    void askUserDefaultsAndCopiesOptions() {
        DispatchDecision.AskUser defaults =
                new DispatchDecision.AskUser("which branch?", null, "ambiguous");
        assertThat(defaults.options()).isEmpty();

        List<String> options = new ArrayList<>(List.of("main"));
        DispatchDecision.AskUser ask =
                new DispatchDecision.AskUser("which branch?", options, "ambiguous");
        options.add("release");
        assertThat(ask.options()).containsExactly("main");
        assertThatThrownBy(() -> ask.options().add("dev"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(ask.reason()).isEqualTo("ambiguous");
    }

    @Test
    void cancelWorkerCarriesTargetAndReason() {
        DispatchDecision.CancelWorker cancel =
                new DispatchDecision.CancelWorker("w-9", "superseded by newer task");

        assertThat(cancel.workerId()).isEqualTo("w-9");
        assertThat(cancel.reason()).isEqualTo("superseded by newer task");
    }

    @Test
    void deferAndNoopPreserveReasons() {
        assertThat(new DispatchDecision.Defer("waiting for CI").reason())
                .isEqualTo("waiting for CI");
        assertThat(new DispatchDecision.Noop("nothing to do").reason())
                .isEqualTo("nothing to do");
    }

    @Test
    void acceptedResultCarriesSignedContract() {
        ProgressContract contract = contract();
        DispatchResult result = DispatchResult.accepted("w-1", contract);

        assertThat(result.status()).isEqualTo(DispatchResult.DispatchStatus.ACCEPTED);
        assertThat(result.reason()).isEqualTo(DispatchResult.RejectReason.NONE);
        assertThat(result.workerId()).isEqualTo("w-1");
        assertThat(result.detail()).isNull();
        assertThat(result.contract()).isSameAs(contract);
        assertThat(result.isAdmitted()).isTrue();
    }

    @Test
    void queuedResultUsesPositionAsDetail() {
        ProgressContract contract = contract();
        DispatchResult result = DispatchResult.queued("w-1", "3", contract);

        assertThat(result.status()).isEqualTo(DispatchResult.DispatchStatus.QUEUED);
        assertThat(result.detail()).isEqualTo("3");
        assertThat(result.contract()).isSameAs(contract);
        assertThat(result.reason()).isEqualTo(DispatchResult.RejectReason.NONE);
        assertThat(result.isAdmitted()).isTrue();
    }

    @Test
    void rejectedResultClearsWorkerAndContract() {
        DispatchResult result = DispatchResult.rejected(
                DispatchResult.RejectReason.WRITE_CONFLICT, "w-2 touches src/main/A.java");

        assertThat(result.status()).isEqualTo(DispatchResult.DispatchStatus.REJECTED);
        assertThat(result.reason()).isEqualTo(DispatchResult.RejectReason.WRITE_CONFLICT);
        assertThat(result.workerId()).isNull();
        assertThat(result.contract()).isNull();
        assertThat(result.detail()).isEqualTo("w-2 touches src/main/A.java");
        assertThat(result.isAdmitted()).isFalse();
    }

    @Test
    void rejectionReasonsAreStableIdentifiers() {
        assertThat(DispatchResult.RejectReason.values()).containsExactly(
                DispatchResult.RejectReason.NONE,
                DispatchResult.RejectReason.WRITE_CONFLICT,
                DispatchResult.RejectReason.BUDGET_EXCEEDED,
                DispatchResult.RejectReason.MODE_UNSUPPORTED,
                DispatchResult.RejectReason.WORKER_LIMIT,
                DispatchResult.RejectReason.DUPLICATE,
                DispatchResult.RejectReason.INVALID_SPEC);
        assertThat(DispatchResult.RejectReason.valueOf("WORKER_LIMIT"))
                .isEqualTo(DispatchResult.RejectReason.WORKER_LIMIT);
    }

    @Test
    void dispatchStatusesAreStable() {
        assertThat(DispatchResult.DispatchStatus.values()).containsExactly(
                DispatchResult.DispatchStatus.ACCEPTED,
                DispatchResult.DispatchStatus.QUEUED,
                DispatchResult.DispatchStatus.REJECTED);
    }

    private static ProgressContract contract() {
        return new ProgressContract("task-1", List.of(), Duration.ofMinutes(5),
                null, null, "tests pass");
    }
}

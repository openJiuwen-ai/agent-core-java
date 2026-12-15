/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentInputTest {

    private static final Instant NOW = Instant.parse("2026-11-20T08:00:00Z");

    @TempDir
    Path workspace;

    @Test
    void textOnlyRequestIsOriginatedByUserAndTrusted() {
        AgentInput.UserRequest request = new AgentInput.UserRequest(
                "r-1", "alice", "im.feishu", "fix the build", workspace);

        assertThat(request.origin()).isEqualTo(AgentInput.RequestOrigin.USER);
        assertThat(request.requestId()).isEqualTo("r-1");
        assertThat(request.tenantId()).isNull();
        assertThat(request.userId()).isEqualTo("alice");
        assertThat(request.channelId()).isEqualTo("im.feishu");
        assertThat(request.text()).isEqualTo("fix the build");
        assertThat(request.workspace()).isEqualTo(workspace);
        assertThat(request.trust()).isEqualTo(TrustLevel.TRUSTED_OWNER);
        assertThat(request.metadata()).isEmpty();
        assertThat(request.parts()).hasSize(1);
        assertThat(request.parts().get(0).kind()).isEqualTo("text");
        assertThat(request.parts().get(0).text()).isEqualTo("fix the build");
    }

    @Test
    void userRequestFillsDefaultsForOptionalFields() {
        AgentInput.UserRequest request = new AgentInput.UserRequest(
                "r-2", "tenant-a", "bob", "ssh", "run tests", null, workspace, null, null);

        assertThat(request.parts()).isEmpty();
        assertThat(request.metadata()).isEmpty();
        assertThat(request.trust()).isEqualTo(TrustLevel.TRUSTED_OWNER);
    }

    @Test
    void userRequestCopiesPartsDefensively() {
        List<Trigger.ContentPart> parts = new ArrayList<>(List.of(Trigger.ContentPart.text("one")));
        AgentInput.UserRequest request = new AgentInput.UserRequest(
                "r-3", null, "alice", "im.a", "one", parts, workspace,
                TrustLevel.TRUSTED_INTERNAL, Map.of());

        parts.add(Trigger.ContentPart.text("two"));

        assertThat(request.parts()).hasSize(1);
        assertThatThrownBy(() -> request.parts().add(Trigger.ContentPart.text("three")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void userRequestCopiesMetadataDefensively() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("traceId", "t-1");
        AgentInput.UserRequest request = new AgentInput.UserRequest(
                "r-4", null, "alice", "im.a", "hello", List.of(), workspace,
                TrustLevel.TRUSTED_OWNER, metadata);

        metadata.put("injected", "value");

        assertThat(request.metadata()).containsOnlyKeys("traceId");
        assertThatThrownBy(() -> request.metadata().put("other", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void triggerBatchOriginatesFromEventsAndDefaultsToEmpty() {
        AgentInput.TriggerBatch batch = new AgentInput.TriggerBatch(null, NOW);

        assertThat(batch.origin()).isEqualTo(AgentInput.RequestOrigin.EVENT);
        assertThat(batch.triggers()).isEmpty();
        assertThat(batch.mergedAt()).isEqualTo(NOW);
    }

    @Test
    void workerReportOriginatesFromWorkersAndCopiesArtifacts() {
        List<String> artifacts = new ArrayList<>(List.of("reports/out.txt"));
        AgentInput.WorkerReport report = new AgentInput.WorkerReport(
                "w-1", "COMPLETED", "done", artifacts, NOW);

        artifacts.add("reports/other.txt");

        assertThat(report.origin()).isEqualTo(AgentInput.RequestOrigin.WORKER);
        assertThat(report.workerId()).isEqualTo("w-1");
        assertThat(report.status()).isEqualTo("COMPLETED");
        assertThat(report.artifacts()).containsExactly("reports/out.txt");
        assertThatThrownBy(() -> report.artifacts().add("x"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(new AgentInput.WorkerReport("w-1", "COMPLETED", "done", null, NOW).artifacts())
                .isEmpty();
    }

    @Test
    void requestOriginEnumIsStable() {
        assertThat(AgentInput.RequestOrigin.values()).containsExactly(
                AgentInput.RequestOrigin.USER,
                AgentInput.RequestOrigin.EVENT,
                AgentInput.RequestOrigin.WORKER);
        assertThat(AgentInput.RequestOrigin.valueOf("EVENT")).isEqualTo(AgentInput.RequestOrigin.EVENT);
    }
}

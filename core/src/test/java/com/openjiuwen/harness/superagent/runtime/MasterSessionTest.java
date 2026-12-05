/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.superagent.api.AgentInput;
import com.openjiuwen.harness.superagent.api.spi.AgentFactoryPort;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener.StreamScope;
import com.openjiuwen.harness.superagent.api.spi.UserDeliveryPort;
import com.openjiuwen.harness.superagent.delivery.DeliveryDispatcher;
import com.openjiuwen.harness.superagent.store.SuperAgentStore;
import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TriggerKind;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;
import com.openjiuwen.harness.superagent.worker.ContractSigner;
import com.openjiuwen.harness.superagent.worker.WorkerEventSink;
import com.openjiuwen.harness.superagent.worker.WriteIntentRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class MasterSessionTest {

    private static final String TASK_ID = "image-gen-demo-1";
    private static final String WORKER_ID = "w-image-gen-1";
    private static final String REPORTED_PATH = "C:/agent/workspace/generated.jpg";

    @TempDir
    Path workspace;

    private final List<UserDeliveryPort.DeliveryMessage> messages = new ArrayList<>();
    /** Delivery-port and listener calls in call order. */
    private final List<String> timeline = new ArrayList<>();

    @Test
    void reportTurnStillDeliversTheTextAfterSendingFiles() throws IOException {
        Path image = Files.createFile(workspace.resolve("generated.jpg"));
        MasterSession master = master(answering("图片已生成。", new ArrayList<>()));

        Map<String, Object> prepared = master.sendFile(List.of(image.toString()));
        String output = master.turn(report(List.of(image.toString())));

        assertThat(prepared).containsEntry("success", true);
        assertThat(output).isEqualTo("图片已生成。");
        assertThat(messages).hasSize(1);
        UserDeliveryPort.DeliveryMessage message = messages.get(0);
        assertThat(message.text()).isEqualTo("图片已生成。");
        assertThat(message.source()).isEqualTo(DeliveryDispatcher.SOURCE_RESULT);
        assertThat(message.isFinalReply()).isTrue();
        assertThat(message.proactiveRecId()).isEqualTo(TASK_ID + "#1");
    }

    @Test
    void turnEndIsReportedAfterTheClosingMessage() {
        MasterSession master = master(answering("已收到。", new ArrayList<>()));

        master.turn(new AgentInput.UserRequest("req-1", "local", "web", "生成一张图片", workspace));
        master.turn(report(List.of()));

        assertThat(timeline).containsExactly(
                "deliver:已收到。", "turn-end:user=true", "deliver:已收到。", "turn-end:user=false");
        assertThat(messages).satisfiesExactly(
                delivered -> assertThat(delivered.source()).isEqualTo(DeliveryDispatcher.SOURCE_REPLY),
                delivered -> assertThat(delivered.source()).isEqualTo(DeliveryDispatcher.SOURCE_RESULT));
    }

    @Test
    void workerReportArtifactsAreRenderedIntoTheMasterInput() {
        List<Object> queries = new ArrayList<>();
        MasterSession master = master(answering("好的。", queries));

        master.turn(report(List.of(REPORTED_PATH, " ")));
        master.turn(report(List.of()));

        assertThat(String.valueOf(queries.get(0)))
                .contains("交付文件：" + REPORTED_PATH)
                .contains("\n[artifacts]\n- " + REPORTED_PATH)
                .doesNotContain("\n-  ");
        assertThat(String.valueOf(queries.get(1))).doesNotContain("[artifacts]");
    }

    private MasterSession master(DeepAgent agent) {
        UserDeliveryPort port = message -> {
            messages.add(message);
            timeline.add("deliver:" + message.text());
        };
        AgentStreamListener listener = new AgentStreamListener() {
            @Override
            public void onChunk(StreamScope scope, String type, int index, Map<String, Object> payload) {
                timeline.add("chunk:" + type);
            }

            @Override
            public void onTurnEnd(StreamScope scope) {
                timeline.add("turn-end:user=" + scope.isUserTurn());
            }
        };
        WorkerSupervisor supervisor = new WorkerSupervisor(mock(AgentFactoryPort.class), new ContractSigner(),
                new WriteIntentRegistry(), mock(SuperAgentStore.class), mock(WorkerEventSink.class), 1);
        return new MasterSession("master", agent, "session-1", supervisor, new DeliveryDispatcher(port, null),
                "web", "session-1", listener, workspace);
    }

    private static DeepAgent answering(String text, List<Object> queries) {
        DeepAgent agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(new AgentCard("master", "master", "master"));
        when(agent.stream(anyMap(), any(AgentSessionApi.class))).thenAnswer(invocation -> {
            Map<?, ?> inputs = invocation.getArgument(0);
            queries.add(inputs.get("query"));
            return List.<Object>of(new OutputSchema("answer", 0, Map.of("output", text))).iterator();
        });
        return agent;
    }

    private static AgentInput.TriggerBatch report(List<String> artifacts) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("state", "COMPLETED");
        attributes.put("artifacts", artifacts);
        attributes.put("task_id", TASK_ID);
        attributes.put("worker_id", WORKER_ID);
        String triggerId = "superagent.worker:" + WORKER_ID + ":1";
        Trigger trigger = new Trigger(triggerId, "superagent.worker", TriggerKind.BACKGROUND_RESULT,
                Instant.parse("2026-11-26T08:08:42Z"), new Trigger.ThreadRef("worker", WORKER_ID, false),
                new Trigger.Actor(WORKER_ID, WORKER_ID, true),
                List.of(Trigger.ContentPart.text("交付文件：" + REPORTED_PATH)), attributes,
                new Trigger.Provenance(TrustLevel.TRUSTED_INTERNAL, "superagent", List.of(), null), triggerId);
        return new AgentInput.TriggerBatch(List.of(trigger), Instant.parse("2026-11-26T08:08:42Z"));
    }
}

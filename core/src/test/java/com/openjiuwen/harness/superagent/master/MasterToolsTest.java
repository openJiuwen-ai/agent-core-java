/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.master;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link MasterTools}.
 *
 * <p>Verifies that the master tool set includes {@code send_file_to_user}
 * alongside the existing control tools, so the master can deliver files
 * produced by workers without delegating to a worker.
 */
class MasterToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A no-op sink that records calls for assertion. */
    private static final class RecordingSink implements MasterControlSink {
        final List<String> replies = new ArrayList<>();
        final List<List<String>> fileBatches = new ArrayList<>();

        @Override
        public com.openjiuwen.harness.superagent.api.DispatchResult dispatch(
                String title, com.openjiuwen.harness.superagent.api.WorkerSpec spec,
                com.openjiuwen.harness.superagent.api.ProgressContract contract) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void reply(String text, boolean finalReply) {
            replies.add(text);
        }

        @Override
        public void ask(String question, List<String> options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean cancel(String workerId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<com.openjiuwen.harness.superagent.api.WorkerSnapshot> workers() {
            return List.of();
        }

        @Override
        public Map<String, Object> sendFile(List<String> filePaths) {
            fileBatches.add(filePaths);
            return Map.of("success", true, "status", "prepared", "files", List.of());
        }
    }

    @Test
    void toolSetIncludesSendFileToUser() {
        var tools = MasterTools.create(new RecordingSink());
        var names = tools.stream().map(t -> t.getCard().getName()).toList();
        assertThat(names).contains(
                MasterTools.DISPATCH_TASK,
                MasterTools.REPLY_USER,
                MasterTools.ASK_USER,
                MasterTools.SEND_FILE_TO_USER,
                MasterTools.CANCEL_WORKER,
                MasterTools.LIST_WORKERS);
    }

    private static com.openjiuwen.core.foundation.tool.Tool sendFileTool(RecordingSink sink) {
        return MasterTools.create(sink).stream()
                .filter(t -> MasterTools.SEND_FILE_TO_USER.equals(t.getCard().getName()))
                .findFirst().orElseThrow();
    }

    @Test
    void sendFileAcceptsSinglePathString() throws Exception {
        RecordingSink sink = new RecordingSink();
        com.openjiuwen.core.foundation.tool.Tool tool = sendFileTool(sink);
        String path = Path.of("/tmp", "elephant.jpg").toString();

        tool.invoke(Map.of("abs_file_path_list", path), Map.of());

        assertThat(sink.fileBatches).hasSize(1);
        assertThat(sink.fileBatches.get(0)).containsExactly(path);
    }

    @Test
    void sendFileAcceptsJsonArrayString() throws Exception {
        RecordingSink sink = new RecordingSink();
        com.openjiuwen.core.foundation.tool.Tool tool = sendFileTool(sink);
        String pathA = Path.of("/tmp", "a.jpg").toString();
        String pathB = Path.of("/tmp", "b.jpg").toString();
        String jsonArray = MAPPER.valueToTree(List.of(pathA, pathB)).toString();

        tool.invoke(Map.of("abs_file_path_list", jsonArray), Map.of());

        assertThat(sink.fileBatches).hasSize(1);
        assertThat(sink.fileBatches.get(0)).containsExactly(pathA, pathB);
    }

    @Test
    void sendFileFallsBackToEmptyForBlankOrMalformedInput() throws Exception {
        RecordingSink sink = new RecordingSink();
        com.openjiuwen.core.foundation.tool.Tool tool = sendFileTool(sink);

        tool.invoke(Map.of("abs_file_path_list", "   "), Map.of());
        tool.invoke(Map.of("abs_file_path_list", "[invalid json"), Map.of());

        assertThat(sink.fileBatches).hasSize(2);
        assertThat(sink.fileBatches.get(0)).isEmpty();
        assertThat(sink.fileBatches.get(1)).isEmpty();
    }
}

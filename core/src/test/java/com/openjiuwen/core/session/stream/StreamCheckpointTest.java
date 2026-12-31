/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.session.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Verifies writer dispatch with and without a pending checkpoint. */
@Timeout(20)
class StreamCheckpointTest {
    private final StreamEmitter emitter = new StreamEmitter();
    private final StreamWriterManager manager = new StreamWriterManager(emitter);

    @Test
    void cleanupFailurePreservesClosedStreamAndOriginalFailure() {
        var saveFailure = new IllegalStateException("Save refused");
        var cleanupFailure = new IllegalStateException("Cleanup failed");
        emitter.checkpointFailed(saveFailure);
        emitter.close();
        emitter.checkpointFailed(cleanupFailure);
        assertTrue(emitter.isClosed());
        assertSame(saveFailure, emitter.streamFailure());
        assertEquals(List.of(cleanupFailure), List.of(saveFailure.getSuppressed()));
    }

    @Test
    void writersUsePublicEmitWithoutCheckpoint() {
        List<String> seen = new ArrayList<>();
        StreamEmitter custom = new StreamEmitter() {
            @Override
            public void emit(Object data) {
                if (data instanceof OutputSchema output) {
                    seen.add(output.getType());
                    super.emit(new OutputSchema(output.getType(), output.getIndex(), "mapped"));
                } else {
                    seen.add(data.getClass().getSimpleName());
                    super.emit(data);
                }
            }
        };
        StreamWriterManager writers = new StreamWriterManager(custom);
        writers.getOutputWriter().write(new OutputSchema("llm_output", 0, "delta"));
        writers.getOutputWriter().write(new OutputSchema("answer", 1, "result"));
        writers.getTraceWriter().write(new TraceSchema("trace", Map.of()));
        writers.getCustomWriter().write(new CustomSchema(Map.of()));
        custom.close();
        List<Object> items = writers.collectStreamOutput();
        assertEquals(4, items.size());
        assertEquals("mapped", ((OutputSchema) items.get(1)).getPayload());
        assertEquals(List.of("llm_output", "answer", "TraceSchema", "CustomSchema"), seen);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void writerProgressDoesNotConsumePermissionForCommittedAnswer(boolean reject) {
        List<String> invoked = new ArrayList<>();
        manager.addWriter(StreamMode.OUTPUT, new StreamWriter<OutputSchema>(emitter, OutputSchema.class,
                OutputSchema::fromMap) {
            @Override
            public void write(Object value) {
                invoked.add(((OutputSchema) value).getType());
                super.write(new OutputSchema("llm_output", 0, "progress"));
                super.write(new OutputSchema("answer", 1, "converted"));
            }
        });
        var failure = new IllegalStateException("Save refused");
        AgentSession session = new AgentSession("writer", null, null, manager, true, null) {
            @Override
            public boolean isCheckpointEnabled() {
                return true;
            }

            @Override
            public void commit() {
                if (reject) {
                    throw failure;
                }
            }
        };
        StreamCheckpoint checkpoint = StreamCheckpoint.begin(session).orElseThrow();
        session.writeFinalResult(new OutputSchema("answer", 0, "original"));
        assertTrue(invoked.isEmpty());
        checkpoint.finish(() -> { });
        checkpoint.finish(() -> fail("Repeated finish must not copy state twice"));
        Iterator<Object> stream = manager.streamIterator();
        if (reject) {
            assertTrue(invoked.isEmpty());
            assertSame(failure, assertThrows(BaseError.class, stream::hasNext).getCause());
        } else {
            assertEquals(List.of("answer"), invoked);
            assertEquals("progress", ((OutputSchema) stream.next()).getPayload());
            assertEquals("converted", ((OutputSchema) stream.next()).getPayload());
        }
        assertFalse(stream.hasNext());
    }
}

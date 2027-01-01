/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.modelclients;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Reads SSE lines lazily, ignoring a single UTF-8 BOM only at the start of the stream. */
final class SseLineReader implements Closeable {
    private final BufferedReader reader;
    private boolean isFirstLine = true;

    SseLineReader(InputStream inputStream) {
        reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
    }

    String readLine() throws IOException {
        String line = reader.readLine();
        if (!isFirstLine || line == null) {
            return line;
        }
        isFirstLine = false;
        return line.startsWith("\uFEFF") ? line.substring(1) : line;
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import java.nio.ByteBuffer;

/**
 * One bidirectional realtime session with the multimodal API.
 *
 * @since 0.1.17
 */
public interface RealtimeSession extends AutoCloseable {

    void sendAudio(ByteBuffer pcm, long timestampMs);

    void sendImage(ByteBuffer image, long timestampMs);

    void sendVideoFrame(ByteBuffer frame, long timestampMs);

    void sendText(String text);

    @Override
    void close();
}

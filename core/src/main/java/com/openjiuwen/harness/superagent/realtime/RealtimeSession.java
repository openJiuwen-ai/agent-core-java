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
    /**
     * Sends a chunk of PCM audio to the session.
     *
     * @param pcm the PCM audio payload to send
     * @param timestampMs the capture timestamp of the payload in milliseconds
     */
    void sendAudio(ByteBuffer pcm, long timestampMs);

    /**
     * Sends an image to the session.
     *
     * @param image the image payload to send
     * @param timestampMs the capture timestamp of the payload in milliseconds
     */
    void sendImage(ByteBuffer image, long timestampMs);

    /**
     * Sends one video frame to the session.
     *
     * @param frame the video frame payload to send
     * @param timestampMs the capture timestamp of the frame in milliseconds
     */
    void sendVideoFrame(ByteBuffer frame, long timestampMs);

    /**
     * Sends a text message to the session.
     *
     * @param text the text to send
     */
    void sendText(String text);

    @Override
    void close();
}

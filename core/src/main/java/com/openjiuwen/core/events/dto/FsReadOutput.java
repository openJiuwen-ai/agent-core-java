/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

/**
 * Output payload for {@code fs.read}.
 *
 * @param content   the file content as text
 * @param encoding  character encoding the content was decoded with
 * @param totalSize total file size in bytes
 */
public record FsReadOutput(String content, String encoding, long totalSize) {
}

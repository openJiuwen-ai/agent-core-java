/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.retro;

import java.time.Instant;
import java.util.List;

/**
 * Reusable handling procedure distilled from past episodes.
 *
 * <p>A playbook is procedural memory. It is a candidate only: the host must
 * review it before it becomes part of a prompt or a skill.</p>
 *
 * @param id stable identifier
 * @param title short title
 * @param trigger condition that makes the playbook applicable
 * @param steps ordered steps
 * @param evidence task identifiers and signals that produced the candidate
 * @param createdAt creation time
 * @since 0.1.17
 */
public record PlaybookCandidate(String id, String title, String trigger, List<String> steps,
                                List<String> evidence, Instant createdAt) {

    public PlaybookCandidate {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title must not be blank");
        }
        steps = steps == null ? List.of() : List.copyOf(steps);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }
}

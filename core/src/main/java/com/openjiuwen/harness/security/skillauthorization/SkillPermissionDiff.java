/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a skill overlay changes relative to the permissions in force.
 *
 * <ul>
 *   <li>{@code widened}: permissions the overlay relaxes; they take effect only once the user approves.</li>
 *   <li>{@code tightened}: permissions the overlay restricts; they also need the approval to take effect.</li>
 *   <li>{@code rejected}: declarations dropped because they would break a global or parent-path {@code deny}.</li>
 * </ul>
 *
 * <p>Mirrors {@code SkillPermissionDiff} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 *
 * @param widened relaxed permissions, shown first on the approval card
 * @param tightened restricted permissions, shown second
 * @param rejected dropped declarations, listed separately
 */
public record SkillPermissionDiff(List<String> widened, List<String> tightened, List<String> rejected) {
    /**
     * An empty diff.
     */
    public SkillPermissionDiff {
        widened = widened == null ? List.of() : List.copyOf(widened);
        tightened = tightened == null ? List.of() : List.copyOf(tightened);
        rejected = rejected == null ? List.of() : List.copyOf(rejected);
    }

    /**
     * Returns an empty diff.
     *
     * @return an empty diff
     */
    public static SkillPermissionDiff empty() {
        return new SkillPermissionDiff(List.of(), List.of(), List.of());
    }

    /**
     * Returns {@code true} when the overlay changes nothing, whether or not declarations were rejected.
     *
     * @return {@code true} when the overlay changes nothing, whether or not declarations were rejected
     */
    public boolean isEmpty() {
        return widened.isEmpty() && tightened.isEmpty();
    }

    /**
     * Returns the wire form used on the approval card.
     *
     * @return the wire form used on the approval card
     */
    public Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("widened", widened);
        result.put("tightened", tightened);
        result.put("rejected", rejected);
        return result;
    }
}

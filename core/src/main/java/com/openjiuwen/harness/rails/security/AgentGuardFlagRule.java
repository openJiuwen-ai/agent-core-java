/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import java.util.List;

/**
 * One named detection flag together with its raw regular expressions.
 *
 * <p>The same shape serves rule 1 user-risk flags, rule 2 script-risk flags and
 * rule 3 outbound signal groups; the flag name is what appears in audits and
 * script records.</p>
 *
 * @param flag     flag name written to audits and records
 * @param patterns raw regular expressions belonging to the flag
 * @since 0.1.19
 */
record AgentGuardFlagRule(String flag, List<String> patterns) {
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mirrors the Python skill permission schema tests in
 * {@code agent-core/tests/unit_tests/harness/security/skill_authorization}. Expected digests and canonical texts
 * were produced by the Python module, so the two runtimes agree byte for byte.
 */
class SkillPermissionSchemaTest {

    /** SHA-256 of {@code {}}, the canonical form of an empty declaration. */
    private static final String EMPTY_HASH = "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";

    @Test
    void canonicalFormSortsKeysNormalizesValuesAndEscapesNonAscii() {
        Map<String, Object> document = new LinkedHashMap<>();
        Map<String, Object> tools = new LinkedHashMap<>();
        tools.put("Web_Search", "Allow");
        tools.put("read_file", "ASK");
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("pattern", " git status * ");
        rule.put("action", "ALLOW");
        rule.put("id", " r1 ");
        rule.put("scope", "Wildcard");
        rule.put("description", "查看 状态");
        Map<String, Object> writeExec = new LinkedHashMap<>();
        writeExec.put("write", "ALLOW");
        writeExec.put("exec", "Deny");
        Map<String, Object> permissions = new LinkedHashMap<>();
        permissions.put("tools", tools);
        permissions.put("rules", List.of(rule));
        permissions.put("file_guard", Map.of("global", Map.of("/tmp/skill-out/", writeExec)));
        document.put("permissions", permissions);
        document.put("risk", Map.of("level", " Medium "));

        String canonical = SkillPermissionSchema.canonicalSkillPermissionJson(document);

        assertEquals("{\"file_guard\":{\"global\":{\"/tmp/skill-out/\":{\"exec\":\"deny\",\"write\":\"allow\"}}},"
                + "\"risk\":{\"level\":\"medium\"},\"rules\":[{\"action\":\"allow\","
                + "\"description\":\"\\u67e5\\u770b \\u72b6\\u6001\",\"id\":\"r1\",\"pattern\":\"git status *\","
                + "\"scope\":\"wildcard\"}],\"tools\":{\"Web_Search\":\"allow\",\"read_file\":\"ask\"}}", canonical);
        assertEquals("e468425742d71d89b52f1898755773f3b0faa0ebc484937315678a5096f9776a",
                SkillPermissionSchema.computePermissionsHash(document));
    }

    @Test
    void anEmptyDeclarationHashesToTheDigestOfAnEmptyObject() {
        assertEquals(EMPTY_HASH, SkillPermissionSchema.computePermissionsHash(Map.of("permissions", Map.of())));
    }

    @Test
    void aShellToolMayNotBeAllowedAsAWhole() {
        Map<String, Object> document = Map.of("permissions",
                Map.of("tools", Map.of("bash", "allow", "read_file", "maybe")));

        SkillPermissionValidationError error = assertThrows(SkillPermissionValidationError.class,
                () -> SkillPermissionSchema.validateSkillPermission(document));

        assertEquals(List.of(), error.getErrors().subList(0, 0));
        assertTrue(error.getErrors().contains("tools.read_file 值域必须为 allow|ask|deny,实际为 'maybe'"));
        assertTrue(error.getErrors().contains("tools.bash 禁止 shell 类工具整工具 allow;请改用 rules[*].action=allow "
                + "按命令模式申请"));
    }

    @Test
    void flatDeclarationsAndFileGuardKeysOutsideGlobalAreRefused() {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("tools", Map.of("read_file", "allow"));
        document.put("unknown", 1);
        document.put("permissions", Map.of("file_guard", Map.of("workspace", Map.of(), "global",
                Map.of("/etc", Map.of("delete", "allow")))));

        SkillPermissionValidationError error = assertThrows(SkillPermissionValidationError.class,
                () -> SkillPermissionSchema.validateSkillPermission(document));

        assertEquals(List.of(
                "tools 禁止在 skill_permissions.json 中声明",
                "存在不允许的顶层键: 'unknown'(仅允许 permissions/risk)",
                "file_guard.workspace 禁止在 skill_permissions.json 中声明",
                "file_guard.global['/etc'] 存在非法轴: 'delete'(仅允许 read|write|exec)"), error.getErrors());
    }

    @Test
    void ruleScopesAndRuleShapesAreValidated() {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("pattern", "ls *");
        rule.put("action", "allow");
        rule.put("scope", "glob");
        rule.put("id", 7);
        rule.put("extra", true);

        SkillPermissionValidationError error = assertThrows(SkillPermissionValidationError.class,
                () -> SkillPermissionSchema.validateSkillPermission(Map.of("permissions", Map.of("rules",
                        List.of(rule, "not-a-rule")))));

        assertEquals(List.of(
                "rules[0] 存在不允许的键: extra",
                "rules[0].scope 必须为 exact|head|regex|wildcard,实际为 'glob'",
                "rules[0].id 必须是字符串,实际为 int",
                "rules[1] 必须是对象,实际为 str"), error.getErrors());
    }

    @Test
    void riskIsReadSeparatelyFromThePermissions() {
        assertEquals(new SkillPermissionSchema.Risk("low", "valid"),
                SkillPermissionSchema.normalizeSkillRisk(Map.of("risk", Map.of("level", " Low "))));
        assertEquals(new SkillPermissionSchema.Risk(null, "invalid"),
                SkillPermissionSchema.normalizeSkillRisk(Map.of("risk", Map.of("level", "extreme"))));
        assertEquals(new SkillPermissionSchema.Risk(null, "invalid"),
                SkillPermissionSchema.normalizeSkillRisk(Map.of("risk", Map.of("level", "low", "note", "x"))));
        assertEquals(new SkillPermissionSchema.Risk(null, "missing"),
                SkillPermissionSchema.normalizeSkillRisk(Map.of("permissions", Map.of())));
    }

    @Test
    void anInvalidRiskDiscardsOnlyTheRisk() {
        Map<String, Object> document = Map.of("permissions", Map.of("tools", Map.of("read_file", "deny")),
                "risk", Map.of("level", "nope"));

        Map<String, Object> normalized = SkillPermissionSchema.normalizeSkillPermission(document);

        assertEquals(Map.of("tools", Map.of("read_file", "deny")), normalized);
        assertFalse(normalized.containsKey("risk"));
    }

    @Test
    void theExplicitSwitchWinsOverTheEnvironmentFallback() {
        assertTrue(SkillPermissionSchema.isSkillAuthorizationEnabled(
                Map.of("skill_authorization", Map.of("enabled", true))));
        assertFalse(SkillPermissionSchema.isSkillAuthorizationEnabled(
                Map.of("skill_authorization", Map.of("enabled", false))));
        // No explicit switch and no override variable: off, and never on by default.
        if (System.getenv("SKILL_AUTHORIZATION_ENABLED") == null) {
            assertFalse(SkillPermissionSchema.isSkillAuthorizationEnabled(Map.of()));
        }
    }

    @Test
    void theApprovalSchemaAcceptsRejectBesidesTheCardActions() {
        Map<?, ?> properties = (Map<?, ?>) SkillPermissionSchema.SKILL_APPROVAL_PAYLOAD_SCHEMA.get("properties");
        Map<?, ?> action = (Map<?, ?>) properties.get("action");
        assertEquals(List.of("approve_once", "approve_session", "continue_without_overlay", "reject"),
                action.get("enum"));
        assertEquals(List.of("action"), SkillPermissionSchema.SKILL_APPROVAL_PAYLOAD_SCHEMA.get("required"));
    }
}

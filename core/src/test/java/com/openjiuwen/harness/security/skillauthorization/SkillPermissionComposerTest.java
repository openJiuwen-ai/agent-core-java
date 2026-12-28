/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Verifies the three safety rules of the overlay composition against the Python composer. */
class SkillPermissionComposerTest {

    @Test
    void toolsNeverLiftADenyAndOnlyRaiseAskToAllow() {
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("tools", Map.of("read_file", "ask", "write_file", "deny", "web_search", "allow"));
        base.put("defaults", "ask");
        Map<String, Object> overlay = Map.of("tools", Map.of("read_file", "allow", "write_file", "allow",
                "web_search", "deny", "unconfigured", "allow", "send_email", "deny"));

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base, overlay);

        assertEquals("allow", tools(merged).get("read_file"));
        assertEquals("deny", tools(merged).get("write_file"), "a base deny cannot be changed");
        assertEquals("deny", tools(merged).get("web_search"), "a restriction takes effect at once");
        assertEquals("allow", tools(merged).get("unconfigured"), "an unconfigured tool takes the default, here ask, "
                + "which the declaration may raise");
        assertEquals("deny", tools(merged).get("send_email"));
        assertEquals("deny", tools(base).get("write_file"), "the base configuration is not modified");
    }

    @Test
    void aToolWithoutAnyBaseLevelIsNotRaised() {
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("tools", Map.of("read_file", "allow"));

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base,
                Map.of("tools", Map.of("other", "allow")));

        assertFalse(tools(merged).containsKey("other"), "no base level means no relaxation (fail closed)");
    }

    @Test
    void commandRulesAreAppendedOnceForEveryShellToolAndDeduplicatedByFingerprint() {
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("rules", new ArrayList<>(List.of(Map.of("pattern", "echo *", "action", "allow", "tools",
                List.of("bash")))));
        base.put("approval_overrides", List.of(Map.of("pattern", "rm -rf *", "action", "deny")));
        Map<String, Object> duplicate = Map.of("pattern", "echo *", "action", "allow", "scope", "wildcard");
        Map<String, Object> deniedElsewhere = Map.of("pattern", "rm -rf *", "action", "deny");
        Map<String, Object> fresh = Map.of("pattern", "git status", "action", "deny", "id", "block-status");

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base,
                Map.of("rules", List.of(duplicate, deniedElsewhere, fresh, Map.of("action", "allow"))));

        List<?> rules = (List<?>) merged.get("rules");
        assertEquals(2, rules.size(), "a rule the base already has, by fingerprint, is not appended twice");
        Map<?, ?> appended = (Map<?, ?>) rules.get(1);
        assertEquals("git status", appended.get("pattern"));
        assertEquals("block-status", appended.get("id"));
        assertEquals(List.of("bash", "create_terminal", "mcp_exec_command"), appended.get("tools"),
                "the appended copy names every shell tool the engine recognizes");
        assertEquals(1, ((List<?>) base.get("rules")).size(), "the base rules are not modified");
    }

    @Test
    void theRuleFingerprintIgnoresDisplayMetadataAndDerivesTheScope() {
        assertEquals(new SkillPermissionComposer.CommandRuleFingerprint("echo *", "allow", "head"),
                SkillPermissionComposer.commandRuleFingerprint(Map.of("pattern", "echo *", "action", "allow"))
                        .orElseThrow());
        assertEquals(new SkillPermissionComposer.CommandRuleFingerprint("echo *", "allow", "head"),
                SkillPermissionComposer.commandRuleFingerprint(Map.of("pattern", "echo *", "action", "allow",
                        "scope", "wildcard", "description", "ignored")).orElseThrow());
        assertEquals("regex", SkillPermissionComposer.commandRuleFingerprint(
                Map.of("pattern", "re:^ls .*", "action", "deny")).orElseThrow().scope());
        assertEquals("wildcard", SkillPermissionComposer.commandRuleFingerprint(
                Map.of("pattern", "git commit *", "action", "allow")).orElseThrow().scope(),
                "a head with a space stays wildcard");
        assertEquals("exact", SkillPermissionComposer.commandRuleFingerprint(
                Map.of("pattern", "ls", "action", "allow")).orElseThrow().scope());
        assertTrue(SkillPermissionComposer.commandRuleFingerprint(Map.of("pattern", " ", "action", "allow"))
                .isEmpty());
        assertTrue(SkillPermissionComposer.commandRuleFingerprint(Map.of("pattern", "ls", "action", "ask"))
                .isEmpty());
    }

    @Test
    void fileGuardDenyOnlyGrowsAndAllowCannotBreakAnAncestorDeny() {
        Map<String, Object> baseEntry = new LinkedHashMap<>();
        baseEntry.put("path", "/data");
        baseEntry.put("match", "prefix");
        baseEntry.put("read", "ask");
        baseEntry.put("write", "deny");
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("file_guard", Map.of("enabled", true, "paths", new ArrayList<>(List.of(baseEntry))));
        Map<String, Object> overlayGlobal = new LinkedHashMap<>();
        overlayGlobal.put("/data/inner", Map.of("write", "allow", "read", "allow"));
        overlayGlobal.put("/data", Map.of("read", "deny"));
        overlayGlobal.put("/logs", Map.of("exec", "deny"));

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base,
                Map.of("file_guard", Map.of("global", overlayGlobal)));

        List<?> paths = (List<?>) fileGuard(merged).get("paths");
        assertEquals(3, paths.size());
        Map<?, ?> inner = entry(paths, "/data/inner");
        assertEquals("deny", inner.get("write"), "the ancestor deny in the base is not broken");
        assertEquals("deny", inner.get("read"), "the deny this overlay declares for the ancestor is not broken "
                + "either");
        Map<?, ?> data = entry(paths, "/data");
        assertEquals("deny", data.get("read"), "deny only restricts");
        assertEquals("deny", data.get("write"));
        Map<?, ?> logs = entry(paths, "/logs");
        assertEquals("deny", logs.get("exec"));
        assertNull(logs.get("read"), "an undeclared axis is left to the defaults of the configuration");
    }

    @Test
    void aNewEntryInheritsTheDenyAxesOfItsAncestor() {
        Map<String, Object> baseEntry = Map.of("path", "/srv", "match", "prefix", "write", "deny");
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("file_guard", new LinkedHashMap<>(Map.of("paths", new ArrayList<>(List.of(baseEntry)))));

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base, Map.of("file_guard",
                Map.of("global", Map.of("/srv/app", Map.of("read", "allow")))));

        Map<?, ?> entry = entry((List<?>) fileGuard(merged).get("paths"), "/srv/app");
        assertEquals("allow", entry.get("read"));
        assertEquals("deny", entry.get("write"), "the longest-prefix rule would otherwise fall back to the default");
        assertEquals(true, fileGuard(merged).get("enabled"), "projecting a path switches the layer on");
    }

    @Test
    void anOverlayCannotBreakItsOwnAncestorDeny() {
        Map<String, Object> overlayGlobal = new LinkedHashMap<>();
        overlayGlobal.put("/a/b", Map.of("read", "allow"));
        overlayGlobal.put("/a", Map.of("read", "deny"));

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(new LinkedHashMap<>(),
                Map.of("file_guard", Map.of("global", overlayGlobal)));

        assertEquals("deny", entry((List<?>) fileGuard(merged).get("paths"), "/a/b").get("read"));
    }

    @Test
    void anExplicitlyDisabledFileGuardStaysDisabledAndAnEmptyOverlayCopiesTheBase() {
        Map<String, Object> base = new LinkedHashMap<>();
        Map<String, Object> fileGuard = new LinkedHashMap<>();
        fileGuard.put("enabled", false);
        base.put("file_guard", fileGuard);

        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base,
                Map.of("file_guard", Map.of("global", Map.of("/x", Map.of("read", "allow")))));

        assertEquals(false, fileGuard(merged).get("enabled"), "an explicit enabled=false is respected");
        Map<String, Object> copied = SkillPermissionComposer.composeSkillPermissions(base, null);
        assertEquals(base, copied);
        assertFalse(copied == base, "the result is always a new configuration");
    }

    @Test
    void theEngineLevelOfAPathFollowsTheLongestPrefixAndTheStrictestGlob() {
        List<Map<String, Object>> paths = List.of(
                Map.of("path", "/data", "match", "prefix", "read", "allow"),
                Map.of("path", "/data/secret", "match", "prefix", "write", "deny"),
                Map.of("path", "/data/*.log", "match", "glob", "read", "deny"));

        assertEquals("ask", SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/data/secret", "read",
                null, null).orElseThrow(), "the longest prefix entry wins and counts an axis it does not configure as ask");
        assertEquals("deny", SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/data/app.log", "read",
                null, null).orElseThrow(), "a glob deny wins over a prefix allow");
        assertEquals("deny", SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/data/secret", "write",
                null, null).orElseThrow());
        assertEquals("ask", SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/data/secret", "exec",
                null, null).orElseThrow(), "an axis an entry does not configure counts as ask");
        assertEquals("allow", SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/elsewhere", "read",
                Map.of("read", "allow"), null).orElseThrow(), "nothing matches, so the defaults decide");
        assertEquals("ask", SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/elsewhere", "read",
                null, null).orElseThrow());
        assertTrue(SkillPermissionComposer.effectiveFileGuardAxisLevel(paths, "/x", "delete", null, null)
                .isEmpty());
        String workspaceRoot = java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath()
                .normalize().toString().replace('\\', '/');
        List<Map<String, Object>> workspacePaths = List.of(Map.of("path", workspaceRoot, "match", "prefix",
                "read", "deny"));
        assertEquals("deny", SkillPermissionComposer.effectiveFileGuardAxisLevel(workspacePaths, "relative/file",
                "read", null, workspaceRoot).orElseThrow(),
                "a relative path is resolved against the workspace root");
        assertEquals("ask", SkillPermissionComposer.effectiveFileGuardAxisLevel(workspacePaths, "relative/file",
                "read", null, null).orElseThrow(),
                "without a workspace root a relative path matches no absolute entry");
    }

    @Test
    void anOverlayIsComposedOnlyWhenItDeclaresSomething() {
        assertTrue(SkillPermissionComposer.overlayHasEffect(Map.of("rules", List.of(Map.of()))));
        assertTrue(SkillPermissionComposer.overlayHasEffect(Map.of("file_guard", Map.of("global",
                Map.of("/x", Map.of("read", "allow"))))));
        assertFalse(SkillPermissionComposer.overlayHasEffect(Map.of("risk", Map.of("level", "low"))));
        assertFalse(SkillPermissionComposer.overlayHasEffect(null));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tools(Map<String, Object> config) {
        return (Map<String, Object>) config.get("tools");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fileGuard(Map<String, Object> config) {
        return (Map<String, Object>) config.get("file_guard");
    }

    private static Map<?, ?> entry(List<?> paths, String path) {
        for (Object candidate : paths) {
            if (path.equals(((Map<?, ?>) candidate).get("path"))) {
                return (Map<?, ?>) candidate;
            }
        }
        throw new AssertionError("no entry for " + path);
    }
}

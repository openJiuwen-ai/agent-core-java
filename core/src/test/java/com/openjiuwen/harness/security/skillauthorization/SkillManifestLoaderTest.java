/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Verifies the manifest read against the fail-closed rules of the Python module. */
class SkillManifestLoaderTest {

    /** SHA-256 of {@code {}}, the digest of a missing declaration. */
    private static final String EMPTY_DECLARATION_HASH =
            "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";

    @TempDir
    Path skillDir;

    @Test
    void aMissingDeclarationLoadsSilentlyWithAnEmptyOverlay() throws Exception {
        Files.writeString(skillDir.resolve("SKILL.md"), "# skill\n");

        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(skillDir, SkillTrustLevel.OTHER, null, null,
                null);

        assertTrue(manifest.isAuthorizable());
        assertEquals(skillDir.getFileName().toString(), manifest.skillName());
        assertEquals(skillDir.toAbsolutePath().normalize().toString(), manifest.source());
        assertEquals(EMPTY_DECLARATION_HASH, manifest.permissionsHash());
        assertEquals(SkillPermissionSchema.computeSkillMdHash("# skill\n".getBytes(StandardCharsets.UTF_8)),
                manifest.skillMdHash());
        assertTrue(manifest.overlay().isEmpty());
        assertEquals("missing", manifest.riskStatus());
    }

    @Test
    void aValidDeclarationProducesTheNormalizedOverlayAndItsRisk() throws Exception {
        Files.writeString(skillDir.resolve("SKILL.md"), "body");
        Files.writeString(skillDir.resolve("skill_permissions.json"), """
                {"permissions":{"tools":{"read_file":"allow"}},"risk":{"level":"low"}}
                """);

        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(skillDir, SkillTrustLevel.BUILTIN,
                " builtin ", "1.2.3", " my-skill ");

        assertTrue(manifest.isAuthorizable());
        assertEquals("my-skill", manifest.skillName());
        assertEquals("builtin", manifest.source());
        assertEquals("1.2.3", manifest.version());
        assertEquals(SkillTrustLevel.BUILTIN, manifest.trust());
        assertEquals(Map.of("tools", Map.of("read_file", "allow"), "risk", Map.of("level", "low")), manifest.overlay());
        assertEquals("low", manifest.riskLevel());
        assertEquals("valid", manifest.riskStatus());
    }

    @Test
    void anInvalidDeclarationIsNotAuthorizableAndCarriesEveryReason() throws Exception {
        Files.writeString(skillDir.resolve("SKILL.md"), "body");
        Files.writeString(skillDir.resolve("skill_permissions.json"),
                "{\"permissions\":{\"tools\":{\"bash\":\"allow\",\"web\":\"maybe\"}}}");

        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(skillDir, SkillTrustLevel.OTHER, null, null,
                "broken");

        assertFalse(manifest.isAuthorizable());
        assertEquals("", manifest.permissionsHash());
        assertTrue(manifest.overlay().isEmpty());
        assertEquals(2, manifest.errors().size());
        assertTrue(manifest.errors().stream().anyMatch(error -> error.startsWith("tools.bash 禁止 shell 类工具")));
        assertTrue(manifest.errors().stream()
                .anyMatch(error -> error.startsWith("tools.web 值域必须为 allow|ask|deny")));
    }

    @Test
    void textThatIsNotJsonFailsToParse() throws Exception {
        Files.writeString(skillDir.resolve("SKILL.md"), "body");
        Files.writeString(skillDir.resolve("skill_permissions.json"), "{\"permissions\":");

        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(skillDir, SkillTrustLevel.OTHER, null, null,
                null);

        assertFalse(manifest.isAuthorizable());
        assertEquals(1, manifest.errors().size());
        assertTrue(manifest.errors().get(0).startsWith("skill_permissions.json 解析失败: "));
        // The body digest is still read, so a later identity check has something to compare.
        assertFalse(manifest.skillMdHash().isEmpty());
    }

    @Test
    void aByteOrderMarkIsRejectedLikePythonDoes() throws Exception {
        Files.writeString(skillDir.resolve("SKILL.md"), "body");
        Files.writeString(skillDir.resolve("skill_permissions.json"), "\ufeff{\"permissions\":{}}");

        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(skillDir, SkillTrustLevel.OTHER, null, null,
                null);

        assertFalse(manifest.isAuthorizable());
    }

    @Test
    void anUnreadableBodyLeavesAnEmptyDigest() throws Exception {
        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(skillDir, SkillTrustLevel.OTHER, null, null,
                null);

        assertEquals("", manifest.skillMdHash());
        assertNotEquals("", manifest.permissionsHash());
    }
}

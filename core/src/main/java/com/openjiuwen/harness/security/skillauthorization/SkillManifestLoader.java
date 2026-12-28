/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads and validates {@code skill_permissions.json} and produces a {@link SkillManifest}.
 *
 * <p>The caller decides the {@linkplain SkillTrustLevel trust} of a skill; this class judges no source. When the
 * file is missing the manifest carries an empty overlay and the skill loads silently, creating no grant. When the
 * file is invalid the manifest is not authorizable and carries the reasons; nothing is thrown, so a broken
 * declaration never blocks a skill, it only yields no overlay (fail closed).</p>
 *
 * <p>Mirrors {@code manifest.py} in {@code openjiuwen/harness/security/skill_authorization}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillManifestLoader {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillManifestLoader.class);

    /**
     * An absent file is hashed as this declaration, so its digest is stable but differs from a bare {@code {}}.
     */
    private static final Map<String, Object> EMPTY_DECLARATION = Map.of("permissions", Map.of());

    private SkillManifestLoader() {
    }

    /**
     * Reads the permission declaration of one skill directory.
     *
     * @param skillDir directory of the skill
     * @param trust trust marker decided by the caller
     * @param source source label, or {@code null} to use the directory path
     * @param version version, or {@code null} for a local skill
     * @param skillName name of the skill, or {@code null} to use the directory name
     * @return the manifest
     */
    public static SkillManifest loadSkillManifest(Path skillDir, SkillTrustLevel trust, String source,
            String version, String skillName) {
        Path directory = skillDir.toAbsolutePath().normalize();
        String requestedName = skillName == null ? "" : skillName.strip();
        String name = requestedName.isEmpty() ? directory.getFileName().toString() : requestedName;
        String requestedSource = source == null ? "" : source.strip();
        String resolvedSource = requestedSource.isEmpty() ? directory.toString() : requestedSource;

        Path permissionFile = directory.resolve(SkillPermissionSchema.SKILL_PERMISSION_FILENAME);
        if (!Files.isRegularFile(permissionFile)) {
            Map<String, Object> emptyOverlay = new LinkedHashMap<>();
            return SkillManifest.builder()
                    .skillName(name)
                    .source(resolvedSource)
                    .version(version)
                    .trust(trust)
                    .permissionsHash(SkillPermissionSchema.computePermissionsHash(EMPTY_DECLARATION))
                    .skillMdHash(readSkillMdHash(directory))
                    .authorizable(true)
                    .overlay(emptyOverlay)
                    .build();
        }

        String skillMdHash = readSkillMdHash(directory);
        SkillManifest.Builder builder = SkillManifest.builder()
                .skillName(name)
                .source(resolvedSource)
                .version(version)
                .trust(trust)
                .skillMdHash(skillMdHash);
        try {
            String raw = readFile(permissionFile);
            Map<String, Object> document = SkillJson.parseObject(raw);
            String permissionsHash = SkillPermissionSchema.computePermissionsHash(document);
            Map<String, Object> overlay = SkillPermissionSchema.normalizeSkillPermission(document);
            SkillPermissionSchema.Risk risk = SkillPermissionSchema.normalizeSkillRisk(document);
            return builder
                    .permissionsHash(permissionsHash)
                    .authorizable(true)
                    .riskLevel(risk.level())
                    .riskStatus(risk.status())
                    .overlay(overlay)
                    .build();
        } catch (SkillPermissionValidationError error) {
            LOGGER.warn("[skill_authorization] manifest.validation_failed skill={} file={} errors={}", name,
                    permissionFile, error.getErrors());
            return notAuthorizable(builder, error.getErrors());
        } catch (IOException | IllegalArgumentException error) {
            // A byte-order mark is rejected on purpose: Python's json.loads fails on it as well.
            LOGGER.warn("[skill_authorization] manifest.parse_failed skill={} file={} error={}", name, permissionFile,
                    error.toString());
            return notAuthorizable(builder, List.of("skill_permissions.json 解析失败: " + error));
        }
    }

    private static SkillManifest notAuthorizable(SkillManifest.Builder builder, List<String> errors) {
        return builder.permissionsHash("")
                .authorizable(false)
                .errors(errors)
                .build();
    }

    /**
     * Reads the digest of {@code SKILL.md}; a body that cannot be read yields an empty digest, which makes every
     * later identity check fail.
     *
     * @param skillDir directory of the skill
     * @return the digest, or an empty text when the body is unreadable
     */
    private static String readSkillMdHash(Path skillDir) {
        Path skillMd = skillDir.resolve("SKILL.md");
        try {
            return SkillPermissionSchema.computeSkillMdHash(Files.readAllBytes(skillMd));
        } catch (IOException | RuntimeException error) {
            LOGGER.warn("[skill_authorization] manifest.skill_md_unreadable skill_dir={}", skillDir);
            return "";
        }
    }

    private static String readFile(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (bytes.length > 0 && text.charAt(0) == '\ufeff') {
            throw new IllegalArgumentException("unexpected byte-order mark");
        }
        return text;
    }
}

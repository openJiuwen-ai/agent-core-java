/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import com.openjiuwen.core.singleagent.skills.Skill;
import com.openjiuwen.core.singleagent.skills.SkillSource;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Complete candidate in a dedicated directory owned by the repository.
 *
 * @since 0.1.19
 */
public record PreparedSkills(Path scanRoot, List<PreparedSkill> skills) implements SkillRepository {
    /**
     * Checks uniqueness and records the verified children of the scan root.
     */
    public PreparedSkills {
        scanRoot = scanRoot.toAbsolutePath().normalize();
        skills = List.copyOf(skills);
        Set<String> ids = new HashSet<>();
        Set<Path> paths = new HashSet<>();
        for (PreparedSkill skill : skills) {
            if (!scanRoot.equals(skill.directory().getParent()) || !ids.add(skill.sourceSkillId())
                    || !paths.add(skill.directory())) {
                throw new IllegalArgumentException("Invalid or duplicate installation: " + skill.directory());
            }
        }
    }

    /**
     * Checks completeness even for adapters implementing the SPI directly.
     *
     * @throws IOException if the prepared layout is incomplete
     */
    public void validateLayout() throws IOException {
        if (!Files.isDirectory(scanRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing skill scan root: " + scanRoot);
        }
        Set<Path> expected = new HashSet<>();
        for (PreparedSkill skill : skills) {
            Path dir = skill.directory();
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(dir.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing required skill document: " + dir);
            }
            if (!skill.name().equals(effectiveName(dir))) {
                throw new IOException("Required skill name differs from metadata at " + dir);
            }
            expected.add(dir);
        }
        try (var entries = Files.list(scanRoot)) {
            if (!entries.allMatch(expected::contains)) {
                throw new IOException("Unexpected entry in remote skill scan root: " + scanRoot);
            }
        }
    }

    @Override
    public SkillSource source() {
        return SkillSource.FILESYSTEM;
    }

    static String effectiveName(Path directory) throws IOException {
        Object name = metadata(directory).fields().get("name");
        return name instanceof String text && !text.isBlank() ? text : directory.getFileName().toString();
    }

    private static SkillMetadata metadata(Path directory) throws IOException {
        String document = Files.readString(directory.resolve("SKILL.md"));
        List<String> lines = document.lines().toList();
        int end = 1;
        while (end < lines.size() && !"---".equals(lines.get(end).strip())) {
            end++;
        }
        if (end >= lines.size() || !"---".equals(lines.get(0).strip())) {
            throw new IOException("Missing YAML front matter in " + directory);
        }
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Object data = yaml.load(String.join("\n", lines.subList(1, end)));
        if (!(data instanceof Map<?, ?> fields)
                || !(fields.get("description") instanceof String description) || description.isBlank()) {
            throw new IOException("Missing skill description in " + directory);
        }
        if (fields.containsKey("name") && !(fields.get("name") instanceof String)) {
            throw new IOException("Invalid skill name in " + directory);
        }
        return new SkillMetadata(fields, description);
    }

    private record SkillMetadata(Map<?, ?> fields, String description) {
    }

    @Override
    public List<Skill> loadAll() {
        return skills.stream().map(item -> {
            try {
                SkillMetadata metadata = metadata(item.directory());
                Skill skill = new Skill(item.name(), metadata.description(), item.directory());
                skill.setId(Objects.toString(metadata.fields().get("id"), item.sourceSkillId()));
                skill.setProtectedSkill(Boolean.parseBoolean(String.valueOf(metadata.fields().get("protected"))));
                skill.setSource(source());
                return skill;
            } catch (IOException error) {
                throw new UncheckedIOException("Cannot read installed skill " + item.directory(), error);
            }
        }).toList();
    }
}

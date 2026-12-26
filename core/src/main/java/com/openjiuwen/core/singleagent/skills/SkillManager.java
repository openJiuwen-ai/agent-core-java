/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.singleagent.skills.repository.PreparedSkill;
import com.openjiuwen.core.singleagent.skills.repository.PreparedSkills;
import com.openjiuwen.core.singleagent.skills.repository.RemoteSkillInstallation.Source;
import com.openjiuwen.core.singleagent.skills.repository.RemoteSkillInstallation;
import com.openjiuwen.core.singleagent.skills.repository.RemoteSkillRepository;
import com.openjiuwen.core.singleagent.skills.repository.SkillRepository;
import com.openjiuwen.core.singleagent.skills.repository.WorkspaceSkillRepository;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.core.sysop.protocal.BaseFsProtocal;
import com.openjiuwen.core.sysop.result.FileSystemData;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListDirsResult;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileData;
import com.openjiuwen.core.sysop.result.ReadFileResult;

import org.yaml.snakeyaml.Yaml;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/**
 * Registry for skill metadata loaded from {@code SKILL.md} files.
 *
 * <p>Supports incremental refresh: discovers skills under grouping directories (stops at the first
 * SKILL.md on each branch), only loads new or mtime-changed skills, removes stale skills, and
 * maintains directory traversal order.
 */
public class SkillManager {
    private static final long MAX_SKILL_FILE_SIZE_BYTES = 10L * 1024 * 1024;
    private static final Set<String> SKILL_SCAN_SKIP_DIRS =
            Set.of("output", "temp", "assets", "node_modules");

    private final Map<String, Skill> registry = new LinkedHashMap<>();
    private final Map<String, Long> updateAtCache = new LinkedHashMap<>();
    private final List<String> skillOrder = new ArrayList<>();
    private final Function<String, BaseFsOperation> fsResolver;
    private volatile List<SkillRepository> injectedRepositories;
    private List<PreparedSkills> installedRemoteRepositories = List.of();
    private volatile boolean isProtectedOverrideBlocked = true;
    private volatile SkillConfig skillConfig = SkillConfig.fromEnvironment();
    private volatile SkillLifecycleListener lifecycleListener;
    private String sysOperationId;
    private String description = "";

    public SkillManager(String sysOperationId) {
        this(sysOperationId, SkillManager::resolveFsOperation);
    }

    public SkillManager(String sysOperationId, Function<String, BaseFsOperation> fsResolver) {
        this.sysOperationId = sysOperationId;
        this.fsResolver = fsResolver == null ? SkillManager::resolveFsOperation : fsResolver;
        this.isProtectedOverrideBlocked = this.skillConfig.isProtectedOverrideBlocked();
    }

    public void setSysOperationId(String sysOperationId) {
        this.sysOperationId = sysOperationId;
    }

    public void set_sys_operation_id(String sysOperationId) {
        setSysOperationId(sysOperationId);
    }

    /**
     * Replaces the injected Skill repository chain.
     *
     * @param repositories repositories to use, or null to restore default discovery
     */
    public void setRepositories(List<SkillRepository> repositories) {
        this.injectedRepositories = repositories == null ? null : List.copyOf(repositories);
        applyWorkspaceConfig();
    }

    /**
     * Returns the injected Skill repositories.
     *
     * @return immutable repository list, or an empty list when repositories are not injected
     */
    public List<SkillRepository> getRepositories() {
        return injectedRepositories == null ? List.of() : injectedRepositories;
    }

    public void setSkillLifecycleListener(SkillLifecycleListener listener) {
        this.lifecycleListener = listener;
    }

    public void setProtectedOverrideBlocked(boolean isBlocked) {
        this.isProtectedOverrideBlocked = isBlocked;
    }

    public void setSkillConfig(SkillConfig config) {
        this.skillConfig = config == null ? new SkillConfig() : config;
        this.isProtectedOverrideBlocked = this.skillConfig.isProtectedOverrideBlocked();
        applyWorkspaceConfig();
    }

    private void applyWorkspaceConfig() {
        List<SkillRepository> repositories = injectedRepositories;
        if (repositories == null) {
            return;
        }
        for (SkillRepository repository : repositories) {
            if (repository instanceof WorkspaceSkillRepository workspaceRepo) {
                workspaceRepo.setMaxBytes(this.skillConfig.getWorkspaceMaxBytes());
            }
        }
    }

    public boolean isProtectedOverrideBlocked() {
        return isProtectedOverrideBlocked;
    }

    /**
     * Registers a Skill path without replacing an existing Skill of the same name.
     *
     * @param skillPath skill file or directory path
     * @return registered Skill, or null when no valid Skill is found
     * @throws IOException if the path cannot be resolved or read
     */
    public Skill register(Path skillPath) throws IOException {
        List<Skill> registered = register(List.of(skillPath), false);
        return registered.isEmpty() ? null : registered.get(0);
    }

    /**
     * Registers a Skill path and optionally replaces an existing Skill.
     *
     * @param skillPath skill file or directory path
     * @param shouldOverwrite whether existing Skills may be replaced
     * @return registered Skills in path order
     * @throws IOException if the path cannot be resolved or read
     */
    public List<Skill> register(Path skillPath, boolean shouldOverwrite) throws IOException {
        return register(skillPath, shouldOverwrite, false);
    }

    /**
     * Registers all skills found at a path.
     *
     * @param skillPath skill file or directory path
     * @param shouldOverwrite whether existing skills may be replaced
     * @param shouldUseMetadataName whether metadata names override directory names
     * @return registered skills in path order
     * @throws IOException if the path cannot be resolved or read
     */
    public List<Skill> register(Path skillPath, boolean shouldOverwrite, boolean shouldUseMetadataName)
            throws IOException {
        if (skillPath == null) {
            return List.of();
        }
        return register(List.of(skillPath), shouldOverwrite, shouldUseMetadataName);
    }

    /**
     * Registers all Skills found in the supplied paths with explicit overwrite control.
     *
     * @param skillPaths skill files or directory paths
     * @param shouldOverwrite whether existing Skills may be replaced
     * @return registered Skills in path order
     * @throws IOException if a path cannot be resolved or read
     */
    public List<Skill> register(List<Path> skillPaths, boolean shouldOverwrite) throws IOException {
        return register(skillPaths, shouldOverwrite, false);
    }

    /**
     * Registers all skills found under the supplied paths.
     *
     * @param skillPaths skill files or directories to register
     * @param shouldOverwrite whether existing skills may be replaced
     * @param shouldUseMetadataName whether metadata names override directory names
     * @return registered skills in path order
     * @throws IOException if a path cannot be resolved or read
     */
    public List<Skill> register(List<Path> skillPaths, boolean shouldOverwrite, boolean shouldUseMetadataName)
            throws IOException {
        List<Skill> registered = new ArrayList<>();
        if (skillPaths == null) {
            return registered;
        }
        BaseFsOperation fs = getFsOperation();
        for (Path path : skillPaths) {
            registered.addAll(registerRoot(fs, path, shouldOverwrite, shouldUseMetadataName));
        }
        return registered;
    }

    /**
     * Register skill(s) only when the real path is within a trusted skills root.
     *
     * @param skillPath path to the skill directory or file
     * @param skillsRoot trusted root containing loadable skills
     * @param shouldOverwrite whether to overwrite existing skills
     * @param shouldUseMetadataName whether to use metadata name from SKILL.md
     * @return registered skills
     * @throws IOException if the skill path cannot be resolved
     * @since 0.1.13
     */
    public List<Skill> register(
            String skillPath, Path skillsRoot, boolean shouldOverwrite, boolean shouldUseMetadataName)
            throws IOException {
        if (skillPath == null || skillPath.isBlank()) {
            return List.of();
        }
        return register(
                List.of(resolveSafeSkillPath(skillPath, skillsRoot)), shouldOverwrite, shouldUseMetadataName);
    }

    /**
     * Resolves a skill path against a trusted root, rejecting escapes via {@code ..} or symlinks.
     *
     * <p>Absolute paths are accepted when their canonical path remains under {@code skillsRoot}.
     * Relative paths are resolved against {@code skillsRoot}.
     *
     * @param skillPath requested skill path
     * @param skillsRoot trusted skills root directory
     * @return canonical skill path within the root
     * @throws IOException if the path does not exist or is not a file/directory
     * @throws SecurityException if the path escapes the trusted root
     */
    public static Path resolveSafeSkillPath(String skillPath, Path skillsRoot) throws IOException {
        if (skillsRoot == null) {
            throw new IllegalArgumentException("Skills root must not be null.");
        }
        if (skillPath == null || skillPath.isBlank()) {
            throw new IllegalArgumentException("Skill path must not be blank.");
        }
        Path realSkillsRoot = skillsRoot.toRealPath();
        Path requestedPath = Path.of(skillPath);
        for (Path segment : requestedPath) {
            if ("..".equals(segment.toString())) {
                throw new SecurityException("Skill path must not contain '..': " + skillPath);
            }
        }
        Path candidate =
                requestedPath.isAbsolute()
                        ? requestedPath.toAbsolutePath().normalize()
                        : skillsRoot
                                .toAbsolutePath()
                                .normalize()
                                .resolve(requestedPath)
                                .normalize();
        if (!candidate.startsWith(skillsRoot.toAbsolutePath().normalize())) {
            throw new SecurityException(
                    "Skill path is outside the configured skills root: " + skillPath);
        }
        Path realSkillPath = candidate.toRealPath();
        if (!realSkillPath.startsWith(realSkillsRoot)) {
            throw new SecurityException(
                    "Skill path is outside the configured skills root: " + skillPath);
        }
        if (!Files.isDirectory(realSkillPath) && !Files.isRegularFile(realSkillPath)) {
            throw new IOException("Skill path is not a file or directory: " + skillPath);
        }
        return realSkillPath;
    }

    public void unregister(String name) {
        if (registry.remove(name) != null) {
            notifySkillsRemoved(List.of(name));
        }
    }

    public Skill get(String name) {
        return registry.get(name);
    }

    /**
     * Resolves an explicitly referenced Skill without changing default override rules.
     *
     * <p>An explicit reference may be a stable {@code skillId}, a path within one of the configured
     * repositories, or both. The path must already be covered by a trusted repository. Explicit
     * references cannot bypass a protected lower-priority Skill.
     *
     * @param requestedSkillId stable Skill id; may be blank when path is supplied
     * @param requestedSkillPath Skill directory, SKILL.md path, or classpath directory; may be
     *     blank when id is supplied
     * @return the single matching Skill, or empty when no unique safe match exists
     * @since 0.1.17
     */
    public Optional<Skill> getExplicitSkill(String requestedSkillId, String requestedSkillPath) {
        String skillId = normalizeReference(requestedSkillId).orElse(null);
        String skillPath = normalizeReference(requestedSkillPath).orElse(null);
        if (skillId == null && skillPath == null) {
            return Optional.empty();
        }
        List<SkillRepository> repositories = injectedRepositories;
        if (repositories == null || repositories.isEmpty()) {
            return findExplicitSkill(registry.values(), skillId, skillPath, Set.of());
        }
        refreshFromRepositories();
        Set<String> protectedNames = new LinkedHashSet<>();
        List<Skill> candidates = new ArrayList<>();
        for (SkillRepository repository : effectiveRepositories()) {
            for (Skill skill : repository.loadAll()) {
                if (skill == null || skill.getName() == null || skill.getName().isBlank()) {
                    continue;
                }
                if (isProtectedOverrideBlocked && protectedNames.contains(skill.getName())) {
                    continue;
                }
                if (matchesExplicitId(skill, skillId) && matchesExplicitPath(skill, skillPath)) {
                    candidates.add(skill);
                }
                if (skill.isProtectedSkill()) {
                    protectedNames.add(skill.getName());
                }
            }
        }
        return candidates.size() == 1 ? Optional.of(candidates.get(0)) : Optional.empty();
    }

    private Optional<Skill> findExplicitSkill(
            Collection<Skill> skills,
            String skillId,
            String skillPath,
            Set<String> protectedNames) {
        List<Skill> candidates = new ArrayList<>();
        for (Skill skill : skills) {
            if (skill != null
                    && matchesExplicitId(skill, skillId)
                    && matchesExplicitPath(skill, skillPath)) {
                candidates.add(skill);
            }
        }
        if (candidates.size() != 1
                || (isProtectedOverrideBlocked
                        && protectedNames.contains(candidates.get(0).getName()))) {
            return Optional.empty();
        }
        return Optional.of(candidates.get(0));
    }

    private static boolean matchesExplicitId(Skill skill, String skillId) {
        return skillId == null || (skill.getId() != null && skillId.equals(skill.getId()));
    }

    private static boolean matchesExplicitPath(Skill skill, String skillPath) {
        if (skillPath == null || skill.getDirectory() == null) {
            return skillPath == null;
        }
        if (skill.getSource() == SkillSource.CLASSPATH) {
            return normalizeClasspath(skill.getDirectory())
                    .equals(normalizeClasspath(Path.of(skillPath)));
        }
        try {
            Path requestedPath = Path.of(skillPath).toAbsolutePath().normalize().toRealPath();
            Path skillDirectory = skill.getDirectory().toRealPath();
            if (requestedPath.equals(skillDirectory)) {
                return true;
            }
            return requestedPath.getParent() != null
                    && requestedPath.getParent().equals(skillDirectory)
                    && isSkillFileName(requestedPath.getFileName().toString());
        } catch (IOException | InvalidPathException exception) {
            return false;
        }
    }

    private static boolean isSkillFileName(String fileName) {
        return "SKILL.md".equalsIgnoreCase(fileName)
                || "Skill.md".equalsIgnoreCase(fileName)
                || "skill.md".equalsIgnoreCase(fileName);
    }

    private static String normalizeClasspath(Path path) {
        String normalized = path.toString().replace('\\', '/');
        if (normalized.startsWith("classpath:")) {
            normalized = normalized.substring("classpath:".length());
        }
        return normalized.replaceAll("^/+", "").replaceAll("/+$", "");
    }

    private static Optional<String> normalizeReference(String reference) {
        return reference == null || reference.isBlank()
                ? Optional.empty()
                : Optional.of(reference.trim());
    }

    public List<Skill> getAll() {
        return new ArrayList<>(registry.values());
    }

    public List<Skill> get_all() {
        return getAll();
    }

    /**
     * Incrementally refresh skills from given root directories.
     *
     * <p>Discovers skills by walking into grouping directories, but stops at the first directory
     * that contains {@code SKILL.md} / {@code Skill.md}. Only loads new or mtime-changed skills,
     * removes stale skills, and maintains traversal order.
     *
     * @param roots list of skill root directories to scan
     */
    public void refreshIncrementally(List<Path> roots) {
        if (injectedRepositories != null && !injectedRepositories.isEmpty()) {
            refreshFromRepositories();
            return;
        }
        long startTime = System.currentTimeMillis();
        Set<String> discoveredKeys = new LinkedHashSet<>();
        List<String> orderedKeys = new ArrayList<>();
        if (roots == null || roots.isEmpty()) {
            removeStaleSkills(discoveredKeys);
            skillOrder.clear();
            return;
        }

        BaseFsOperation fs = getFsOperation();
        for (Path root : roots) {
            if (root == null) {
                continue;
            }
            List<DiscoveredSkill> discovered = discoverSkillDirs(fs, root);
            discovered.sort(Comparator.comparing(d -> d.directory().getFileName().toString()));
            for (DiscoveredSkill item : discovered) {
                String key = item.directory().toAbsolutePath().normalize().toString();
                long skillSize = skillMdSizeBytes(item.skillMd());
                if (skillSize > MAX_SKILL_FILE_SIZE_BYTES) {
                    Loggers.AGENT.warning(
                            "SKILL.md file size exceeds 10MB, skipping: {} (size: {} bytes)",
                            key,
                            skillSize);
                    continue;
                }
                long mtime = skillMdMtime(item.skillMd());
                discoveredKeys.add(key);
                orderedKeys.add(key);
                refreshSkillIfChanged(fs, item, key, mtime);
            }
        }

        removeStaleSkills(discoveredKeys);
        skillOrder.clear();
        skillOrder.addAll(orderedKeys);
        long elapsed = System.currentTimeMillis() - startTime;
        Loggers.AGENT.debug(
                "refreshIncrementally completed in {} ms, skills count: {}",
                elapsed,
                registry.size());
    }

    private List<SkillRepository> effectiveRepositories() {
        List<SkillRepository> repos = new ArrayList<>(getRepositories());
        repos.addAll(installedRemoteRepositories);
        return repos;
    }

    /**
     * Installs the selection at an application-controlled idle point.
     *
     * @param previous currently registered remote selection
     * @param candidate verified selection to install
     * @param isSandbox whether execution uses a sandbox
     * @param registerNew callback to register a new host skill
     * @throws IOException if registration cannot be completed
     */
    public void installRemoteSkills(List<Source> previous, List<Source> candidate, boolean isSandbox,
                                    java.util.function.Consumer<PreparedSkill> registerNew) throws IOException {
        Map<String, PreparedSkill> old = RemoteSkillInstallation.index(previous);
        Map<String, PreparedSkill> next = RemoteSkillInstallation.index(candidate);
        Set<String> retained = retainedRegistrations(previous, candidate, old);
        validateRemoteRegistrations(old, next, isSandbox);
        Set<String> removed = new LinkedHashSet<>(old.keySet());
        removed.removeAll(retained);
        replaceRemoteRegistrations(candidate, isSandbox, registerNew, next, removed);
    }

    private static Set<String> retainedRegistrations(List<Source> previous, List<Source> candidate,
            Map<String, PreparedSkill> old) {
        Map<String, RemoteSkillRepository> previousOwners = new LinkedHashMap<>();
        previous.forEach(source -> source.prepared().skills().forEach(item ->
                previousOwners.put(item.name(), source.repository())));
        Set<String> retained = new LinkedHashSet<>();
        for (Source source : candidate) {
            for (PreparedSkill item : source.prepared().skills()) {
                PreparedSkill before = old.get(item.name());
                if (previousOwners.get(item.name()) == source.repository()
                        && before.sourceSkillId().equals(item.sourceSkillId())) {
                    retained.add(item.name());
                }
            }
        }
        return retained;
    }

    private void validateRemoteRegistrations(Map<String, PreparedSkill> old, Map<String, PreparedSkill> next,
            boolean isSandbox) throws IOException {
        for (PreparedSkill skill : old.values()) {
            Skill actual = get(skill.name());
            if (actual != null && !skill.directory().equals(actual.getDirectory())) {
                throw RemoteSkillInstallation.conflict(skill, actual.getDirectory());
            }
        }
        for (PreparedSkill skill : next.values()) {
            Skill actual = get(skill.name());
            if (actual != null && !old.containsKey(skill.name())) {
                throw RemoteSkillInstallation.conflict(skill, actual.getDirectory());
            }
            if (!isSandbox && getFsOperation().getMode() == com.openjiuwen.core.sysop.OperationMode.SANDBOX) {
                throw new IOException("Configure an authorized skill sandbox target");
            }
        }
    }

    private void applyRemoteRegistrations(boolean isSandbox, java.util.function.Consumer<PreparedSkill> registerNew,
            Map<String, PreparedSkill> next, Set<String> removed) throws IOException {
        removed.forEach(this::unregister);
        Map<String, Skill> hostSkills = new LinkedHashMap<>();
        if (isSandbox) {
            installedRemoteRepositories.forEach(root -> root.loadAll()
                    .forEach(skill -> hostSkills.put(skill.getName(), skill)));
        }
        for (PreparedSkill item : next.values()) {
            Skill current = get(item.name());
            if (isSandbox) {
                addToRegistry(hostSkills.get(item.name()), true);
            } else if (current == null) {
                registerNew.accept(item);
            } else {
                if (!item.directory().equals(current.getDirectory())) {
                    register(item.name(), item.directory().getParent(), true, false);
                }
            }
        }
    }

    private void replaceRemoteRegistrations(List<Source> candidate, boolean isSandbox,
            java.util.function.Consumer<PreparedSkill> registerNew, Map<String, PreparedSkill> next,
            Set<String> removedNames) throws IOException {
        RegistrationSnapshot snapshot = new RegistrationSnapshot();
        var failure = IsolatedActions.runIsolated(() -> {
            registerSelection(candidate, isSandbox, registerNew, next, removedNames);
            return null;
        });
        if (failure.isPresent()) {
            Throwable error = failure.get();
            if (error instanceof Error fatal) {
                throw fatal;
            }
            snapshot.restore(error);
            if (error instanceof RuntimeException unchecked) {
                throw unchecked;
            }
            if (error instanceof IOException io) {
                throw io;
            }
            throw new IllegalStateException(error);
        }
    }

    private void registerSelection(List<Source> candidate, boolean isSandbox,
            java.util.function.Consumer<PreparedSkill> registerNew, Map<String, PreparedSkill> next,
            Set<String> removedNames) throws IOException {
        installedRemoteRepositories = candidate.stream().map(Source::prepared).toList();
        if (getRepositories().isEmpty()) {
            applyRemoteRegistrations(isSandbox, registerNew, next, removedNames);
        } else {
            refreshFromRepositories();
        }
        for (PreparedSkill item : next.values()) {
            Skill actual = get(item.name());
            if (actual == null || !item.directory().equals(actual.getDirectory())) {
                throw new IllegalStateException("Registration missing for " + item.name()
                        + " at " + item.directory());
            }
        }
    }

    private final class RegistrationSnapshot {
        private final Map<String, Skill> skills = new LinkedHashMap<>(registry);
        private final List<PreparedSkills> roots = installedRemoteRepositories;
        private final List<String> order = List.copyOf(skillOrder);
        private final Map<String, Long> times = new LinkedHashMap<>(updateAtCache);

        private void restore(Throwable error) {
            Set<String> removed = new LinkedHashSet<>(registry.keySet());
            removed.removeAll(skills.keySet());
            Set<String> restored = new LinkedHashSet<>(skills.keySet());
            restored.removeAll(registry.keySet());
            registry.clear();
            registry.putAll(skills);
            installedRemoteRepositories = roots;
            skillOrder.clear();
            skillOrder.addAll(order);
            updateAtCache.clear();
            updateAtCache.putAll(times);
            IsolatedActions.runIsolated(() -> {
                notifySkillsRemoved(removed);
                notifySkillsAdded(restored);
            }).ifPresent(recovery -> {
                var failure = new IllegalStateException(
                        "Agent not ready: skill registration rollback failed", recovery);
                failure.addSuppressed(error);
                throw failure;
            });
        }
    }

    private void refreshFromRepositories() {
        Map<String, Skill> merged = new LinkedHashMap<>();
        for (SkillRepository repository : injectedRepositories) {
            String repositorySource =
                    repository.source() == null ? "unknown" : repository.source().value();
            mergeRepositorySkills(merged, repository, repositorySource);
        }
        for (PreparedSkills remote : installedRemoteRepositories) {
            for (PreparedSkill item : remote.skills()) {
                Skill existing = merged.get(item.name());
                if (existing != null) {
                    throw RemoteSkillInstallation.conflict(item, existing.getDirectory());
                }
            }
            mergeRepositorySkills(merged, remote, remote.source().value());
        }
        Set<String> previousNames = Set.copyOf(registry.keySet());
        Set<String> refreshedNames = Set.copyOf(merged.keySet());
        Set<String> removedNames = new LinkedHashSet<>(previousNames);
        removedNames.removeAll(refreshedNames);
        Set<String> addedNames = new LinkedHashSet<>(refreshedNames);
        addedNames.removeAll(previousNames);
        registry.clear();
        updateAtCache.clear();
        skillOrder.clear();
        for (Skill skill : merged.values()) {
            registry.put(skill.getName(), skill);
            skillOrder.add(skill.getName());
        }
        notifySkillsRemoved(removedNames);
        notifySkillsAdded(addedNames);
        Loggers.AGENT.debug("refreshFromRepositories completed, skills count: {}", registry.size());
    }

    private void mergeRepositorySkills(
            Map<String, Skill> merged, SkillRepository repository, String repositorySource) {
        for (Skill skill : repository.loadAll()) {
            if (skill != null && skill.getName() != null && !skill.getName().isBlank()) {
                mergeRepositorySkill(merged, skill, repositorySource);
            }
        }
    }

    private void mergeRepositorySkill(
            Map<String, Skill> merged, Skill skill, String repositorySource) {
        Skill existing = merged.get(skill.getName());
        String skillId = skill.getId() == null ? skill.getName() : skill.getId();
        String existingSource =
                existing == null || existing.getSource() == null
                        ? "unknown"
                        : existing.getSource().value();
        if (existing == null) {
            Loggers.AGENT.info(
                    "SKILL_LOAD: skill_id={} source={} path={}",
                    skillId,
                    repositorySource,
                    normalizedSkillPath(skill));
        } else if (existing.isProtectedSkill() && isProtectedOverrideBlocked) {
            Loggers.AGENT.warning(
                    "SKILL_OVERRIDE_BLOCKED: skill_id={} source={} attempted_source={}"
                        + " existing_path={} attempted_path={} protected=true",
                    skillId,
                    existingSource,
                    repositorySource,
                    normalizedSkillPath(existing),
                    normalizedSkillPath(skill));
            return;
        } else {
            Loggers.AGENT.info(
                    "SKILL_OVERRIDE: skill_id={} previous_source={} new_source={} path={}",
                    skillId,
                    existingSource,
                    repositorySource,
                    normalizedSkillPath(skill));
        }
        merged.put(skill.getName(), skill);
    }

    private static String normalizedSkillPath(Skill skill) {
        Path directory = skill == null ? null : skill.getDirectory();
        if (skill != null && skill.getSource() == SkillSource.CLASSPATH && directory != null) {
            return directory.toString().replace('\\', '/');
        }
        return directory == null ? "unknown" : directory.toAbsolutePath().normalize().toString();
    }

    private void refreshSkillIfChanged(
            BaseFsOperation fs, DiscoveredSkill item, String key, long mtime) {
        Long cachedMtime = updateAtCache.get(key);
        if (cachedMtime != null && cachedMtime == mtime) {
            return;
        }
        try {
            Optional<Skill> skill = createSkillFromPath(fs, item.skillMd(), false);
            if (skill.isPresent()) {
                Skill registered = skill.get();
                registered.setUpdateAt(mtime);
                Skill existing = registry.get(registered.getName());
                boolean isAdded = existing == null;
                if (existing == null
                        || (existing.getDirectory() != null
                                && existing.getDirectory()
                                        .toAbsolutePath()
                                        .normalize()
                                        .toString()
                                        .equals(key))) {
                    registry.put(registered.getName(), registered);
                }
                updateAtCache.put(key, mtime);
                if (isAdded) {
                    notifySkillsAdded(List.of(registered.getName()));
                }
            }
        } catch (IOException | RuntimeException error) {
            Loggers.AGENT.warning("Failed to refresh skill at {}: {}", key, error.getMessage());
        }
    }

    /**
     * Build a snapshot signature of all visible skill directories and their SKILL.md mtimes.
     *
     * <p>Discovery depth matches {@link #refreshIncrementally(List)}.
     *
     * @param roots list of skill root directories to scan
     * @return list of (absolute-directory-path, mtime) entries
     */
    public List<Map.Entry<String, Long>> buildSnapshotSignature(List<Path> roots) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        if (roots == null) {
            return entries;
        }
        BaseFsOperation fs = getFsOperation();
        for (Path root : roots) {
            if (root == null) {
                continue;
            }
            List<DiscoveredSkill> discovered = discoverSkillDirs(fs, root);
            discovered.sort(Comparator.comparing(d -> d.directory().getFileName().toString()));
            for (DiscoveredSkill item : discovered) {
                String key = item.directory().toAbsolutePath().normalize().toString();
                entries.add(Map.entry(key, skillMdMtime(item.skillMd())));
            }
        }
        return entries;
    }

    /**
     * Gets all registered Skills in directory traversal order, deduplicated by name.
     *
     * @return registered Skills in traversal order
     */
    public List<Skill> getAllInOrder() {
        List<Skill> result = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        for (String key : skillOrder) {
            Skill skill = findSkillByDirectory(key);
            if (skill != null && !seenNames.contains(skill.getName())) {
                seenNames.add(skill.getName());
                result.add(skill);
            }
        }
        for (Skill skill : registry.values()) {
            if (!seenNames.contains(skill.getName())) {
                seenNames.add(skill.getName());
                result.add(skill);
            }
        }
        return result;
    }

    /**
     * Finds a registered Skill by its absolute normalized directory path.
     *
     * @param directoryPath absolute normalized Skill directory path
     * @return matching Skill, or null when no Skill is registered
     */
    Skill findSkillByDirectory(String directoryPath) {
        if (directoryPath == null) {
            return null;
        }
        return registry.values().stream()
                .filter(
                        s ->
                                s.getDirectory() != null
                                        && s.getDirectory()
                                                .toAbsolutePath()
                                                .normalize()
                                                .toString()
                                                .equals(directoryPath))
                .findFirst()
                .orElse(null);
    }

    public List<String> getNames() {
        return new ArrayList<>(registry.keySet());
    }

    public List<String> get_names() {
        return getNames();
    }

    public boolean has(String name) {
        return registry.containsKey(name);
    }

    public void clear() {
        Set<String> removedNames = Set.copyOf(registry.keySet());
        registry.clear();
        updateAtCache.clear();
        skillOrder.clear();
        notifySkillsRemoved(removedNames);
    }

    public int count() {
        return registry.size();
    }

    /**
     * Observes the lifecycle changes of skills managed by {@link SkillManager}.
     */
    public interface SkillLifecycleListener {
        /**
         * Called after one or more skills become available.
         *
         * @param skillNames names of the added skills
         */
        default void onSkillsAdded(Collection<String> skillNames) {
        }

        /**
         * Called after one or more skills stop being available.
         *
         * @param skillNames names of the removed skills
         */
        default void onSkillsRemoved(Collection<String> skillNames) {
        }
    }

    private void notifySkillsAdded(Collection<String> skillNames) {
        SkillLifecycleListener listener = lifecycleListener;
        if (listener != null && skillNames != null && !skillNames.isEmpty()) {
            listener.onSkillsAdded(skillNames.stream().filter(Objects::nonNull).toList());
        }
    }

    private void notifySkillsRemoved(Collection<String> skillNames) {
        SkillLifecycleListener listener = lifecycleListener;
        if (listener != null && skillNames != null && !skillNames.isEmpty()) {
            listener.onSkillsRemoved(skillNames.stream().filter(Objects::nonNull).toList());
        }
    }

    public String getSysOperationId() {
        return sysOperationId;
    }

    public String getDescription() {
        return description;
    }

    private List<Skill> registerRoot(
            BaseFsOperation fs, Path root, boolean shouldOverwrite, boolean shouldUseMetadataName)
            throws IOException {
        List<Skill> registered = new ArrayList<>();
        if (root == null) {
            return registered;
        }

        ListDirsResult dirsResult =
                join(
                        fs.listDirectories(
                                root.toString(),
                                false,
                                null,
                                BaseFsOperation.SortBy.NAME,
                                false,
                                null));
        if (dirsResult.getCode() != 0) {
            Optional<Skill> asFile = createSkillFromPath(fs, root, shouldUseMetadataName);
            if (asFile.isPresent()) {
                addToRegistry(asFile.get(), shouldOverwrite);
                registered.add(asFile.get());
            }
            return registered;
        }

        Optional<Path> directSkillMd = findSkillMd(fs, root.toString());
        if (directSkillMd.isPresent()) {
            Optional<Skill> skill = createSkillFromPath(fs, directSkillMd.get(), shouldUseMetadataName);
            if (skill.isPresent()) {
                addToRegistry(skill.get(), shouldOverwrite);
                registered.add(skill.get());
            }
            return registered;
        }

        for (DiscoveredSkill discovered : discoverSkillDirs(fs, root)) {
            Optional<Skill> skill = createSkillFromPath(fs, discovered.skillMd(), shouldUseMetadataName);
            if (skill.isPresent()) {
                addToRegistry(skill.get(), shouldOverwrite);
                registered.add(skill.get());
            }
        }
        return registered;
    }

    private Optional<Skill> createSkillFromPath(
            BaseFsOperation fs, Path path, boolean shouldUseMetadataName) throws IOException {
        SkillDocument skillDocument = loadSkillDocument(fs, path, shouldUseMetadataName);
        if (skillDocument.description() == null) {
            return Optional.empty();
        }
        Path skillDirectory = path.getParent();
        String folderName = skillDirectory == null ? "" : skillDirectory.getFileName().toString();
        String skillName = shouldUseMetadataName ? skillDocument.metadataName() : folderName;
        return Optional.of(new Skill(skillName, skillDocument.description(), skillDirectory));
    }

    private String loadDescription(BaseFsOperation fs, Path path) throws IOException {
        return loadSkillDocument(fs, path, false).description();
    }

    private SkillDocument loadSkillDocument(BaseFsOperation fs, Path path, boolean shouldUseMetadataName)
            throws IOException {
        description = "";
        Optional<SkillDocumentCache.CacheKey> cacheKey = SkillDocumentCache.cacheKeyFor(fs, path);
        if (cacheKey.isPresent()) {
            Optional<SkillDocumentCache.CachedDocument> cached = SkillDocumentCache.lookup(cacheKey.get());
            if (cached.isPresent()) {
                return applyDocument(cached.get().description(), cached.get().metadataName(),
                        shouldUseMetadataName);
            }
        }
        Optional<SkillDocumentCache.Stamp> before =
                cacheKey.isEmpty() ? Optional.empty() : SkillDocumentCache.stampOf(cacheKey.get());
        String text = readSkillText(fs, path);
        Map<String, Object> yamlData = loadYamlFrontMatter(text);
        if (yamlData == null || !yamlData.containsKey("description")) {
            throw new IllegalArgumentException(
                    "Skill.md file does not contain a description field");
        }
        Object rawMetadataName = yamlData.get("name");
        String metadataName =
                rawMetadataName instanceof String value && !value.isBlank() ? value : null;
        String descriptionText = String.valueOf(yamlData.get("description"));
        cacheParsedDocument(cacheKey, before, descriptionText, metadataName);
        return applyDocument(descriptionText, metadataName, shouldUseMetadataName);
    }

    /**
     * Reads the raw text of a skill document through the file-system channel.
     *
     * @param fs file-system channel to read from
     * @param path SKILL.md path to read
     * @return the document text
     * @throws IOException if the channel rejects the read
     * @throws FileNotFoundException if the channel reports a failure or returns no content
     */
    private String readSkillText(BaseFsOperation fs, Path path) throws IOException {
        ReadFileResult result =
                join(
                        fs.readFile(
                                path.toString(),
                                BaseFsOperation.FileMode.TEXT,
                                null,
                                null,
                                (BaseFsProtocal.LineRange) null,
                                StandardCharsets.UTF_8.name(),
                                BaseFsOperation.DEFAULT_READ_CHUNK_SIZE,
                                null));
        if (result.getCode() != 0) {
            throw new FileNotFoundException(result.getMessage());
        }
        ReadFileData data = result.getData();
        Object content = data == null ? null : data.getContent();
        if (content == null) {
            throw new FileNotFoundException("read_file is None: " + path);
        }
        return content instanceof String value ? value : String.valueOf(content);
    }

    /**
     * Applies a parsed document to this manager, preserving the metadata-name contract.
     *
     * @param descriptionText description parsed from the front matter
     * @param metadataName front-matter name, or null when absent or blank
     * @param shouldUseMetadataName whether the front-matter name is required
     * @return the document to register
     * @throws IllegalArgumentException if the name is required but missing
     */
    private SkillDocument applyDocument(
            String descriptionText, String metadataName, boolean shouldUseMetadataName) {
        if (shouldUseMetadataName && metadataName == null) {
            throw new IllegalArgumentException(
                    "Skill.md file does not contain a valid string name field");
        }
        description = descriptionText;
        return new SkillDocument(descriptionText, metadataName);
    }

    /**
     * Admits a parsed document to the process-level cache when the file did not change while it
     * was being read.
     *
     * @param cacheKey real-path cache key, empty when the read is not cacheable
     * @param before revision stamp observed before the read
     * @param descriptionText description parsed from the front matter
     * @param metadataName front-matter name, or null when absent or blank
     */
    private static void cacheParsedDocument(Optional<SkillDocumentCache.CacheKey> cacheKey,
            Optional<SkillDocumentCache.Stamp> before, String descriptionText, String metadataName) {
        if (cacheKey.isEmpty() || before.isEmpty()) {
            return;
        }
        Optional<SkillDocumentCache.Stamp> after = SkillDocumentCache.stampOf(cacheKey.get());
        if (after.isEmpty() || !before.get().isSameAs(after.get())) {
            return;
        }
        SkillDocumentCache.store(cacheKey.get(), after.get(),
                new SkillDocumentCache.CachedDocument(descriptionText, metadataName));
    }

    private static Map<String, Object> loadYamlFrontMatter(String text) {
        if (text == null || !text.startsWith("---")) {
            return null;
        }
        int end = text.indexOf("---", 3);
        if (end < 0) {
            return null;
        }
        Object loaded = new Yaml().load(text.substring(3, end));
        if (loaded instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    result.put(key, entry.getValue());
                }
            }
            return result;
        }
        return null;
    }

    private BaseFsOperation getFsOperation() {
        if (sysOperationId == null || sysOperationId.isBlank()) {
            throw new IllegalStateException("sys_operation is not available");
        }
        BaseFsOperation fs = fsResolver.apply(sysOperationId);
        if (fs == null) {
            throw new IllegalStateException("sys_operation is not available");
        }
        return fs;
    }

    private static Optional<Path> findSkillMd(BaseFsOperation fs, String directory)
            throws IOException {
        ListFilesResult filesResult =
                join(
                        fs.listFiles(
                                directory,
                                false,
                                null,
                                BaseFsOperation.SortBy.NAME,
                                false,
                                null,
                                null));
        if (filesResult.getCode() != 0) {
            return Optional.empty();
        }
        FileSystemData fileData = filesResult.getData();
        List<FileSystemItem> fileItems = fileData == null ? null : fileData.getListItems();
        if (fileItems == null) {
            return Optional.empty();
        }
        for (FileSystemItem item : fileItems) {
            if (item == null || item.getName() == null || item.getPath() == null) {
                continue;
            }
            String fileName = item.getName() == null ? "" : item.getName().toLowerCase(Locale.ROOT);
            if ("skill.md".equals(fileName)) {
                return Optional.of(Path.of(item.getPath()));
            }
        }
        return Optional.empty();
    }

    private void addToRegistry(Skill skill, boolean shouldOverwrite) {
        if (!shouldOverwrite && registry.containsKey(skill.getName())) {
            throw new IllegalArgumentException("Skill already exists: " + skill.getName());
        }
        boolean isAdded = registry.get(skill.getName()) == null;
        registry.put(skill.getName(), skill);
        if (isAdded) {
            notifySkillsAdded(List.of(skill.getName()));
        }
    }

    private void removeStaleSkills(Set<String> discoveredKeys) {
        Set<String> staleKeys = new LinkedHashSet<>(updateAtCache.keySet());
        staleKeys.removeAll(discoveredKeys);
        Set<String> removedNames = new LinkedHashSet<>();
        for (String key : staleKeys) {
            Skill stale = findSkillByDirectory(key);
            if (stale != null) {
                if (registry.remove(stale.getName()) != null) {
                    removedNames.add(stale.getName());
                }
            }
            updateAtCache.remove(key);
        }
        notifySkillsRemoved(removedNames);
    }

    private List<DiscoveredSkill> discoverSkillDirs(BaseFsOperation fs, Path root) {
        List<DiscoveredSkill> discovered = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        try {
            walkSkillDirs(fs, root, discovered, visited);
        } catch (IOException error) {
            Loggers.AGENT.warning(
                    "Failed to discover skills under {}: {}", root, error.getMessage());
        }
        return discovered;
    }

    /**
     * Recursively walk {@code directory} looking for skill packages. Stop at the first directory
     * that contains {@code SKILL.md}/{@code Skill.md}.
     */
    private void walkSkillDirs(
            BaseFsOperation fs, Path directory, List<DiscoveredSkill> found, Set<String> visited)
            throws IOException {
        if (directory == null || !visited.add(visitKey(directory))) {
            return;
        }
        ListDirsResult dirsResult =
                join(
                        fs.listDirectories(
                                directory.toString(),
                                false,
                                null,
                                BaseFsOperation.SortBy.NAME,
                                false,
                                null));
        if (dirsResult.getCode() != 0) {
            return;
        }
        FileSystemData dirData = dirsResult.getData();
        List<FileSystemItem> dirItems = dirData == null ? null : dirData.getListItems();
        if (dirItems == null) {
            return;
        }
        List<FileSystemItem> ordered = new ArrayList<>(dirItems);
        ordered.sort(Comparator.comparing(item -> item.getName() == null ? "" : item.getName()));
        for (FileSystemItem child : ordered) {
            if (child == null || child.getPath() == null || child.getName() == null) {
                continue;
            }
            if (shouldSkipSkillScanDir(child.getName())) {
                continue;
            }
            Optional<Path> childSkillMd = findSkillMd(fs, child.getPath());
            Path childDir = Path.of(child.getPath()).toAbsolutePath().normalize();
            if (childSkillMd.isPresent()) {
                found.add(new DiscoveredSkill(childDir, childSkillMd.get()));
                continue;
            }
            walkSkillDirs(fs, childDir, found, visited);
        }
    }

    private static boolean shouldSkipSkillScanDir(String name) {
        return name.startsWith(".") || SKILL_SCAN_SKIP_DIRS.contains(name);
    }

    private static String visitKey(Path directory) {
        try {
            return directory.toRealPath().toString();
        } catch (IOException error) {
            return directory.toAbsolutePath().normalize().toString();
        }
    }

    private static long skillMdSizeBytes(Path skillMd) {
        try {
            if (skillMd != null && Files.exists(skillMd)) {
                return Files.size(skillMd);
            }
        } catch (IOException ignored) {
            // Fall through to 0.
        }
        return 0L;
    }

    private static long skillMdMtime(Path skillMd) {
        try {
            if (skillMd != null && Files.exists(skillMd)) {
                return Files.getLastModifiedTime(skillMd).toMillis();
            }
        } catch (IOException ignored) {
            // Fall through to 0.
        }
        return 0L;
    }

    private static BaseFsOperation resolveFsOperation(String sysOperationId) {
        try {
            Class<?> runnerType = Class.forName("com.openjiuwen.core.runner.Runner");
            Object resourceMgr = runnerType.getMethod("resourceMgr").invoke(null);
            Object sysOperation =
                    resourceMgr
                            .getClass()
                            .getMethod("getSysOperation", String.class)
                            .invoke(resourceMgr, sysOperationId);
            if (sysOperation == null) {
                return null;
            }
            Method fsMethod = sysOperation.getClass().getMethod("fs");
            Object fs = fsMethod.invoke(sysOperation);
            return fs instanceof BaseFsOperation operation ? operation : null;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(
                    "failed to resolve sys_operation " + sysOperationId, error);
        }
    }

    private static <T> T join(CompletableFuture<T> future) throws IOException {
        try {
            return future.join();
        } catch (CompletionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            if (cause instanceof IOException ioException) {
                throw ioException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IOException(cause);
        }
    }

    private record SkillDocument(String description, String metadataName) {}

    private record DiscoveredSkill(Path directory, Path skillMd) {}
}

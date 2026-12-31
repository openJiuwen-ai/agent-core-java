/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Serializes candidate adoption for one agent. No state is attached to a request.
 *
 * @since 0.1.19
 */
public final class RemoteSkillInstallation {
    private final Installer installer;
    private List<RemoteSkillRepository> repositories = List.of();
    private List<Source> installed = List.of();
    private long generation;
    private CompletableFuture<Void> pending;
    private boolean isRefreshing;
    private SkillSandboxConfig configuredSandbox;
    private SkillSandboxConfig activeSandbox;
    private boolean isPrepared;
    private Map<Path, String> fixedPaths = Map.of();
    private final Map<TargetKey, Map<Path, String>> sessionPaths = new LinkedHashMap<>();
    private final Map<TargetKey, CompletableFuture<Void>> ensuring = new LinkedHashMap<>();

    /**
     * Creates an installation coordinator for one agent.
     *
     * @param installer callback that registers the selected skills
     */
    public RemoteSkillInstallation(Installer installer) {
        this.installer = installer;
    }

    private record TargetKey(String scope, String instanceId, Path mountedRoot, String targetRoot) {
        static TargetKey of(SkillSandboxTarget target) {
            return new TargetKey(target.authorizationScope(), target.instanceId(),
                    target.mountedHostRoot(), target.targetRoot());
        }
    }

    /**
     * A repository and its verified host selection.
     *
     * @param repository owner of the host selection
     * @param prepared verified host files and metadata
     */
    public record Source(RemoteSkillRepository repository, PreparedSkills prepared) {
    }

    /**
     * Agent-specific operation that registers or mounts the prepared selection.
     */
    @FunctionalInterface
    public interface Installer {
        /**
         * Replaces the agent-visible selection.
         *
         * @param previous selection currently visible to the agent
         * @param candidate selection to register
         * @param isSandbox whether execution uses a sandbox
         * @throws IOException if the candidate cannot be installed
         */
        void install(List<Source> previous, List<Source> candidate, boolean isSandbox) throws IOException;
    }

    /**
     * Configures the sandbox for the next prepare or refresh.
     *
     * @param config target configuration, or null for host-only operation
     */
    public synchronized void configureSandbox(SkillSandboxConfig config) {
        configuredSandbox = config;
        generation++;
        pending = null;
    }

    /**
     * Installs the current host selection in the authorized target.
     *
     * @param target concrete sandbox authorized by the application
     * @return completion after target files are verified
     */
    public synchronized CompletionStage<Void> ensure(SkillSandboxTarget target) {
        if (!isPrepared || activeSandbox == null || target == null) {
            return CompletableFuture.failedStage(
                    new IllegalStateException("Prepare host skills and authorize a target first"));
        }
        var key = TargetKey.of(target);
        if ((activeSandbox.fixedTarget() != null && key.equals(TargetKey.of(activeSandbox.fixedTarget())))
                || sessionPaths.containsKey(key)) {
            return CompletableFuture.completedStage(null);
        }
        if (activeSandbox.sessionTarget() == null) {
            return CompletableFuture.failedStage(new IllegalArgumentException("Different fixed sandbox"));
        }
        var inFlight = ensuring.get(key);
        if (inFlight != null) {
            return inFlight.minimalCompletionStage();
        }
        List<Source> selection = installed;
        var future = CompletableFuture.runAsync(() -> {
            try {
                Map<Path, String> paths = SkillExecutionPaths.install(target, index(selection).values());
                synchronized (this) {
                    if (selection != installed) {
                        throw new IllegalStateException("Installed skills changed during sandbox preparation");
                    }
                    sessionPaths.put(key, paths);
                }
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }, RemoteSkillIo.contextExecutor());
        ensuring.put(key, future);
        future.whenComplete((ignored, error) -> {
            synchronized (this) {
                ensuring.remove(key, future);
            }
        });
        return future.minimalCompletionStage();
    }

    /**
     * Checks whether the active installation uses per-session targets.
     *
     * @return true when the current configuration resolves a target per session
     */
    public synchronized boolean usesSessionTargets() {
        return activeSandbox != null && activeSandbox.sessionTarget() != null;
    }

    /**
     * Finds the active sandbox for a session after installation.
     *
     * @param session current session context, required for session-scoped targets
     * @return the installed target, or empty when the agent has no active sandbox
     * @throws IllegalStateException if required sandbox preparation is incomplete
     */
    public synchronized Optional<SkillSandboxTarget> currentTarget(Object session) {
        if (activeSandbox == null) {
            if (configuredSandbox != null) {
                throw new IllegalStateException("Skill sandbox preparation is incomplete");
            }
            return Optional.empty();
        }
        if (activeSandbox.fixedTarget() != null) {
            return Optional.of(activeSandbox.fixedTarget());
        }
        SkillSandboxTarget target = session == null ? null : activeSandbox.sessionTarget().apply(session);
        if (target == null || !sessionPaths.containsKey(TargetKey.of(target))) {
            throw new IllegalStateException("Skills have not been installed in this authorized sandbox");
        }
        return Optional.of(target);
    }

    /**
     * Resolves the sandbox directory for a remote skill.
     *
     * @param host directory containing the verified skill on the host
     * @param session current session context, required for session-scoped targets
     * @return the sandbox directory when the skill has a sandbox installation
     */
    public synchronized Optional<String> executionDirectory(Path host, Object session) {
        if (activeSandbox == null || host == null || installed.stream().noneMatch(source ->
                source.prepared().skills().stream().anyMatch(item -> item.directory().equals(host)))) {
            return Optional.empty();
        }
        return currentTarget(session).map(target -> {
            Map<Path, String> paths = activeSandbox.fixedTarget() != null ? fixedPaths
                    : sessionPaths.get(TargetKey.of(target));
            return paths.get(host);
        });
    }

    /**
     * Sets repositories for the next prepare or refresh.
     *
     * @param sources repositories in selection order
     */
    public synchronized void configure(List<RemoteSkillRepository> sources) {
        List<RemoteSkillRepository> unique = new ArrayList<>();
        for (RemoteSkillRepository source : List.copyOf(sources)) {
            if (unique.stream().noneMatch(existing -> existing == source)) {
                unique.add(source);
            }
        }
        repositories = List.copyOf(unique);
        generation++;
        pending = null;
    }

    /**
     * Invalidates outstanding preparation and releases this consumer during Rail teardown.
     */
    public synchronized void detach() {
        configure(List.of());
        installed = List.of();
        isPrepared = false;
        sessionPaths.clear();
        ensuring.clear();
        fixedPaths = Map.of();
        activeSandbox = null;
    }

    /**
     * Prepares host skills and adopts the verified selection.
     *
     * @param shouldRefresh whether to recheck the remote repositories
     * @return completion after the agent adopts the selection
     */
    public synchronized CompletionStage<Void> prepare(boolean shouldRefresh) {
        if (pending != null && !pending.isDone() && (!shouldRefresh || isRefreshing)) {
            return pending.minimalCompletionStage();
        }
        long ticket = ++generation;
        isRefreshing = shouldRefresh;
        List<CompletableFuture<Source>> tasks = repositories.stream().map(repo ->
                CompletableFuture.completedStage(repo)
                        .thenCompose(source -> shouldRefresh ? source.refreshAsync() : source.prepareAsync())
                        .thenApply(prepared -> new Source(repo, prepared)).toCompletableFuture()).toList();
        if (tasks.isEmpty() && installed.isEmpty() && configuredSandbox == null && activeSandbox == null) {
            return CompletableFuture.completedStage(null);
        }
        pending = CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new))
                .thenRunAsync(() -> adopt(ticket, tasks), RemoteSkillIo.contextExecutor());
        return pending.minimalCompletionStage();
    }

    private synchronized void adopt(long ticket, List<CompletableFuture<Source>> tasks) {
        if (generation != ticket) {
            throw new IllegalStateException("Remote skill configuration was superseded");
        }
        List<Source> candidates = tasks.stream().map(CompletableFuture::join).toList();
        try {
            for (Source source : candidates) {
                source.prepared().validateLayout();
            }
            var required = index(candidates);
            boolean hasChanged = !isPrepared || !candidates.equals(installed)
                    || !java.util.Objects.equals(configuredSandbox, activeSandbox);
            Map<Path, String> paths = fixedPaths;
            if (hasChanged) {
                paths = configuredSandbox == null || configuredSandbox.fixedTarget() == null ? Map.of()
                        : SkillExecutionPaths.install(configuredSandbox.fixedTarget(), required.values());
            }
            installer.install(installed, candidates, configuredSandbox != null);
            if (hasChanged) {
                installed = candidates;
                activeSandbox = configuredSandbox;
                fixedPaths = paths;
                sessionPaths.clear();
                ensuring.clear();
            }
            isPrepared = true;
        } catch (IOException error) {
            throw new UncheckedIOException("Cannot install remote skills", error);
        }
    }

    /**
     * Indexes selected skills by unique skill name.
     *
     * @param sources prepared repository selections
     * @return an index in selection order
     */
    public static Map<String, PreparedSkill> index(List<Source> sources) {
        Map<String, PreparedSkill> names = new LinkedHashMap<>();
        for (Source source : sources) {
            for (PreparedSkill skill : source.prepared().skills()) {
                PreparedSkill other = names.putIfAbsent(skill.name(), skill);
                if (other != null) {
                    throw conflict(skill, other.directory());
                }
            }
        }
        return names;
    }

    /**
     * Describes a collision between a candidate skill and an existing registration.
     *
     * @param skill candidate skill
     * @param other directory already associated with the name
     * @return exception describing both directories
     */
    public static IllegalStateException conflict(PreparedSkill skill, Path other) {
        return new IllegalStateException("Skill name conflict for " + skill.name() + ": expected "
                + skill.directory() + ", existing " + other);
    }
}

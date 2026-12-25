/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.singleagent.skills.Skill;
import com.openjiuwen.core.singleagent.skills.SkillSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;

/**
 * Template for verified multi-file repositories. Storage must be outside application scan roots.
 *
 * @param <C> provider-specific selection pinned to a resolved revision
 * @since 0.1.19
 */
public abstract class AbstractRemoteSkillRepository<C
        extends AbstractRemoteSkillRepository.ResolvedSelection> implements RemoteSkillRepository {
    private final Path storage;
    private CompletableFuture<PreparedSkills> pending;
    private volatile PreparedSkills prepared;

    /**
     * Creates a repository whose verified selections are stored on the host.
     *
     * @param storage repository-owned directory outside all application scan roots
     */
    protected AbstractRemoteSkillRepository(Path storage) {
        this.storage = Objects.requireNonNull(storage).toAbsolutePath().normalize();
    }

    /**
     * Checks that the adapter can use its configured credentials.
     *
     * @throws IOException if credentials cannot be used
     */
    protected abstract void authenticate() throws IOException;

    /**
     * Resolves the remote selection to download.
     *
     * @return resolved candidate
     * @throws IOException if the selection cannot be resolved
     */
    protected abstract C resolve() throws IOException;

    /**
     * Downloads all selected skill files into staging.
     *
     * @param candidate resolved remote selection
     * @param files staging writer
     * @return stable source IDs keyed by immediate staging directory
     * @throws IOException if downloading fails
     */
    protected abstract Map<String, String> download(C candidate, CandidateFiles files) throws IOException;

    /**
     * Checks the downloaded files against the resolved selection.
     *
     * @param candidate resolved remote selection
     * @param staging directory with the downloaded files
     * @throws IOException if verification fails
     */
    protected abstract void verify(C candidate, Path staging) throws IOException;

    /**
     * A remote selection with the revision used to prepare its skill files.
     *
     * @since 0.1.19
     */
    public interface ResolvedSelection {
        /**
         * Returns the provider-specific revision of this selection.
         *
         * @return the revision recorded for the published skills
         */
        String resolvedRevision();
    }

    @Override
    public final synchronized CompletionStage<PreparedSkills> prepareAsync() {
        return prepared == null ? refreshAsync() : CompletableFuture.completedStage(prepared);
    }

    @Override
    public final synchronized CompletionStage<PreparedSkills> refreshAsync() {
        if (pending == null || pending.isDone()) {
            try {
                pending = CompletableFuture.supplyAsync(this::prepareCandidate, RemoteSkillIo.contextExecutor());
            } catch (RejectedExecutionException error) {
                return CompletableFuture.failedStage(error);
            }
        }
        return pending.minimalCompletionStage();
    }

    private PreparedSkills prepareCandidate() {
        Preparation preparation = new Preparation();
        var outcome = IsolatedActions.callIsolated(preparation::run);
        if (!outcome.hasFailure()) {
            return outcome.value();
        }
        Throwable cause = outcome.failure();
        if (cause instanceof Error fatal) {
            throw fatal;
        }
        var failure = preparationFailure(preparation.phase, cause);
        if (preparation.batch != null) {
            try {
                deleteBatch(preparation.batch);
            } catch (IOException cleanup) {
                failure.addSuppressed(new IOException("Failed to clean up the remote skill candidate"));
            }
        }
        throw failure;
    }

    /**
     * Maps a preparation failure to the exception returned to callers.
     *
     * @param phase preparation stage
     * @param cause original failure
     * @return the provider's preparation exception
     */
    protected IllegalStateException preparationFailure(String phase, Throwable cause) {
        return new IllegalStateException(getClass().getSimpleName() + " failed during "
                + phase + ": " + cause.getMessage(), cause);
    }

    private final class Preparation {
        private Path batch;
        private String phase = "authentication";

        private PreparedSkills run() throws IOException {
            authenticate();
            phase = "revision resolution";
            C candidate = resolve();
            phase = "download";
            Files.createDirectories(storage);
            batch = Files.createTempDirectory(storage.toRealPath(), "install-");
            Path staging = Files.createDirectory(batch.resolve("staging"));
            CandidateFiles files = new CandidateFiles(staging);
            Map<String, String> ids = download(candidate, files);
            phase = "integrity verification";
            verify(candidate, staging);
            phase = "directory validation";
            PreparedSkills result = assembleSelection(batch, files, ids, candidate);
            if (prepared != null && sameSelection(prepared, result)) {
                deleteBatch(batch);
                return prepared;
            }
            prepared = result;
            return result;
        }
    }

    private PreparedSkills assembleSelection(Path batch, CandidateFiles files, Map<String, String> ids, C candidate)
            throws IOException {
        Path ready = Files.createDirectory(batch.resolve("ready"));
        List<PreparedSkill> skills = new ArrayList<>();
        try (var children = Files.list(files.staging)) {
            for (Path dir : children.sorted().toList()) {
                skills.add(assembleSkill(dir, ready, files, ids, candidate));
            }
        }
        if (ids.size() != skills.size()) {
            throw new IOException("Missing required skill directories: " + ids.keySet());
        }
        Files.delete(files.staging);
        PreparedSkills result = new PreparedSkills(ready, skills);
        result.validateLayout();
        return result;
    }

    private PreparedSkill assembleSkill(Path dir, Path ready, CandidateFiles files, Map<String, String> ids,
            C candidate) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(dir.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing required skill document in " + dir);
        }
        String sourceName = dir.getFileName().toString();
        String name = PreparedSkills.effectiveName(dir);
        if (!CandidateFiles.safeSegment(name)) {
            throw new IOException("Invalid skill name or description in " + dir);
        }
        Path target = ready.resolve(name);
        String digest = directoryDigest(dir);
        Files.move(dir, target);
        return new PreparedSkill(ids.get(sourceName), name, target, candidate.resolvedRevision(), digest,
                files.executables.getOrDefault(sourceName, java.util.Set.of()));
    }

    private static boolean sameSelection(PreparedSkills old, PreparedSkills next) throws IOException {
        if (old.skills().size() != next.skills().size() || !Files.isDirectory(old.scanRoot())) {
            return false;
        }
        for (int i = 0; i < old.skills().size(); i++) {
            PreparedSkill a = old.skills().get(i);
            PreparedSkill b = next.skills().get(i);
            boolean hasSameIdentity = a.name().equals(b.name()) && a.sourceSkillId().equals(b.sourceSkillId())
                    && Objects.equals(a.resolvedRevision(), b.resolvedRevision());
            if (!hasSameIdentity || !a.executableFiles().equals(b.executableFiles())
                    || !a.contentDigest().equals(b.contentDigest()) || !Files.isDirectory(a.directory())
                    || !a.contentDigest().equals(directoryDigest(a.directory()))) {
                return false;
            }
        }
        return true;
    }

    private static void deleteBatch(Path batch) throws IOException {
        try (var paths = Files.walk(batch)) {
            for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    private static String directoryDigest(Path dir) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.sorted().toList()) {
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unsupported skill entry " + path);
                }
                byte[] name = dir.relativize(path).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(name.length).array());
                digest.update(name);
                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(Files.size(path)).array());
                digest.update(Files.readAllBytes(path));
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @Override
    public SkillSource source() {
        return SkillSource.FILESYSTEM;
    }

    @Override
    public final List<Skill> loadAll() {
        PreparedSkills result = prepared;
        if (result == null) {
            throw new IllegalStateException("Remote skill repository has not been prepared");
        }
        return result.loadAll();
    }

    /** Writes only new regular files into a fresh, private staging directory. */
    public static final class CandidateFiles {
        /** Maximum size accepted for one downloaded file, in bytes. */
        public static final int MAX_FILE_BYTES = 10 * 1024 * 1024;

        private final Path staging;
        private final Map<String, java.util.Set<String>> executables = new java.util.HashMap<>();
        private long total;
        private int count;

        private CandidateFiles(Path staging) {
            this.staging = staging;
        }

        /**
         * Writes a non-executable file into the staging directory.
         *
         * @param relative path relative to staging
         * @param data file bytes
         * @throws IOException if the file cannot be written
         */
        public void write(Path relative, byte[] data) throws IOException {
            write(relative, data, false);
        }

        /**
         * Writes a file and records its executable bit.
         *
         * @param relative path relative to staging
         * @param data file bytes
         * @param isExecutable whether the file is executable
         * @throws IOException if the file cannot be written
         */
        public void write(Path relative, byte[] data, boolean isExecutable) throws IOException {
            if (relative.getRoot() != null || relative.getNameCount() < 2) {
                throw new IOException("Invalid skill-relative path " + relative);
            }
            for (Path segment : relative) {
                if (!safeSegment(segment.toString())) {
                    throw new IOException("Unsafe skill path " + relative);
                }
            }
            total += data.length;
            if (data.length > MAX_FILE_BYTES || total > 100L * 1024 * 1024 || ++count > 10000) {
                throw new IOException("Remote skill download limit exceeded");
            }
            Path target = staging.resolve(relative);
            Files.createDirectories(target.getParent());
            Files.write(target, data, StandardOpenOption.CREATE_NEW);
            if (isExecutable) {
                executables.computeIfAbsent(relative.getName(0).toString(), key -> new java.util.HashSet<>())
                        .add(relative.subpath(1, relative.getNameCount()).toString().replace('\\', '/'));
                if (Files.getFileStore(target).supportsFileAttributeView("posix")) {
                    Files.setPosixFilePermissions(target,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
                }
            }
        }

        /**
         * Checks whether a name can be used as one portable path component.
         *
         * @param name candidate path component
         * @return true for a supported component
         */
        public static boolean safeSegment(String name) {
            return !name.isBlank() && !name.endsWith(".") && !name.endsWith(" ")
                    && !name.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])([.].*)?")
                    && name.chars().noneMatch(c -> c < 32 || "/\\:\"<>|?*".indexOf(c) >= 0);
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.singleagent.skills.repository.AbstractRemoteSkillRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * GitHub skill selection. Each check resolves the ref once and verifies Git blob identities.
 *
 * @since 0.1.19
 */
public final class GitHubSkillRepository extends AbstractRemoteSkillRepository<GitHubSkillRepository.Selection> {
    private final RemoteSkillUtil client;
    private final GitHubTree tree;
    private final Supplier<String> credentials;

    /**
     * Creates a repository adapter for a GitHub skill selection.
     *
     * @param tree repository, ref, and selected location
     * @param storage host directory for prepared selections
     * @param credentials supplies the current GitHub token
     */
    public GitHubSkillRepository(GitHubTree tree, Path storage, Supplier<String> credentials) {
        this(tree, storage, credentials, new RemoteSkillUtil(null));
    }

    GitHubSkillRepository(GitHubTree tree, Path storage, Supplier<String> credentials, RemoteSkillUtil client) {
        super(storage);
        this.tree = tree.cloneTree();
        this.credentials = credentials;
        this.client = client;
    }

    /**
     * Checks whether another source selects the same repository, ref, and location.
     *
     * @param other GitHub source to compare
     * @return true if the selections refer to the same GitHub source
     */
    public boolean selects(GitHubTree other) {
        return tree.getRepoOwner().equalsIgnoreCase(other.getRepoOwner())
                && tree.getRepoName().equalsIgnoreCase(other.getRepoName())
                && tree.getTreeRef().equals(other.getTreeRef())
                && tree.getDirectory().normalize().equals(other.getDirectory().normalize());
    }

    @Override
    protected void authenticate() {
        // GitHub authenticates the API requests, including revision resolution.
    }

    @Override
    protected IllegalStateException preparationFailure(String phase, Throwable cause) {
        // The exception chain can be rendered by SDK callers and hosting services.
        String message = "GitHubSkillRepository failed during " + phase;
        if (cause instanceof GitHubError.PublicDiagnostic diagnostic) {
            message += ": " + diagnostic.getMessage();
        }
        if (cause instanceof IOException || cause instanceof UncheckedIOException) {
            message += ": Failed to prepare local skill files";
        }
        return new IllegalStateException(message);
    }

    @Override
    protected Selection resolve() {
        String token = credentials == null ? null : readCredentials();
        GitHubTree pinned = tree.cloneTree();
        String commit = objectId(client.query(tree, "commits/", tree.getTreeRef(), token, false).path("sha"));
        pinned.setTreeRef(commit);
        Path scope = tree.getDirectory().normalize();
        if (scope.isAbsolute()) {
            scope = scope.getRoot().relativize(scope);
        }
        JsonNode root = tree(commit, token, true);
        Map<Path, JsonNode> entries = new LinkedHashMap<>();
        if (!root.path("truncated").booleanValue()) {
            addEntries(entries, root, Path.of(""), scope, null);
        } else {
            ArrayDeque<TreeEntry> queue = new ArrayDeque<>();
            queue.add(new TreeEntry(Path.of(""), commit));
            while (!queue.isEmpty()) {
                TreeEntry entry = queue.remove();
                JsonNode page = tree(entry.sha(), token, false);
                if (page.path("truncated").booleanValue()) {
                    throw new GitHubError.PublicDiagnostic("Incomplete GitHub tree");
                }
                addEntries(entries, page, entry.path(), scope, queue);
            }
        }
        if (!scope.toString().isEmpty() && (!entries.containsKey(scope)
                || !"tree".equals(entries.get(scope).path("type").asText()))) {
            throw new GitHubError.PublicDiagnostic("Missing GitHub skill directory");
        }
        return new Selection(pinned, token, entries);
    }

    private String readCredentials() {
        var outcome = IsolatedActions.callIsolated(credentials::get);
        if (outcome.failure() instanceof Error fatal) {
            throw fatal;
        }
        if (outcome.hasFailure()) {
            throw new GitHubError.PublicDiagnostic("GitHub credential provider failed");
        }
        return outcome.value();
    }

    private JsonNode tree(String sha, String token, boolean isRecursive) {
        JsonNode data = client.query(tree, "git/trees/", sha, token, isRecursive);
        if (!data.path("tree").isArray() || !data.path("truncated").isBoolean()) {
            throw new GitHubError.PublicDiagnostic("Incomplete GitHub tree response");
        }
        return data;
    }

    private static void addEntries(Map<Path, JsonNode> entries, JsonNode page, Path parent, Path scope,
            ArrayDeque<TreeEntry> queue) {
        for (JsonNode item : page.path("tree")) {
            String raw = item.path("path").asText();
            for (String segment : raw.split("/", -1)) {
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)
                        || segment.indexOf('\\') >= 0 || segment.indexOf(':') >= 0) {
                    throw new GitHubError.PublicDiagnostic("Unsafe GitHub tree entry");
                }
            }
            Path path = parent.resolve(raw);
            if (!scope.toString().isEmpty() && !path.startsWith(scope) && !scope.startsWith(path)) {
                continue;
            }
            String type = item.path("type").asText();
            if (!List.of("tree", "blob", "commit").contains(type) || entries.putIfAbsent(path, item) != null
                    || entries.size() > 100000) {
                throw new GitHubError.PublicDiagnostic("Invalid or oversized GitHub tree");
            }
            if (queue != null && "tree".equals(type)) {
                queue.add(new TreeEntry(path, objectId(item.path("sha"))));
            }
        }
    }

    @Override
    protected Map<String, String> download(Selection candidate, CandidateFiles files) throws IOException {
        for (Blob blob : candidate.blobs) {
            files.write(blob.relative(), readBlob(candidate, blob), blob.isExecutable());
        }
        return candidate.ids;
    }

    byte[] readBlob(Selection candidate, Blob blob) {
        byte[] data = client.downloadFileFromGithub(candidate.pinned, blob.remote(), candidate.token);
        if (!blob.sha().equals(blobId(data))) {
            throw new GitHubError.PublicDiagnostic("Git blob integrity mismatch");
        }
        return data;
    }

    @Override
    protected void verify(Selection candidate, Path staging) throws IOException {
        for (Blob blob : candidate.blobs) {
            if (!blob.sha().equals(blobId(Files.readAllBytes(staging.resolve(blob.relative()))))) {
                throw new GitHubError.PublicDiagnostic("Installed Git blob mismatch");
            }
        }
    }

    private static String objectId(JsonNode value) {
        String sha = value.asText();
        if (!sha.matches("[0-9a-fA-F]{40}")) {
            throw new GitHubError.PublicDiagnostic("Invalid Git object ID");
        }
        return sha.toLowerCase(Locale.ROOT);
    }

    static String blobId(byte[] bytes) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-1");
            hash.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(hash.digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private record TreeEntry(Path path, String sha) {
    }
    record Blob(String remote, Path relative, String sha, boolean isExecutable) {
    }

    static final class Selection implements ResolvedSelection {
        final GitHubTree pinned;
        final String token;
        final Map<String, String> ids = new LinkedHashMap<>();
        final List<Blob> blobs = new ArrayList<>();
        final List<RemoteSkillUtil.GitHubBlob> files = new ArrayList<>();

        Selection(GitHubTree pinned, String token, Map<Path, JsonNode> entries) {
            this.pinned = pinned;
            this.token = token;
            var roots = new java.util.LinkedHashSet<Path>();
            entries.forEach((path, item) -> {
                if ("blob".equals(item.path("type").asText())) {
                    files.add(new RemoteSkillUtil.GitHubBlob(path.toString().replace('\\', '/')));
                    if (path.getParent() != null && "SKILL.md".equals(path.getFileName().toString())) {
                        Path root = path.getParent();
                        String name = root.getFileName().toString();
                        if (ids.putIfAbsent(name, root.toString().replace('\\', '/')) != null) {
                            throw new GitHubError.PublicDiagnostic("Duplicate GitHub skill directory");
                        }
                        roots.add(root);
                    }
                }
            });
            entries.forEach((path, item) -> {
                if ("tree".equals(item.path("type").asText())) {
                    return;
                }
                for (Path root = path.getParent(); root != null; root = root.getParent()) {
                    if (roots.contains(root)) {
                        addBlob(path, item, root);
                    }
                }
            });
        }

        @Override
        public String resolvedRevision() {
            return pinned.getTreeRef();
        }

        private void addBlob(Path path, JsonNode item, Path root) {
            String mode = item.path("mode").asText();
            if (!("100644".equals(mode) || "100755".equals(mode))
                    || !"blob".equals(item.path("type").asText())) {
                throw new GitHubError.PublicDiagnostic("Unsupported Git skill entry");
            }
            Path relative = root.getFileName().resolve(root.relativize(path));
            for (Path segment : relative) {
                if (!CandidateFiles.safeSegment(segment.toString())) {
                    throw new GitHubError.PublicDiagnostic("Unsafe skill filename");
                }
            }
            blobs.add(new Blob(path.toString().replace('\\', '/'), relative,
                    objectId(item.path("sha")), "100755".equals(mode)));
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.skills.repository.AbstractRemoteSkillRepository.CandidateFiles;
import com.openjiuwen.core.sysop.BaseFsOperation;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/**
 * Utilities for discovering and downloading remote GitHub skills.
 *
 * <p>Mirrors Python's {@code RemoteSkillUtil} in
 * {@code openjiuwen/core/single_agent/skills/remote_skill_util.py}.</p>
 */
public class RemoteSkillUtil {
    public static final String GITHUB_API = "https://api.github.com";
    public static final Path SKILLS_DIR = Path.of("skills");
    public static final String SKILL_FILE_NAME = "SKILL.md";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ACCEPT_GITHUB_JSON = "application/vnd.github+json";
    private static final String ACCEPT_GITHUB_RAW = "application/vnd.github.raw";

    private String sysOperationId;
    private final String githubApi;
    private final HttpTransport transport;
    private final Function<String, BaseFsOperation> fsResolver;

    public RemoteSkillUtil(String sysOperationId) {
        this(sysOperationId, SharedHttpClientHolder.CLIENT);
    }

    public RemoteSkillUtil(String sysOperationId, HttpClient httpClient) {
        this(sysOperationId, GITHUB_API, new JavaHttpTransport(httpClient), RemoteSkillUtil::resolveFsOperation);
    }

    RemoteSkillUtil(String sysOperationId,
                    String githubApi,
                    HttpTransport transport,
                    Function<String, BaseFsOperation> fsResolver) {
        this.sysOperationId = sysOperationId;
        this.githubApi = normalizeEndpoint(githubApi);
        this.transport = transport == null
                ? new JavaHttpTransport(SharedHttpClientHolder.CLIENT)
                : transport;
        this.fsResolver = fsResolver == null ? RemoteSkillUtil::resolveFsOperation : fsResolver;
    }

    /**
     * Returns the process-wide GitHub client so tests can assert that instances share it.
     *
     * @return the shared client
     * @since 0.1.19
     */
    static HttpClient sharedHttpClientForTesting() {
        return SharedHttpClientHolder.CLIENT;
    }

    /**
     * Returns the client this instance sends GitHub requests with.
     *
     * @return the client of the instance transport, or empty for a custom transport
     * @since 0.1.19
     */
    Optional<HttpClient> httpClientForTesting() {
        return transport instanceof JavaHttpTransport javaTransport
                ? Optional.of(javaTransport.httpClient())
                : Optional.empty();
    }

    public String getSysOperationId() {
        return sysOperationId;
    }

    public void setSysOperationId(String sysOperationId) {
        this.sysOperationId = sysOperationId;
    }

    public void set_sys_operation_id(String sysOperationId) {
        setSysOperationId(sysOperationId);
    }

    public List<GitHubBlob> listGithubFiles(GitHubTree tree, String token) {
        return List.copyOf(adapter(tree, token).resolve().files);
    }

    public List<GitHubBlob> listGitHubFiles(GitHubTree tree, String token) {
        return listGithubFiles(tree, token);
    }

    public SearchResult searchGithubForSkills(GitHubTree tree, String token) {
        return searchGitHubForSkills(tree, token);
    }

    public SearchResult searchGitHubForSkills(GitHubTree tree, String token) {
        GitHubSkillRepository.Selection selection = adapter(tree, token).resolve();
        return new SearchResult(selection.blobs.stream()
                .map(blob -> new SkillFile(blob.remote(), blob.relative())).toList(),
                selection.ids.keySet().stream().map(Path::of).toList());
    }

    public SearchResult search_github_for_skills(GitHubTree tree, String token) {
        return searchGitHubForSkills(tree, token);
    }

    public byte[] downloadFileFromGithub(GitHubTree tree, String filePath, String token) {
        return downloadFileFromGithub(githubApi, transport, tree, filePath, token);
    }

    public byte[] download_file_from_github(GitHubTree tree, String filePath, String token) {
        return downloadFileFromGithub(tree, filePath, token);
    }

    public static byte[] downloadFileFromGitHub(GitHubTree tree, String filePath, String token) {
        return downloadFileFromGithub(GITHUB_API, new JavaHttpTransport(SharedHttpClientHolder.CLIENT), tree,
                filePath, token);
    }

    /**
     * Java-friendly wrapper used by existing callers. The snake_case method keeps Python's dynamic
     * string-or-list return behavior for direct parity checks.
     */
    public List<Path> uploadSkillFromGithub(GitHubTree tree, String skillsDir, String token) {
        Object result = uploadSkillFromGithubResult(tree, skillsDir, token);
        if (result instanceof List<?> values) {
            List<Path> paths = new ArrayList<>();
            for (Object value : values) {
                if (value instanceof Path path) {
                    paths.add(path);
                } else if (value != null) {
                    paths.add(Path.of(String.valueOf(value)));
                }
            }
            return paths;
        }
        return List.of();
    }

    public List<Path> uploadSkillFromGitHub(GitHubTree tree, String skillsDir, String token) {
        return uploadSkillFromGithub(tree, skillsDir, token);
    }

    public Object upload_skill_from_github(GitHubTree tree, String skillsDir, String token) {
        return uploadSkillFromGithubResult(tree, skillsDir, token);
    }

    private Object uploadSkillFromGithubResult(GitHubTree tree, String skillsDir, String token) {
        GitHubSkillRepository adapter = adapter(tree, token);
        GitHubSkillRepository.Selection result = adapter.resolve();
        BaseFsOperation fs = getFsOperation();
        if (fs == null && !result.blobs.isEmpty()) {
            return "sys_operation is not available";
        }
        Path baseDir = skillsDir == null || skillsDir.isBlank() ? Path.of("") : Path.of(skillsDir);
        try {
            Files.createDirectories(baseDir);
            baseDir = baseDir.toRealPath();
        } catch (IOException e) {
            throw new GitHubError("Failed to resolve local skills directory: " + baseDir, e);
        }
        Map<Path, byte[]> verified = downloadVerifiedFiles(adapter, result);
        for (Map.Entry<Path, byte[]> file : verified.entrySet()) {
            writeVerifiedFile(fs, baseDir, file.getKey(), file.getValue());
        }
        return result.ids.keySet().stream().map(Path::of).toList();
    }

    private static Map<Path, byte[]> downloadVerifiedFiles(GitHubSkillRepository adapter,
            GitHubSkillRepository.Selection selection) {
        // Verify the complete selection before writing into a caller-owned scan root.
        Map<Path, byte[]> verified = new LinkedHashMap<>();
        long total = 0L;
        for (GitHubSkillRepository.Blob blob : selection.blobs) {
            byte[] data = adapter.readBlob(selection, blob);
            total += data.length;
            if (total > 100L * 1024 * 1024 || verified.size() >= 10000) {
                throw new GitHubError("Remote skill download limit exceeded");
            }
            verified.put(blob.relative(), data);
        }
        return verified;
    }

    private static void writeVerifiedFile(BaseFsOperation fs, Path baseDir, Path relativePath, byte[] content) {
        Path fullPath;
        try {
            fullPath = resolveSafeTarget(baseDir, relativePath.toString());
        } catch (IOException e) {
            throw new GitHubError("Failed to resolve safe target for " + relativePath, e);
        }
        try {
            var written = fs.writeFile(
                    fullPath.toString(),
                    content,
                    BaseFsOperation.FileMode.BYTES,
                    true,
                    false,
                    false,
                    true,
                    "644",
                    StandardCharsets.UTF_8.name(),
                    null
            ).toCompletableFuture().join();
            if (written == null || written.getCode() != 0) {
                throw new GitHubError("Failed to write verified skill file " + fullPath);
            }
        } catch (CompletionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            throw new GitHubError("failed to write " + fullPath, cause);
        }
    }

    /**
     * Resolves a download target within a trusted skills base directory.
     *
     * @param baseDir trusted skills root
     * @param relativePath relative path from the remote repository
     * @return safe target path within {@code baseDir}
     * @throws IOException if parent directories cannot be created
     * @throws SecurityException if the path escapes the base directory
     */
    static Path resolveSafeTarget(Path baseDir, String relativePath) throws IOException {
        if (baseDir == null || relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("Skill base directory and relative path must not be blank.");
        }

        Path realBaseDir = baseDir.toRealPath();
        Path requestedPath = Path.of(relativePath);
        if (requestedPath.isAbsolute()) {
            throw new SecurityException("Remote skill path must be relative: " + relativePath);
        }
        for (Path segment : requestedPath) {
            if ("..".equals(segment.toString())) {
                throw new SecurityException("Remote skill path must not contain '..': " + relativePath);
            }
        }

        Path target = realBaseDir.resolve(requestedPath).normalize();
        if (!target.startsWith(realBaseDir)) {
            throw new SecurityException("Remote skill path is outside the skills directory: " + relativePath);
        }

        Path parent = target.getParent();
        if (parent == null) {
            throw new SecurityException("Remote skill path has no parent: " + relativePath);
        }
        Path existingAncestor = parent;
        while (existingAncestor != null && !Files.exists(existingAncestor, LinkOption.NOFOLLOW_LINKS)) {
            existingAncestor = existingAncestor.getParent();
        }
        if (existingAncestor == null || !existingAncestor.toRealPath().startsWith(realBaseDir)) {
            throw new SecurityException("Remote skill path is outside the skills directory: " + relativePath);
        }

        Files.createDirectories(parent);
        Path realParent = parent.toRealPath();
        if (!realParent.startsWith(realBaseDir)) {
            throw new SecurityException("Remote skill path is outside the skills directory: " + relativePath);
        }

        Path safeTarget = realParent.resolve(target.getFileName()).normalize();
        if (Files.exists(safeTarget, LinkOption.NOFOLLOW_LINKS)) {
            Path realTarget = safeTarget.toRealPath();
            if (!realTarget.startsWith(realBaseDir)) {
                throw new SecurityException("Remote skill path is outside the skills directory: " + relativePath);
            }
            return realTarget;
        }
        return safeTarget;
    }

    private BaseFsOperation getFsOperation() {
        if (sysOperationId == null || sysOperationId.isBlank()) {
            return null;
        }
        return fsResolver.apply(sysOperationId);
    }

    private GitHubSkillRepository adapter(GitHubTree tree, String token) {
        return new GitHubSkillRepository(tree, SKILLS_DIR, () -> token, this);
    }

    JsonNode query(GitHubTree tree, String endpoint, String ref, String token, boolean isRecursive) {
        String url = githubApi + "/repos/" + encodePathPart(tree.getRepoOwner()) + "/"
                + encodePathPart(tree.getRepoName()) + "/" + endpoint + encodePathPart(ref);
        return readGitHubJson(url, token, isRecursive ? Map.of("recursive", "1") : Map.of());
    }

    private JsonNode readGitHubJson(String url, String token, Map<String, String> params) {
        String fullUrl = url + buildQuery(params);
        HttpResult response = sendGet(fullUrl, token, ACCEPT_GITHUB_JSON);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new GitHubError.PublicDiagnostic("HTTP " + response.statusCode() + " resolving GitHub metadata");
        }
        try {
            JsonNode data = JSON.readTree(response.body());
            if (data == null || !data.isObject()) {
                throw new GitHubError.PublicDiagnostic("Invalid GitHub metadata response");
            }
            if (data.has("message")) {
                throw new GitHubError.PublicDiagnostic("GitHub returned an error response");
            }
            return data;
        } catch (IOException error) {
            throw new GitHubError.PublicDiagnostic("Invalid GitHub metadata response");
        }
    }

    private static byte[] downloadFileFromGithub(String githubApi,
                                                 HttpTransport transport,
                                                 GitHubTree tree,
                                                 String filePath,
                                                 String token) {
        String url = normalizeEndpoint(githubApi) + "/repos/" + encodePathPart(tree.getRepoOwner()) + "/"
                + encodePathPart(tree.getRepoName()) + "/contents/" + encodePath(filePath)
                + buildQuery(Map.of("ref", tree.getTreeRef()));
        HttpResult response = sendGet(transport, url, token, ACCEPT_GITHUB_RAW);
        if (response.statusCode() != 200) {
            throw new GitHubError.PublicDiagnostic("HTTP " + response.statusCode() + " downloading GitHub skill file");
        }
        return response.body();
    }

    private HttpResult sendGet(String url, String token, String accept) {
        return sendGet(transport, url, token, accept);
    }

    private static HttpResult sendGet(HttpTransport transport, String url, String token, String accept) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", accept);
        if (token != null && !token.isBlank()) {
            headers.put("Authorization", "Bearer " + token);
        }
        try {
            return transport.get(url, headers);
        } catch (IOException error) {
            throw new GitHubError.PublicDiagnostic("GitHub API request failed");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new GitHubError.PublicDiagnostic("GitHub API request interrupted");
        }
    }

    private static BaseFsOperation resolveFsOperation(String sysOperationId) {
        try {
            Class<?> runnerType = Class.forName("com.openjiuwen.core.runner.Runner");
            Object resourceMgr = runnerType.getMethod("resourceMgr").invoke(null);
            Object sysOperation = resourceMgr.getClass()
                    .getMethod("getSysOperation", String.class)
                    .invoke(resourceMgr, sysOperationId);
            if (sysOperation == null) {
                return null;
            }
            Method fsMethod = sysOperation.getClass().getMethod("fs");
            Object fs = fsMethod.invoke(sysOperation);
            return fs instanceof BaseFsOperation operation ? operation : null;
        } catch (ReflectiveOperationException error) {
            throw new GitHubError("failed to resolve sys_operation " + sysOperationId, error);
        }
    }

    private static String normalizeEndpoint(String endpoint) {
        String resolved = endpoint == null || endpoint.isBlank() ? GITHUB_API : endpoint;
        while (resolved.endsWith("/")) {
            resolved = resolved.substring(0, resolved.length() - 1);
        }
        return resolved;
    }

    private static String buildQuery(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        StringBuilder query = new StringBuilder("?");
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                query.append('&');
            }
            first = false;
            query.append(encodeQueryPart(entry.getKey()));
            query.append('=');
            query.append(encodeQueryPart(entry.getValue()));
        }
        return query.toString();
    }

    private static String encodePath(String path) {
        String[] segments = path.replace('\\', '/').split("/");
        List<String> encoded = new ArrayList<>();
        for (String segment : segments) {
            if (!segment.isEmpty()) {
                encoded.add(encodePathPart(segment));
            }
        }
        return String.join("/", encoded);
    }

    private static String encodePathPart(String value) {
        return encodeQueryPart(value).replace("+", "%20");
    }

    private static String encodeQueryPart(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    interface HttpTransport {
        HttpResult get(String url, Map<String, String> headers) throws IOException, InterruptedException;
    }

    record HttpResult(int statusCode, byte[] body) {
        HttpResult(int statusCode, String body) {
            this(statusCode, body.getBytes(StandardCharsets.UTF_8));
        }
    }

    public record GitHubBlob(String path) {
    }

    public record SkillFile(String path, Path relativePath) {
    }

    public record SearchResult(List<SkillFile> files, List<Path> skillPaths) {
        public SearchResult {
            files = List.copyOf(files);
            skillPaths = List.copyOf(skillPaths);
        }
    }

    private record JavaHttpTransport(HttpClient httpClient) implements HttpTransport {
        @Override
        public HttpResult get(String url, Map<String, String> headers) throws IOException, InterruptedException {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(60)).GET();
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                builder.header(entry.getKey(), entry.getValue());
            }
            HttpResponse<java.io.InputStream> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                int limit = ACCEPT_GITHUB_RAW.equals(headers.get("Accept"))
                        ? CandidateFiles.MAX_FILE_BYTES : 16 * 1024 * 1024;
                byte[] body = input.readNBytes(limit + 1);
                if (body.length > limit) {
                    throw new IOException("GitHub response exceeds size limit");
                }
                return new HttpResult(response.statusCode(), body);
            }
        }
    }

    /**
     * Lazily initialized holder for the process-wide GitHub client.
     *
     * <p>The holder idiom keeps construction lazy and thread safe without synchronization. The
     * client carries no client-level credential or session state, so one instance can serve every
     * caller.</p>
     *
     * @since 0.1.19
     */
    private static final class SharedHttpClientHolder {
        private static final HttpClient CLIENT = HttpClient.newHttpClient();

        private SharedHttpClientHolder() {
        }
    }
}

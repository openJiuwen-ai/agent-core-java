/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.OperationMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Confirms the files exposed by skill tools are available with identical bytes on the execution filesystem.
 *
 * @since 0.1.19
 */
public final class SkillExecutionPaths {
    private SkillExecutionPaths() {
    }

    static java.util.Map<Path, String> install(SkillSandboxTarget target, Iterable<PreparedSkill> skills)
            throws IOException {
        BaseFsOperation fs = target.operation().fs();
        if (fs == null || fs.getMode() != OperationMode.SANDBOX) {
            throw new IOException("Missing authorized sandbox filesystem for " + target.instanceId());
        }
        var paths = new java.util.LinkedHashMap<Path, String>();
        String batch = "install-" + java.util.UUID.randomUUID();
        for (PreparedSkill skill : skills) {
            Path host = skill.directory().toRealPath();
            String destination;
            if (target.mountedHostRoot() == null) {
                destination = target.resolve(batch + "/" + skill.name());
            } else {
                Path mount = target.mountedHostRoot().toRealPath();
                if (!host.startsWith(mount)) {
                    throw new IOException("Skill outside configured host mount: " + host);
                }
                destination = host.equals(mount) ? target.targetRoot()
                        : target.resolve(mount.relativize(host).toString().replace('\\', '/'));
            }
            installDirectory(fs, skill, destination, target.mountedHostRoot() == null);
            paths.put(skill.directory(), destination);
        }
        return java.util.Map.copyOf(paths);
    }

    private static void installDirectory(BaseFsOperation fs, PreparedSkill skill, String destination,
            boolean shouldUpload) throws IOException {
        var expected = new java.util.LinkedHashMap<String, Path>();
        try (var entries = Files.walk(skill.directory())) {
            for (Path entry : entries.toList()) {
                if (Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!Files.isRegularFile(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unsupported skill entry " + entry);
                }
                String relative = skill.directory().relativize(entry).toString().replace('\\', '/');
                String path = (destination.endsWith("/") ? destination : destination + "/") + relative;
                expected.put(path, entry);
                if (shouldUpload) {
                    var result = await(fs.writeFile(path, Files.readAllBytes(entry), BaseFsOperation.FileMode.BYTES,
                            false, false, false, true, skill.executableFiles().contains(relative) ? "755" : "644",
                            null, null), "write", path);
                    if (result == null || result.getCode() != 0) {
                        throw new IOException("Sandbox write failed: " + path);
                    }
                }
            }
        }
        var listing = await(fs.listFiles(destination, true, null, BaseFsOperation.SortBy.NAME, false, null, null),
                "list", destination);
        if (listing == null || listing.getCode() != 0 || listing.getData() == null
                || listing.getData().getListItems() == null) {
            throw new IOException("Cannot list sandbox skill: " + destination);
        }
        var found = new java.util.HashSet<String>();
        for (var item : listing.getData().getListItems()) {
            if (!item.isDirectory()) {
                found.add(item.getPath());
            }
        }
        if (!expected.keySet().equals(found)) {
            throw new IOException("Sandbox file inventory differs: " + destination);
        }
        for (var entry : expected.entrySet()) {
            var result = await(fs.readFile(entry.getKey(), BaseFsOperation.FileMode.BYTES, null, null, null, null,
                    BaseFsOperation.DEFAULT_READ_CHUNK_SIZE, null), "read", entry.getKey());
            if (result == null || result.getCode() != 0 || result.getData() == null
                    || !matches(result.getData().getContent(), Files.readAllBytes(entry.getValue()))) {
                throw new IOException("Sandbox content differs: " + entry.getKey());
            }
        }
    }

    private static <T> T await(CompletableFuture<T> operation, String action, String path) throws IOException {
        try {
            return operation.join();
        } catch (CompletionException failure) {
            throw new IOException("Sandbox " + action + " failed: " + path, failure.getCause());
        } catch (CancellationException cancelled) {
            throw new IOException("Sandbox " + action + " cancelled: " + path, cancelled);
        }
    }

    private static boolean matches(Object content, byte[] expected) {
        if (content instanceof byte[] bytes) {
            return Arrays.equals(bytes, expected);
        }

        // The JSON gateway represents binary content as base64.
        return content instanceof String encoded && Base64.getEncoder().encodeToString(expected).equals(encoded);
    }
}

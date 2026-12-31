/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListDirsResult;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.SearchFilesResult;
import com.openjiuwen.core.sysop.result.WriteFileResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Routes harness filesystem tools through a sandbox {@link SysOperation}.
 */
final class SandboxFilesystemAccess {
    private SandboxFilesystemAccess() {
    }

    static BaseFsOperation requireFs(SysOperation target) {
        BaseFsOperation fs = target == null ? null : target.fs();
        if (fs == null || fs.getMode() != OperationMode.SANDBOX) {
            throw new IllegalStateException("Sandbox filesystem is unavailable");
        }
        return fs;
    }

    static String readText(BaseFsOperation fs, String path) {
        ReadFileResult result = fs.readFile(
                path,
                BaseFsOperation.FileMode.TEXT,
                null,
                null,
                null,
                null,
                0,
                null
        ).join();
        if (!succeeded(result) || result.getData() == null || result.getData().getContent() == null) {
            throw new IllegalStateException(failureMessage(result, "Sandbox read failed: " + path));
        }
        return String.valueOf(result.getData().getContent());
    }

    static WriteFileResult writeText(BaseFsOperation fs, String path, String content) {
        return fs.writeFile(
                path,
                content,
                BaseFsOperation.FileMode.TEXT,
                false,
                false,
                false,
                true,
                null,
                StandardCharsets.UTF_8.name(),
                null
        ).join();
    }

    static List<String> search(BaseFsOperation fs, String path, String pattern) {
        SearchFilesResult result = fs.searchFiles(path, pattern, null).join();
        if (!succeeded(result)) {
            throw new IllegalStateException(failureMessage(result, "Sandbox glob failed: " + pattern));
        }
        List<FileSystemItem> items = result.getData() == null || result.getData().getMatchingFiles() == null
                ? List.of()
                : result.getData().getMatchingFiles();
        return items.stream()
                .map(SandboxFilesystemAccess::itemPath)
                .filter(value -> !value.isBlank())
                .sorted()
                .toList();
    }

    static List<Map<String, Object>> listEntries(BaseFsOperation fs, String path) {
        ListFilesResult files = fs.listFiles(path, false, null, BaseFsOperation.SortBy.NAME, false, null, null)
                .join();
        ListDirsResult dirs = fs.listDirectories(path, false, null, BaseFsOperation.SortBy.NAME, false, null)
                .join();
        if (!succeeded(files)) {
            throw new IllegalStateException(failureMessage(files, "Sandbox list files failed: " + path));
        }
        if (!succeeded(dirs)) {
            throw new IllegalStateException(failureMessage(dirs, "Sandbox list directories failed: " + path));
        }
        List<Map<String, Object>> entries = new ArrayList<>();
        addEntries(entries, files.getData() == null ? null : files.getData().getListItems(), false);
        addEntries(entries, dirs.getData() == null ? null : dirs.getData().getListItems(), true);
        entries.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));
        return entries;
    }

    static List<String> grep(BaseFsOperation fs, String path, Pattern pattern) {
        ListFilesResult files = fs.listFiles(path, true, null, BaseFsOperation.SortBy.NAME, false, null, null)
                .join();
        if (!succeeded(files)) {
            throw new IllegalStateException(failureMessage(files, "Sandbox grep failed: " + path));
        }
        List<FileSystemItem> items = files.getData() == null || files.getData().getListItems() == null
                ? List.of()
                : files.getData().getListItems();
        List<String> matches = new ArrayList<>();
        for (FileSystemItem item : items) {
            if (item == null || item.isDirectory()) {
                continue;
            }
            String filePath = itemPath(item);
            if (filePath.isBlank()) {
                continue;
            }
            if (contains(fs, filePath, pattern)) {
                matches.add(filePath);
            }
        }
        matches.sort(String::compareTo);
        return matches;
    }

    static String sandboxPath(String requested) {
        return requested == null || requested.isBlank() ? "." : requested;
    }

    private static boolean contains(BaseFsOperation fs, String path, Pattern pattern) {
        ReadFileResult result = fs.readFile(
                path,
                BaseFsOperation.FileMode.TEXT,
                null,
                null,
                null,
                null,
                0,
                null
        ).join();
        if (result == null) {
            throw new IllegalStateException("Sandbox grep failed: " + path);
        }
        if (!succeeded(result)) {
            if (isSkippableFileReadFailure(result)) {
                return false;
            }
            throw new IllegalStateException(failureMessage(result, "Sandbox grep failed: " + path));
        }
        if (result.getData() == null || result.getData().getContent() == null) {
            return false;
        }
        return pattern.matcher(String.valueOf(result.getData().getContent())).find();
    }

    private static boolean isSkippableFileReadFailure(ReadFileResult result) {
        if (result.getCode() == StatusCode.SYS_OPERATION_SANDBOX_GATEWAY_ERROR.code()) {
            return false;
        }
        String message = result.getMessage() == null ? "" : result.getMessage().toLowerCase(Locale.ROOT);
        if (isSandboxServiceFailure(message)) {
            return false;
        }
        return isPathOrContentFailure(message);
    }

    private static boolean isSandboxServiceFailure(String message) {
        return containsAny(message,
                "sandbox service",
                "sandbox operation failed",
                "sandbox gateway",
                "sandbox invoke failed",
                "sandbox does not exist",
                "sandbox not found",
                "connection failed",
                "connection refused",
                "timed out",
                "read timeout",
                "connect timeout",
                "connection timeout",
                "unauthorized",
                "authentication failed",
                "session expired",
                "no route to host",
                "unknown host");
    }

    private static boolean isPathOrContentFailure(String message) {
        return containsAny(message,
                "file not found",
                "no such file",
                "file does not exist",
                "path does not exist",
                "is a directory",
                "not a directory",
                "not a file",
                "not a regular file",
                "permission denied",
                "access denied",
                "access is denied",
                "unsupported encoding",
                "invalid encoding",
                "charset error",
                "malformed input",
                "unmappable character");
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) {
            if (value.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static void addEntries(List<Map<String, Object>> entries, List<FileSystemItem> items, boolean isDirectory) {
        if (items == null) {
            return;
        }
        for (FileSystemItem item : items) {
            if (item == null) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            String path = itemPath(item);
            String name = item.getName() == null || item.getName().isBlank() ? path : item.getName();
            entry.put("name", name);
            entry.put("path", path);
            entry.put("is_dir", isDirectory || item.isDirectory());
            entries.add(entry);
        }
    }

    private static String itemPath(FileSystemItem item) {
        if (item.getPath() != null && !item.getPath().isBlank()) {
            return item.getPath();
        }
        return item.getName() == null ? "" : item.getName();
    }

    private static boolean succeeded(com.openjiuwen.core.sysop.result.BaseResult<?> result) {
        return result != null && result.getCode() == StatusCode.SUCCESS.code();
    }

    private static String failureMessage(com.openjiuwen.core.sysop.result.BaseResult<?> result, String fallback) {
        if (result != null && result.getMessage() != null && !result.getMessage().isBlank()) {
            return result.getMessage();
        }
        return fallback;
    }
}

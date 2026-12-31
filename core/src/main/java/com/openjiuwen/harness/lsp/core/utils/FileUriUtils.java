/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.lsp.core.utils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Mirrors Python's {@code path_to_file_uri} and {@code file_uri_to_path} in
 * {@code openjiuwen/harness/lsp/core/utils/file_uri.py}.
 */
public final class FileUriUtils {
    private static final boolean WINDOWS = System.getProperty("os.name", "")
            .toLowerCase()
            .contains("win");

    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    private FileUriUtils() {
    }

    public static String pathToFileUri(String filePath) {
        Path absolute = Paths.get(filePath).toAbsolutePath().normalize();
        String posixPath = absolute.toString().replace('\\', '/');
        if (WINDOWS) {
            return "file:///" + encodePath(posixPath);
        }
        return "file://" + encodePath(posixPath);
    }

    public static String fileUriToPath(String uri) {
        if (uri == null || !uri.startsWith("file://")) {
            return uri;
        }

        String path = uri.substring(7);
        try {
            path = decodePath(path);
        } catch (IllegalArgumentException ignored) {
            // Keep the raw path when percent encoding is malformed.
        }

        if (WINDOWS) {
            if (path.length() >= 3 && path.charAt(0) == '/' && path.charAt(2) == ':') {
                path = path.substring(1);
            }
            path = path.replace('/', '\\');
            if (path.length() >= 2 && path.charAt(1) == ':') {
                path = Character.toUpperCase(path.charAt(0)) + path.substring(1);
            }
        }
        return path;
    }

    /**
     * Percent-encodes a path using RFC 3986 rules, preserving path separators and the
     * drive-letter colon on Windows.
     *
     * @param path the path to encode
     * @return the percent-encoded path
     */
    private static String encodePath(String path) {
        StringBuilder encoded = new StringBuilder(path.length() + 16);
        for (byte value : path.getBytes(StandardCharsets.UTF_8)) {
            int ch = value & 0xFF;
            if (isUnreserved(ch) || ch == '/' || ch == ':') {
                encoded.append((char) ch);
            } else {
                encoded.append('%');
                encoded.append(HEX_DIGITS[ch >>> 4]);
                encoded.append(HEX_DIGITS[ch & 0x0F]);
            }
        }
        return encoded.toString();
    }

    /**
     * Decodes percent escapes as UTF-8 bytes without applying HTML form semantics, so a
     * literal {@code '+'} in a URI path is preserved instead of turning into a space.
     *
     * @param path the percent-encoded path to decode
     * @return the decoded path
     * @throws IllegalArgumentException if a percent escape is incomplete or invalid
     */
    private static String decodePath(String path) {
        StringBuilder decoded = new StringBuilder(path.length());
        int index = 0;
        while (index < path.length()) {
            if (path.charAt(index) != '%') {
                decoded.append(path.charAt(index));
                index++;
                continue;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            while (index < path.length() && path.charAt(index) == '%') {
                if (index + 2 >= path.length()) {
                    throw new IllegalArgumentException("Incomplete percent escape");
                }
                int high = Character.digit(path.charAt(index + 1), 16);
                int low = Character.digit(path.charAt(index + 2), 16);
                if (high < 0 || low < 0) {
                    throw new IllegalArgumentException("Invalid percent escape");
                }
                bytes.write((high << 4) | low);
                index += 3;
            }
            decoded.append(bytes.toString(StandardCharsets.UTF_8));
        }
        return decoded.toString();
    }

    private static boolean isUnreserved(int ch) {
        return (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9')
                || ch == '-'
                || ch == '.'
                || ch == '_'
                || ch == '~';
    }
}

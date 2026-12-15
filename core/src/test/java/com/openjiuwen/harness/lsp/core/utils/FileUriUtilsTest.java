/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.lsp.core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.Test;

/**
 * Mirrors Python's URI/path conversion behavior in
 * {@code openjiuwen/harness/lsp/core/utils/file_uri.py}.
 */
class FileUriUtilsTest {

    @Test
    void testPathToFileUri() {
        String uri = FileUriUtils.pathToFileUri(".\\src\\main");
        String normalized = uri.replace('\\', '/');
        assertTrue(normalized.startsWith("file:///"));
    }

    @Test
    void testPathToFileUriEncodesReservedCharacters() {
        Path path = Paths.get(System.getProperty("java.io.tmpdir"), "dir with space", "c++", "a+b #100%.txt");

        String uri = FileUriUtils.pathToFileUri(path.toString());

        assertTrue(uri.startsWith("file:///"), uri);
        assertTrue(uri.endsWith("/dir%20with%20space/c%2B%2B/a%2Bb%20%23100%25.txt"), uri);
        assertFalse(uri.contains(" "), uri);
        assertFalse(uri.contains("#"), uri);
    }

    @Test
    void testPathToFileUriRoundTripWithReservedCharacters() {
        Path path = Paths.get(System.getProperty("java.io.tmpdir"), "lsp dir #1", "c++", "a+b 100%.txt");
        Path expected = path.toAbsolutePath().normalize();

        String uri = FileUriUtils.pathToFileUri(path.toString());

        assertEquals(expected.toString(), FileUriUtils.fileUriToPath(uri));
    }

    @Test
    void testFileUriToPathPreservesPlusInPath() {
        String actual = FileUriUtils.fileUriToPath("file:///tmp/c++/a+b.py");
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (windows) {
            assertEquals("\\tmp\\c++\\a+b.py", actual);
        } else {
            assertEquals("/tmp/c++/a+b.py", actual);
        }
    }

    @Test
    void testFileUriToPathDecodesPercentEncodedUnicodeAndReservedCharacters() {
        String actual = FileUriUtils.fileUriToPath("file:///tmp/%E4%B8%AD%E6%96%87/a%20b%23c%25.txt");
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (windows) {
            assertEquals("\\tmp\\中文\\a b#c%.txt", actual);
        } else {
            assertEquals("/tmp/中文/a b#c%.txt", actual);
        }
    }

    @Test
    void testFileUriToPathWindowsDriveNormalization() {
        String actual = FileUriUtils.fileUriToPath("file:///d%3A/work/repo.py");
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (windows) {
            assertEquals("D:\\work\\repo.py", actual);
        } else {
            // Non-Windows keeps the decoded URI path without drive-letter rewriting.
            assertEquals("/d:/work/repo.py", actual);
        }
    }

    @Test
    void testFileUriToPathPassThrough() {
        assertEquals("plain-text", FileUriUtils.fileUriToPath("plain-text"));
    }
}

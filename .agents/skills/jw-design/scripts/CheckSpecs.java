/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/*
 * Source conventions adapted from openJiuwen contributors, GitCode, 2026 (code repositories).
 * https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents
 * https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69
 */

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks the local specification index and its repository-relative Java paths with JDK 17.
 *
 * @since 2026-12-15
 */
public final class CheckSpecs {
    private static final Path SPECS = Path.of(".agents", "agent-docs", "specs");
    private static final Pattern INDEX_LINK = Pattern.compile("\\]\\(([^)]+/S_[^)]+\\.md)\\)");
    private static final Pattern JAVA_LINK = Pattern.compile("\\]\\(([^)]+\\.java)\\)");

    private CheckSpecs() {
        // All checks run through the command-line entry point.
    }

    /**
     * Validates the specification pages from the repository root.
     *
     * @param args unused command-line arguments
     * @throws IOException if the index or a specification cannot be read
     * @throws IllegalStateException if any specification checks fail
     */
    public static void main(String[] args) throws IOException {
        Set<String> indexed = new HashSet<>();
        var links = INDEX_LINK.matcher(Files.readString(SPECS.resolve("INDEX.md")));
        while (links.find()) {
            indexed.add(links.group(1));
        }

        List<Path> pages;
        try (var files = Files.walk(SPECS)) {
            pages = files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().matches("S_.+\\.md"))
                    .sorted().toList();
        }
        List<String> errors = new ArrayList<>();
        if (pages.isEmpty()) {
            errors.add("No specifications found under " + SPECS);
        }
        for (Path page : pages) {
            String name = SPECS.relativize(page).toString().replace('\\', '/');
            if (!indexed.remove(name)) {
                errors.add(page + " is missing from the index");
            }
            checkPage(page, errors);
        }
        indexed.stream().sorted().forEach(name -> errors.add("Stale index link to " + name));
        if (!errors.isEmpty()) {
            throw new IllegalStateException(String.join(System.lineSeparator(), errors));
        }
    }

    private static void checkPage(Path page, List<String> errors) throws IOException {
        String text = Files.readString(page).replace("\r\n", "\n");
        int end = text.indexOf("\n---\n");
        if (!text.startsWith("---\n") || end < 4) {
            errors.add(page + " needs a metadata header");
            return;
        }
        String header = text.substring(4, end);
        String id = page.getFileName().toString().replaceFirst("\\.md$", "");
        if (header.lines().noneMatch(("id: " + id)::equals)) {
            errors.add(page + " needs a matching id");
        }

        Set<Path> declared = new HashSet<>();
        header.lines().map(String::strip)
                .filter(line -> line.startsWith("- ") && line.endsWith(".java"))
                .forEach(line -> declared.add(Path.of(line.substring(2)).normalize()));
        if (declared.isEmpty()) {
            errors.add(page + " needs Java paths under files");
        }

        Set<Path> linked = new HashSet<>();
        var links = JAVA_LINK.matcher(text.substring(end));
        while (links.find()) {
            String target = links.group(1);
            if (!target.contains("://")) {
                linked.add(page.getParent().resolve(target).normalize());
            }
        }
        for (Path path : declared) {
            if (path.isAbsolute() || path.startsWith("..") || !Files.isRegularFile(path)) {
                errors.add(page + " declares an invalid Java path " + path);
            }
            if (!linked.remove(path)) {
                errors.add(page + " does not link to " + path);
            }
        }
        linked.forEach(path -> errors.add(page + " links to an undeclared path " + path));
    }
}

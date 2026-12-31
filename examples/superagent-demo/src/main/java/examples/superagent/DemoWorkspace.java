/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * The throw-away workspace the demo works in.
 *
 * <p>It holds a few text files for the two-tier scenario, {@code SlowJob.java},
 * a tiny Java program that prints its progress once a second, for the asynchronous
 * command scenarios, and the files of the security scenario: {@code config.txt}
 * carries fake secret-looking values the DLP scan must redact, and
 * {@code secrets/.env} names a credential path the Master's execution guard must
 * refuse before any file is read. The job runs with the JVM that runs the demo, so
 * the demo needs no shell and behaves the same on every platform.</p>
 */
final class DemoWorkspace implements AutoCloseable {

    /** Prints one progress line per second and exits with status 0. */
    private static final String SLOW_JOB_SOURCE = """
            public class SlowJob {
                public static void main(String[] args) throws Exception {
                    int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 3;
                    for (int second = 1; second <= seconds; second++) {
                        Thread.sleep(1000);
                        System.out.println("progress " + second + "/" + seconds);
                    }
                    System.out.println("finished after " + seconds + "s");
                }
            }
            """;

    /** Fake secret-looking values; the guard's DLP scan must redact them. */
    private static final String CONFIG_SOURCE = """
            # demo configuration with fake credentials for the DLP demo
            api_key = sk-demo-0123456789abcdef
            Authorization = Bearer demo-bearer-token-123456
            endpoint = https://demo.invalid/v1
            """;

    /** A credential path; the guard refuses it before the file is opened. */
    private static final String ENV_SOURCE = """
            # pretend credentials; the guard must never let this content through
            API_KEY=fake-not-a-real-secret
            """;

    private final Path root;

    private DemoWorkspace(Path root) {
        this.root = root;
    }

    /**
     * Create the workspace in a fresh temporary directory.
     *
     * @return the prepared workspace
     */
    static DemoWorkspace create() {
        try {
            Path root = Files.createTempDirectory("superagent-demo-");
            Path notes = root.resolve("notes");
            Files.createDirectories(notes);
            Files.writeString(notes.resolve("alpha.txt"), "alpha: the first note of the demo.\n",
                    StandardCharsets.UTF_8);
            Files.writeString(notes.resolve("beta.txt"), "beta: the second note, a little longer.\n",
                    StandardCharsets.UTF_8);
            Files.writeString(root.resolve("SlowJob.java"), SLOW_JOB_SOURCE, StandardCharsets.UTF_8);
            Files.writeString(root.resolve("config.txt"), CONFIG_SOURCE, StandardCharsets.UTF_8);
            Path secrets = root.resolve("secrets");
            Files.createDirectories(secrets);
            Files.writeString(secrets.resolve(".env"), ENV_SOURCE, StandardCharsets.UTF_8);
            return new DemoWorkspace(root);
        } catch (IOException error) {
            throw new UncheckedIOException("cannot prepare the demo workspace", error);
        }
    }

    /** @return absolute path of the workspace root */
    Path root() {
        return root;
    }

    /** @return absolute path of the background job program used by the command scenarios */
    Path slowJob() {
        return root.resolve("SlowJob.java");
    }

    /**
     * The {@code java} executable of the running JVM, used to launch {@link #slowJob()}.
     *
     * @return absolute path of the java launcher
     */
    static String javaCommand() {
        String executable = System.getProperty("os.name").toLowerCase().startsWith("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    @Override
    public void close() {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(DemoWorkspace::deleteQuietly);
        } catch (IOException error) {
            System.out.println("[demo] could not remove the workspace " + root + ": " + error.getMessage());
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // A locked state file must not fail the demo; the temporary directory is cleaned by the OS.
        }
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.verifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Evidence-based acceptance.
 *
 * <p>The verifier runs in its own session and workspace view. It never reads the
 * worker's context, so a worker cannot confirm its own work.</p>
 *
 * <p>Most checks are commands and file assertions and cost no model tokens.
 * {@link AcceptanceCheck.ManualCheck} is the only path that needs a human or a
 * model, and it returns {@code UNVERIFIABLE} until answered.</p>
 *
 * @since 0.1.17
 */
public final class Verifier {
    private final Path workspace;
    private final CommandRunner commandRunner;
    private final DiffSource diffSource;

    /**
     * Create a verifier.
     *
     * @param workspace canonical workspace root
     * @param commandRunner host-bound command runner; {@code null} makes command checks unverifiable
     * @param diffSource host-bound changed-path source; {@code null} makes diff checks unverifiable
     */
    public Verifier(Path workspace, CommandRunner commandRunner, DiffSource diffSource) {
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null")
                .toAbsolutePath().normalize();
        this.commandRunner = commandRunner;
        this.diffSource = diffSource;
    }

    /**
     * Verify a task.
     *
     * @param checks executable checks declared at dispatch time
     * @return acceptance outcome; never {@code null}
     */
    public VerificationResult verify(List<AcceptanceCheck> checks) {
        if (checks == null || checks.isEmpty()) {
            return new VerificationResult.Unverifiable("no executable acceptance checks declared");
        }
        List<String> evidence = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        boolean isUnverifiable = false;
        String unverifiableReason = null;

        for (AcceptanceCheck check : checks) {
            CheckOutcome outcome = run(check);
            switch (outcome.status()) {
                case PASS -> evidence.add("PASS " + check.description());
                case FAIL -> {
                    evidence.add("FAIL " + check.description() + ": " + outcome.detail());
                    if (check.isRequired()) {
                        missing.add(check.description() + ": " + outcome.detail());
                    }
                }
                case UNVERIFIABLE -> {
                    evidence.add("UNVERIFIABLE " + check.description() + ": " + outcome.detail());
                    isUnverifiable = true;
                    unverifiableReason = check.description() + ": " + outcome.detail();
                }
                default -> throw new IllegalStateException("unknown status " + outcome.status());
            }
        }
        if (!missing.isEmpty()) {
            return new VerificationResult.Reject(missing, evidence);
        }
        if (isUnverifiable) {
            return new VerificationResult.Unverifiable(unverifiableReason);
        }
        return new VerificationResult.Accept(evidence);
    }

    private CheckOutcome run(AcceptanceCheck check) {
        if (check instanceof AcceptanceCheck.CommandCheck commandCheck) {
            return runCommand(commandCheck);
        }
        if (check instanceof AcceptanceCheck.FileAssertion fileAssertion) {
            return runFileAssertion(fileAssertion);
        }
        if (check instanceof AcceptanceCheck.DiffScopeCheck diffCheck) {
            return runDiffScope(diffCheck);
        }
        if (check instanceof AcceptanceCheck.TestRunCheck testCheck) {
            return runTests(testCheck);
        }
        if (check instanceof AcceptanceCheck.ManualCheck manualCheck) {
            return CheckOutcome.unverifiable("manual question unanswered: " + manualCheck.question());
        }
        return CheckOutcome.unverifiable("unsupported check type " + check.getClass().getName());
    }

    private CheckOutcome runCommand(AcceptanceCheck.CommandCheck check) {
        if (commandRunner == null) {
            return CheckOutcome.unverifiable("command runner not bound");
        }
        CommandResult result = commandRunner.run(check.command(), workspace, check.timeout());
        if (result == null) {
            return CheckOutcome.unverifiable("command runner returned no result");
        }
        if (result.exitCode() == check.expectExitCode()) {
            return CheckOutcome.pass();
        }
        return CheckOutcome.fail("exit code " + result.exitCode() + ", expected " + check.expectExitCode()
                + tail(result.stderr()));
    }

    private CheckOutcome runFileAssertion(AcceptanceCheck.FileAssertion check) {
        Path target;
        try {
            target = resolveInsideWorkspace(check.path());
        } catch (IllegalArgumentException e) {
            return CheckOutcome.fail(e.getMessage());
        }
        boolean isPresent = Files.exists(target);
        return switch (check.kind()) {
            case EXISTS -> isPresent ? CheckOutcome.pass() : CheckOutcome.fail("file does not exist: " + check.path());
            case NOT_EXISTS -> isPresent ? CheckOutcome.fail("file exists: " + check.path()) : CheckOutcome.pass();
            case CONTAINS -> readText(target, check)
                    .map(text -> text.contains(nullToEmpty(check.value()))
                            ? CheckOutcome.pass()
                            : CheckOutcome.fail("content does not contain the expected text"))
                    .orElseGet(() -> CheckOutcome.fail("cannot read file " + check.path()));
            case NOT_CONTAINS -> readText(target, check)
                    .map(text -> text.contains(nullToEmpty(check.value()))
                            ? CheckOutcome.fail("content contains the forbidden text")
                            : CheckOutcome.pass())
                    .orElseGet(() -> CheckOutcome.fail("cannot read file " + check.path()));
            case MATCHES -> matches(target, check);
            case MIN_BYTES -> sizeInBytes(target, check);
        };
    }

    private CheckOutcome matches(Path target, AcceptanceCheck.FileAssertion check) {
        String patternText = nullToEmpty(check.value());
        Pattern pattern;
        try {
            pattern = Pattern.compile(patternText);
        } catch (PatternSyntaxException e) {
            return CheckOutcome.unverifiable("invalid regular expression: " + e.getDescription());
        }
        return readText(target, check)
                .map(text -> pattern.matcher(text).find()
                        ? CheckOutcome.pass()
                        : CheckOutcome.fail("content does not match the expected pattern"))
                .orElseGet(() -> CheckOutcome.fail("cannot read file " + check.path()));
    }

    private CheckOutcome sizeInBytes(Path target, AcceptanceCheck.FileAssertion check) {
        long minimum;
        try {
            minimum = Long.parseLong(nullToEmpty(check.value()).trim());
        } catch (NumberFormatException e) {
            return CheckOutcome.unverifiable("invalid byte count: " + check.value());
        }
        try {
            long actual = Files.size(target);
            return actual >= minimum
                    ? CheckOutcome.pass()
                    : CheckOutcome.fail("file has " + actual + " bytes, minimum is " + minimum);
        } catch (IOException e) {
            return CheckOutcome.fail("cannot read file size: " + e.getMessage());
        }
    }

    private CheckOutcome runDiffScope(AcceptanceCheck.DiffScopeCheck check) {
        if (diffSource == null) {
            return CheckOutcome.unverifiable("diff source not bound");
        }
        List<String> changed = diffSource.changedPaths(workspace);
        if (changed == null) {
            return CheckOutcome.unverifiable("diff source returned no result");
        }
        if (check.allowedPaths().isEmpty()) {
            return changed.isEmpty() ? CheckOutcome.pass() : CheckOutcome.fail("diff is not empty");
        }
        for (String path : changed) {
            Path candidate;
            try {
                candidate = resolveInsideWorkspace(path);
            } catch (IllegalArgumentException e) {
                return CheckOutcome.fail(e.getMessage());
            }
            if (!withinAny(candidate, check.allowedPaths())) {
                return CheckOutcome.fail("changed path outside allowed scope: " + path);
            }
        }
        return CheckOutcome.pass();
    }

    private CheckOutcome runTests(AcceptanceCheck.TestRunCheck check) {
        if (commandRunner == null) {
            return CheckOutcome.unverifiable("command runner not bound");
        }
        CommandResult result = commandRunner.run(check.command(), workspace, check.timeout());
        if (result == null) {
            return CheckOutcome.unverifiable("command runner returned no result");
        }
        // The adapter parses framework-specific output; the verifier only uses the exit code,
        // which is the stable cross-framework signal. A configured minimum at or below the
        // tolerance never fails, matching the original ratio comparison with 1e-9 tolerance.
        if (result.exitCode() != 0 && check.minPassRatio() > 1.0e-9d) {
            return CheckOutcome.fail("pass ratio 0.0 below minimum " + check.minPassRatio()
                    + tail(result.stderr()));
        }
        return CheckOutcome.pass();
    }

    private java.util.Optional<String> readText(Path target, AcceptanceCheck.FileAssertion check) {
        if (!Files.isRegularFile(target)) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.of(Files.readString(target, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    private Path resolveInsideWorkspace(String raw) {
        Path path = Path.of(raw);
        Path resolved = path.isAbsolute() ? path.normalize() : workspace.resolve(path).normalize();
        if (!resolved.startsWith(workspace)) {
            throw new IllegalArgumentException("path outside workspace: " + raw);
        }
        return resolved;
    }

    private boolean withinAny(Path candidate, List<String> allowedPaths) {
        for (String allowed : allowedPaths) {
            Path allowedPath = Path.of(allowed);
            Path resolved = allowedPath.isAbsolute()
                    ? allowedPath.normalize()
                    : workspace.resolve(allowedPath).normalize();
            if (candidate.startsWith(resolved)) {
                return true;
            }
        }
        return false;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String tail(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String trimmed = text.strip();
        if (trimmed.length() <= 400) {
            return "; stderr: " + trimmed;
        }
        return "; stderr: …" + trimmed.substring(trimmed.length() - 400);
    }

    /** Host-bound command execution used by checks. */
    public interface CommandRunner {
        /**
         * Run an argument list inside the workspace.
         *
         * @param command argument list
         * @param workDir working directory
         * @param timeout maximum duration
         * @return result; implementations must not return {@code null}
         */
        CommandResult run(List<String> command, Path workDir, Duration timeout);
    }

    /** Command result. */
    public record CommandResult(int exitCode, String stdout, String stderr) {
    }

    /** Host-bound source of changed paths for a workspace. */
    public interface DiffSource {
        /**
         * List changed paths relative to the workspace.
         *
         * @param workspace workspace root
         * @return changed paths
         */
        List<String> changedPaths(Path workspace);
    }

    private enum Status {
        PASS,
        FAIL,
        UNVERIFIABLE
    }

    private record CheckOutcome(Status status, String detail) {

        static CheckOutcome pass() {
            return new CheckOutcome(Status.PASS, "");
        }

        static CheckOutcome fail(String detail) {
            return new CheckOutcome(Status.FAIL, detail);
        }

        static CheckOutcome unverifiable(String detail) {
            return new CheckOutcome(Status.UNVERIFIABLE, detail);
        }
    }
}

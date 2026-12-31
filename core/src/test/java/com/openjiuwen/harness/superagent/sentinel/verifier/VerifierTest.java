/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.verifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VerifierTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @TempDir
    Path workspace;

    @Test
    void noExecutableChecksAreUnverifiable() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(null);

        assertThat(result).isInstanceOf(VerificationResult.Unverifiable.class);
        assertThat(((VerificationResult.Unverifiable) result).reason())
                .contains("no executable acceptance checks");
        assertThat(verifier.verify(List.of())).isInstanceOf(VerificationResult.Unverifiable.class);
    }

    @Test
    void passingCommandCheckIsAccepted() {
        Verifier verifier = new Verifier(workspace, runner(0, ""), null);

        VerificationResult result = verifier.verify(List.of(command("maven runs", 0, true)));

        assertThat(result.accepted()).isTrue();
        assertThat(((VerificationResult.Accept) result).evidence()).containsExactly("PASS maven runs");
    }

    @Test
    void failingRequiredCommandCheckIsRejectedWithStderr() {
        Verifier verifier = new Verifier(workspace, runner(2, "compilation exploded"), null);

        VerificationResult result = verifier.verify(List.of(command("maven runs", 0, true)));

        assertThat(result.accepted()).isFalse();
        VerificationResult.Reject reject = (VerificationResult.Reject) result;
        assertThat(reject.missing()).hasSize(1);
        assertThat(reject.missing().get(0))
                .contains("maven runs")
                .contains("exit code 2")
                .contains("expected 0")
                .contains("stderr: compilation exploded");
        assertThat(reject.evidence()).hasSize(1);
        assertThat(reject.evidence().get(0)).startsWith("FAIL maven runs");
    }

    @Test
    void optionalCheckFailureIsReportedButDoesNotReject() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(
                file("missing.txt", AcceptanceCheck.AssertionKind.EXISTS, null, false)));

        assertThat(result.accepted()).isTrue();
        assertThat(((VerificationResult.Accept) result).evidence()).hasSize(1);
        assertThat(((VerificationResult.Accept) result).evidence().get(0))
                .startsWith("FAIL EXISTS missing.txt")
                .contains("file does not exist");
    }

    @Test
    void requiredAndOptionalFailuresAreBothKeptInEvidence() {
        Verifier verifier = new Verifier(workspace, runner(1, ""), null);

        VerificationResult result = verifier.verify(List.of(
                command("unit tests", 0, true),
                file("missing.txt", AcceptanceCheck.AssertionKind.EXISTS, null, false)));

        VerificationResult.Reject reject = (VerificationResult.Reject) result;
        assertThat(reject.missing()).hasSize(1);
        assertThat(reject.missing().get(0)).contains("unit tests");
        assertThat(reject.evidence()).hasSize(2);
        assertThat(reject.evidence().get(0)).contains("unit tests");
        assertThat(reject.evidence().get(1)).contains("missing.txt");
    }

    @Test
    void unboundCommandRunnerMakesCommandChecksUnverifiable() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(command("maven runs", 0, true)));

        assertThat(result).isInstanceOf(VerificationResult.Unverifiable.class);
        assertThat(((VerificationResult.Unverifiable) result).reason()).contains("command runner not bound");
    }

    @Test
    void commandRunnerReturningNullIsUnverifiable() {
        Verifier verifier = new Verifier(workspace, (command, workDir, timeout) -> null, null);

        VerificationResult result = verifier.verify(List.of(command("maven runs", 0, true)));

        assertThat(result).isInstanceOf(VerificationResult.Unverifiable.class);
        assertThat(((VerificationResult.Unverifiable) result).reason()).contains("no result");
    }

    @Test
    void fileExistsAssertionPassesForAnExistingFileAndFailsWhenMissing() throws IOException {
        Files.writeString(workspace.resolve("present.txt"), "content", StandardCharsets.UTF_8);
        Verifier verifier = new Verifier(workspace, null, null);

        assertThat(verifier.verify(List.of(
                file("present.txt", AcceptanceCheck.AssertionKind.EXISTS, null, true))).accepted()).isTrue();

        VerificationResult missing = verifier.verify(List.of(
                file("absent.txt", AcceptanceCheck.AssertionKind.EXISTS, null, true)));
        assertThat(((VerificationResult.Reject) missing).missing().get(0))
                .contains("file does not exist: absent.txt");
    }

    @Test
    void fileNotExistsAssertionInvertsTheCheck() throws IOException {
        Files.writeString(workspace.resolve("present.txt"), "content", StandardCharsets.UTF_8);
        Verifier verifier = new Verifier(workspace, null, null);

        assertThat(verifier.verify(List.of(
                file("absent.txt", AcceptanceCheck.AssertionKind.NOT_EXISTS, null, true))).accepted()).isTrue();

        VerificationResult existing = verifier.verify(List.of(
                file("present.txt", AcceptanceCheck.AssertionKind.NOT_EXISTS, null, true)));
        assertThat(((VerificationResult.Reject) existing).missing().get(0)).contains("file exists: present.txt");
    }

    @Test
    void contentAssertionsCheckForPresenceAndAbsence() throws IOException {
        Files.writeString(workspace.resolve("report.md"), "hello world", StandardCharsets.UTF_8);
        Verifier verifier = new Verifier(workspace, null, null);

        assertThat(verifier.verify(List.of(file("report.md", AcceptanceCheck.AssertionKind.CONTAINS,
                "hello", true))).accepted()).isTrue();
        assertThat(verifier.verify(List.of(file("report.md", AcceptanceCheck.AssertionKind.NOT_CONTAINS,
                "absent", true))).accepted()).isTrue();

        VerificationResult missingText = verifier.verify(List.of(file("report.md",
                AcceptanceCheck.AssertionKind.CONTAINS, "absent", true)));
        assertThat(((VerificationResult.Reject) missingText).missing().get(0))
                .contains("does not contain the expected text");

        VerificationResult forbidden = verifier.verify(List.of(file("report.md",
                AcceptanceCheck.AssertionKind.NOT_CONTAINS, "hello", true)));
        assertThat(((VerificationResult.Reject) forbidden).missing().get(0))
                .contains("contains the forbidden text");
    }

    @Test
    void regexAssertionAcceptsMatchAndRejectsUnparsablePattern() throws IOException {
        Files.writeString(workspace.resolve("report.md"), "hello world", StandardCharsets.UTF_8);
        Verifier verifier = new Verifier(workspace, null, null);

        assertThat(verifier.verify(List.of(file("report.md", AcceptanceCheck.AssertionKind.MATCHES,
                "h.llo", true))).accepted()).isTrue();

        VerificationResult invalid = verifier.verify(List.of(file("report.md",
                AcceptanceCheck.AssertionKind.MATCHES, "[", true)));
        assertThat(invalid).isInstanceOf(VerificationResult.Unverifiable.class);
        assertThat(((VerificationResult.Unverifiable) invalid).reason())
                .contains("invalid regular expression");
    }

    @Test
    void minimumSizeAssertionUsesFileLength() throws IOException {
        Files.writeString(workspace.resolve("report.md"), "abcdef", StandardCharsets.UTF_8);
        Verifier verifier = new Verifier(workspace, null, null);

        assertThat(verifier.verify(List.of(file("report.md", AcceptanceCheck.AssertionKind.MIN_BYTES,
                "3", true))).accepted()).isTrue();

        VerificationResult tooSmall = verifier.verify(List.of(file("report.md",
                AcceptanceCheck.AssertionKind.MIN_BYTES, "10", true)));
        assertThat(((VerificationResult.Reject) tooSmall).missing().get(0))
                .contains("minimum is 10");

        VerificationResult invalid = verifier.verify(List.of(file("report.md",
                AcceptanceCheck.AssertionKind.MIN_BYTES, "a lot", true)));
        assertThat(invalid).isInstanceOf(VerificationResult.Unverifiable.class);
    }

    @Test
    void fileAssertionCannotEscapeTheWorkspace() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(
                file("../outside.txt", AcceptanceCheck.AssertionKind.EXISTS, null, true)));

        assertThat(((VerificationResult.Reject) result).missing().get(0)).contains("outside workspace");
    }

    @Test
    void contentAssertionOnMissingFileFails() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(
                file("absent.txt", AcceptanceCheck.AssertionKind.CONTAINS, "text", true)));

        assertThat(((VerificationResult.Reject) result).missing().get(0)).contains("cannot read file");
    }

    @Test
    void diffScopeAcceptsChangesInsideAllowedPaths() {
        Verifier verifier = new Verifier(workspace, null, paths -> List.of("src/Main.java"));

        VerificationResult result = verifier.verify(List.of(
                new AcceptanceCheck.DiffScopeCheck(List.of("src"), null, true)));

        assertThat(result.accepted()).isTrue();
    }

    @Test
    void diffScopeRejectsChangesOutsideAllowedPaths() {
        Verifier verifier = new Verifier(workspace, null, paths -> List.of("docs/readme.md"));

        VerificationResult result = verifier.verify(List.of(
                new AcceptanceCheck.DiffScopeCheck(List.of("src"), null, true)));

        assertThat(((VerificationResult.Reject) result).missing().get(0))
                .contains("outside allowed scope: docs/readme.md");
    }

    @Test
    void diffScopeWithoutAllowedPathsRequiresAnEmptyDiff() {
        Verifier emptyDiff = new Verifier(workspace, null, paths -> List.of());
        assertThat(emptyDiff.verify(List.of(new AcceptanceCheck.DiffScopeCheck(List.of(), null, true)))
                .accepted()).isTrue();

        Verifier changed = new Verifier(workspace, null, paths -> List.of("src/Main.java"));
        VerificationResult result = changed.verify(List.of(new AcceptanceCheck.DiffScopeCheck(List.of(),
                null, true)));
        assertThat(((VerificationResult.Reject) result).missing().get(0)).contains("diff is not empty");
    }

    @Test
    void unboundDiffSourceIsUnverifiable() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(
                new AcceptanceCheck.DiffScopeCheck(List.of("src"), null, true)));

        assertThat(result).isInstanceOf(VerificationResult.Unverifiable.class);
        assertThat(((VerificationResult.Unverifiable) result).reason()).contains("diff source not bound");
    }

    @Test
    void testRunCheckUsesTheExitCodeAsPassRatio() {
        Verifier passing = new Verifier(workspace, runner(0, ""), null);
        assertThat(passing.verify(List.of(testRun(1.0d))).accepted()).isTrue();

        Verifier failing = new Verifier(workspace, runner(1, "assertion failed"), null);
        VerificationResult result = failing.verify(List.of(testRun(0.5d)));
        assertThat(((VerificationResult.Reject) result).missing().get(0))
                .contains("pass ratio 0.0")
                .contains("below minimum 0.5");

        assertThat(failing.verify(List.of(testRun(0.0d))).accepted()).isTrue();
    }

    @Test
    void manualCheckIsUnverifiableUntilAnswered() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(
                new AcceptanceCheck.ManualCheck("is the UI usable?", null, true)));

        assertThat(result).isInstanceOf(VerificationResult.Unverifiable.class);
        assertThat(((VerificationResult.Unverifiable) result).reason())
                .contains("manual question unanswered")
                .contains("is the UI usable?");
    }

    @Test
    void requiredFailureOutranksUnverifiableChecks() {
        Verifier verifier = new Verifier(workspace, null, null);

        VerificationResult result = verifier.verify(List.of(
                file("absent.txt", AcceptanceCheck.AssertionKind.EXISTS, null, true),
                new AcceptanceCheck.ManualCheck("is the UI usable?", null, true)));

        assertThat(result).isInstanceOf(VerificationResult.Reject.class);
        VerificationResult.Reject reject = (VerificationResult.Reject) result;
        assertThat(reject.missing()).hasSize(1);
        assertThat(reject.evidence()).anyMatch(line -> line.startsWith("UNVERIFIABLE"));
    }

    private static AcceptanceCheck command(String description, int expectedExit, boolean required) {
        return new AcceptanceCheck.CommandCheck(List.of("check"), expectedExit, TIMEOUT, description, required);
    }

    private static AcceptanceCheck file(String path, AcceptanceCheck.AssertionKind kind, String value,
                                        boolean required) {
        return new AcceptanceCheck.FileAssertion(path, kind, value, null, required);
    }

    private static AcceptanceCheck testRun(double minPassRatio) {
        return new AcceptanceCheck.TestRunCheck(List.of("mvn", "test"), minPassRatio, TIMEOUT,
                "unit tests", true);
    }

    private static Verifier.CommandRunner runner(int exitCode, String stderr) {
        return (command, workDir, timeout) -> new Verifier.CommandResult(exitCode, "", stderr);
    }
}

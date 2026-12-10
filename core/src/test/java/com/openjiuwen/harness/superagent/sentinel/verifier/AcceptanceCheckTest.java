/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.verifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AcceptanceCheckTest {

    @ParameterizedTest
    @NullAndEmptySource
    void commandCheckRejectsMissingCommand(List<String> command) {
        assertThatThrownBy(() -> new AcceptanceCheck.CommandCheck(command, 0, Duration.ofSeconds(5), null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("command");
    }

    @Test
    void commandCheckDefaultsTimeoutAndDescription() {
        AcceptanceCheck.CommandCheck check = new AcceptanceCheck.CommandCheck(
                List.of("mvn", "-version"), 0, null, null, false);

        assertThat(check.timeout()).isEqualTo(Duration.ofMinutes(2));
        assertThat(check.description()).isEqualTo("mvn -version");
        assertThat(check.isRequired()).isFalse();
        assertThat(check.expectExitCode()).isZero();
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L})
    void commandCheckRejectsNonPositiveTimeout(long millis) {
        assertThatThrownBy(() -> new AcceptanceCheck.CommandCheck(List.of("true"), 0,
                Duration.ofMillis(millis), null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
    }

    @Test
    void requiredCommandFactoryMarksTheCheckRequired() {
        AcceptanceCheck.CommandCheck check = AcceptanceCheck.CommandCheck.required(
                List.of("mvn", "test"), 0, Duration.ofMinutes(5), "tests pass");

        assertThat(check.isRequired()).isTrue();
        assertThat(check.description()).isEqualTo("tests pass");
        assertThat(check.command()).containsExactly("mvn", "test");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void fileAssertionRejectsBlankPath(String path) {
        assertThatThrownBy(() -> new AcceptanceCheck.FileAssertion(path,
                AcceptanceCheck.AssertionKind.EXISTS, null, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path");
    }

    @ParameterizedTest
    @ValueSource(strings = {"  "})
    void fileAssertionRejectsWhitespacePath(String path) {
        assertThatThrownBy(() -> new AcceptanceCheck.FileAssertion(path,
                AcceptanceCheck.AssertionKind.EXISTS, null, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path");
    }

    @Test
    void fileAssertionDefaultsKindToExistsAndBuildsDescription() {
        AcceptanceCheck.FileAssertion check = new AcceptanceCheck.FileAssertion(
                "src/Main.java", null, null, null, true);

        assertThat(check.kind()).isEqualTo(AcceptanceCheck.AssertionKind.EXISTS);
        assertThat(check.description()).isEqualTo("EXISTS src/Main.java");
    }

    @Test
    void diffScopeCheckDefaultsMissingPathsToEmptyAndBuildsDescription() {
        AcceptanceCheck.DiffScopeCheck check = new AcceptanceCheck.DiffScopeCheck(null, null, true);

        assertThat(check.allowedPaths()).isEmpty();
        assertThat(check.description()).isEqualTo("diff limited to []");
        assertThat(check.isRequired()).isTrue();
    }

    @Test
    void testRunCheckDefaultsRatioAndTimeout() {
        AcceptanceCheck.TestRunCheck check = new AcceptanceCheck.TestRunCheck(
                List.of("mvn", "test"), null, null, null, true);

        assertThat(check.minPassRatio()).isEqualTo(1.0d);
        assertThat(check.timeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(check.description()).isEqualTo("tests: mvn test");
    }

    @ParameterizedTest
    @ValueSource(doubles = {-0.1d, 1.1d, Double.NaN})
    void testRunCheckRejectsRatioOutsideUnitInterval(double ratio) {
        assertThatThrownBy(() -> new AcceptanceCheck.TestRunCheck(List.of("mvn", "test"), ratio, null, null,
                true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("minPassRatio");
    }

    @Test
    void testRunCheckRejectsMissingCommand() {
        assertThatThrownBy(() -> new AcceptanceCheck.TestRunCheck(List.of(), 1.0d, null, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("command");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void manualCheckRejectsBlankQuestion(String question) {
        assertThatThrownBy(() -> new AcceptanceCheck.ManualCheck(question, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("question");
    }

    @ParameterizedTest
    @ValueSource(strings = {" "})
    void manualCheckRejectsWhitespaceQuestion(String question) {
        assertThatThrownBy(() -> new AcceptanceCheck.ManualCheck(question, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("question");
    }

    @Test
    void manualCheckBuildsDescriptionAndKeepsRequiredFlag() {
        AcceptanceCheck.ManualCheck check = new AcceptanceCheck.ManualCheck("is the UI usable?", null, false);

        assertThat(check.description()).isEqualTo("manual: is the UI usable?");
        assertThat(check.isRequired()).isFalse();
    }

    @Test
    void assertionKindsCoverTheSupportedFileChecks() {
        assertThat(AcceptanceCheck.AssertionKind.values()).containsExactly(
                AcceptanceCheck.AssertionKind.EXISTS,
                AcceptanceCheck.AssertionKind.NOT_EXISTS,
                AcceptanceCheck.AssertionKind.CONTAINS,
                AcceptanceCheck.AssertionKind.NOT_CONTAINS,
                AcceptanceCheck.AssertionKind.MATCHES,
                AcceptanceCheck.AssertionKind.MIN_BYTES);
    }
}

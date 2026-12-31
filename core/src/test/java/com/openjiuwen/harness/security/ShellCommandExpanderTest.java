/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reads behind the guards of a command: where a command starts after its wrappers, and the command text a
 * shell is started with. The words are the words {@link ShellAst} splits, so each case runs the whole read from
 * the text as written.
 */
class ShellCommandExpanderTest {
    @Test
    void aPlainCommandStartsAtItsFirstWord() {
        assertThat(commandStart("rm -rf build")).isEqualTo(0);
        assertThat(commandStart("/bin/kill 1")).isEqualTo(0);
    }

    @Test
    void aWrapperIsSkipped() {
        assertThat(commandStart("sudo rm -rf build")).isEqualTo(1);
        assertThat(commandStart("/usr/bin/sudo.exe rm -rf build")).isEqualTo(1);
        assertThat(commandStart("nohup rm a")).isEqualTo(1);
        assertThat(commandStart("exec rm a")).isEqualTo(1);
        assertThat(commandStart("command rm a")).isEqualTo(1);
    }

    @Test
    void theValueOfAWrapperOptionIsNotTakenForTheCommand() {
        assertThat(commandStart("sudo -u root rm -rf build")).isEqualTo(3);
        assertThat(commandStart("sudo -g wheel rm a")).isEqualTo(3);
        assertThat(commandStart("sudo --prompt=pw rm a")).isEqualTo(2);
    }

    @Test
    void aDoubleDashEndsTheOptionsOfAWrapper() {
        assertThat(commandStart("sudo -- rm a")).isEqualTo(2);
        assertThat(commandStart("sudo --")).isEqualTo(ShellCommandExpander.NO_COMMAND);
    }

    @Test
    void aWrapperWithoutACommandStartsNowhere() {
        assertThat(commandStart("sudo")).isEqualTo(ShellCommandExpander.NO_COMMAND);
        assertThat(commandStart("sudo -u")).isEqualTo(ShellCommandExpander.NO_COMMAND);
        assertThat(commandStart("sudo -u root")).isEqualTo(ShellCommandExpander.NO_COMMAND);
        assertThat(commandStart("env")).isEqualTo(ShellCommandExpander.NO_COMMAND);
        assertThat(commandStart("env FOO=bar")).isEqualTo(ShellCommandExpander.NO_COMMAND);
    }

    @Test
    void aDurationBeforeTheCommandIsSkipped() {
        assertThat(commandStart("timeout 5 rm a")).isEqualTo(2);
        assertThat(commandStart("timeout --signal=KILL 5 rm a")).isEqualTo(3);
        assertThat(commandStart("timeout -s KILL 5 rm a")).isEqualTo(4);
        assertThat(commandStart("nice -n 10 rm a")).isEqualTo(3);
        assertThat(commandStart("nice rm a")).isEqualTo(1);
    }

    @Test
    void anAssignmentBeforeTheCommandIsSkipped() {
        assertThat(commandStart("env FOO=bar rm a")).isEqualTo(2);
        assertThat(commandStart("env A=1 B=2 rm a")).isEqualTo(3);
        // -u takes the name of the variable to unset as its value.
        assertThat(commandStart("env -u FOO rm a")).isEqualTo(3);
    }

    @Test
    void aWordThatOnlyLooksLikeAnAssignmentIsTheCommand() {
        // A word with a character no variable name can hold is not an assignment.
        assertThat(commandStart("env a.b=c rm a")).isEqualTo(1);
    }

    @Test
    void wrappersAreSkippedOneAfterTheOther() {
        assertThat(commandStart("sudo timeout 5 env FOO=bar rm a")).isEqualTo(5);
        assertThat(commandStart("sudo -u root nohup rm a")).isEqualTo(4);
    }

    @Test
    void aShellStartedWithACommandTextGivesThatText() {
        assertThat(innerText("bash -c \"rm -rf build\"").text()).isEqualTo("rm -rf build");
        assertThat(innerText("sh -c 'rm a'").text()).isEqualTo("rm a");
        assertThat(innerText("/bin/bash -c \"rm a; rm b\"").text()).isEqualTo("rm a; rm b");
        assertThat(innerText("bash -lc \"rm a\"").text()).isEqualTo("rm a");
        assertThat(innerText("bash -euo pipefail -c \"rm a\"").text()).isEqualTo("rm a");
        assertThat(innerText("bash -o pipefail -c \"rm a\"").text()).isEqualTo("rm a");
    }

    @Test
    void aShellStartedWithACommandTextIsFoundAfterItsWrappers() {
        assertThat(innerText("sudo bash -c \"rm a\"").text()).isEqualTo("rm a");
        assertThat(innerText("timeout 5 bash -c \"rm a\"").text()).isEqualTo("rm a");
    }

    @Test
    void aPowerShellStartedWithACommandTextGivesThatText() {
        assertThat(innerText("powershell -Command \"Remove-Item a\"").text()).isEqualTo("Remove-Item a");
        assertThat(innerText("powershell -c \"Remove-Item a\"").text()).isEqualTo("Remove-Item a");
        assertThat(innerText("pwsh -Command \"Remove-Item a\"").text()).isEqualTo("Remove-Item a");
        assertThat(innerText("powershell -NoProfile -Command \"Remove-Item a\"").text())
                .isEqualTo("Remove-Item a");
    }

    @Test
    void aShellThatReadsFromAFileCarriesNoText() {
        assertThat(innerText("bash script.sh").isShell()).isFalse();
        assertThat(innerText("bash").isShell()).isFalse();
        assertThat(innerText("bash -e script.sh").isShell()).isFalse();
        assertThat(innerText("powershell -File script.ps1").isShell()).isFalse();
        assertThat(innerText("rm -rf build").isShell()).isFalse();
    }

    @Test
    void aCommandThatIsNotAShellCarriesNoText() {
        assertThat(innerText("echo bash").isShell()).isFalse();
        assertThat(innerText("kill 1").isShell()).isFalse();
    }

    @Test
    void aCommandTextThatWasNotReadIsGivenAsSuch() {
        // The option names a text, but no word follows it.
        assertThat(innerText("bash -c").isReadable()).isFalse();
        // An encoded payload is a command text this read cannot open.
        assertThat(innerText("powershell -EncodedCommand cgBlAG0A").isReadable()).isFalse();
        // The option names a text, but no word follows it.
        assertThat(innerText("cmd /c").isReadable()).isFalse();
    }

    @Test
    void evalGivesItsArgumentsAsOneCommandText() {
        // The shell joins the arguments of eval before it parses them again.
        assertThat(innerText("eval \"rm -rf build\"").text()).isEqualTo("rm -rf build");
        assertThat(innerText("eval rm -rf build").text()).isEqualTo("rm -rf build");
        assertThat(innerText("eval \"rm\" -rf build").text()).isEqualTo("rm -rf build");
        assertThat(innerText("sudo eval \"rm a\"").text()).isEqualTo("rm a");
        // eval on its own runs an empty text, which removes nothing.
        assertThat(innerText("eval").isShell()).isFalse();
    }

    @Test
    void cmdGivesTheWordsAfterItsCommandOptionAsOneCommandText() {
        // cmd runs the whole command line that follows /c, separators included.
        assertThat(innerText("cmd /c \"del /s /q build\"").text()).isEqualTo("del /s /q build");
        assertThat(innerText("cmd /c del /s /q build").text()).isEqualTo("del /s /q build");
        assertThat(innerText("cmd /c \"echo a & del /q b\"").text()).isEqualTo("echo a & del /q b");
        assertThat(innerText("cmd /k \"del /q a\"").text()).isEqualTo("del /q a");
        assertThat(innerText("cmd /C \"del /q a\"").text()).isEqualTo("del /q a");
        assertThat(innerText("cmd.exe /c \"del /q a\"").text()).isEqualTo("del /q a");
        assertThat(innerText("cmd /q /c \"del /q a\"").text()).isEqualTo("del /q a");
    }

    @Test
    void cmdWithoutACommandOptionCarriesNoText() {
        assertThat(innerText("cmd").isShell()).isFalse();
        assertThat(innerText("cmd /q").isShell()).isFalse();
    }

    @Test
    void aCommandThatRunsACommandTextOfItsOwnIsToldApartFromTheOthers() {
        assertThat(carriesText("sh -c \"rm a\"")).isTrue();
        assertThat(carriesText("eval \"rm a\"")).isTrue();
        assertThat(carriesText("cmd /c \"del a\"")).isTrue();
        assertThat(carriesText("powershell -Command \"Remove-Item a\"")).isTrue();
        assertThat(carriesText("sudo bash -c \"rm a\"")).isTrue();
        assertThat(carriesText("echo \"sh -c \\\"rm a\\\"\"")).isFalse();
        assertThat(carriesText("rm -rf build")).isFalse();
    }

    private int commandStart(String command) {
        return ShellCommandExpander.commandStart(wordsOf(command));
    }

    private ShellCommandExpander.InnerText innerText(String command) {
        List<String> words = wordsOf(command);
        int start = ShellCommandExpander.commandStart(words);
        assertThat(start).as(command).isNotEqualTo(ShellCommandExpander.NO_COMMAND);
        return ShellCommandExpander.innerText(words, start);
    }

    private boolean carriesText(String command) {
        List<String> words = wordsOf(command);
        int start = ShellCommandExpander.commandStart(words);
        assertThat(start).as(command).isNotEqualTo(ShellCommandExpander.NO_COMMAND);
        return ShellCommandExpander.carriesText(words, start);
    }

    private List<String> wordsOf(String command) {
        ShellAstParseResult parsed = ShellAst.parseShellForPermission(command);
        assertThat(parsed.getKind()).as(command).isEqualTo("simple");
        assertThat(parsed.getSubcommands()).as(command).hasSize(1);
        return parsed.getSubcommands().get(0).getArgv();
    }
}

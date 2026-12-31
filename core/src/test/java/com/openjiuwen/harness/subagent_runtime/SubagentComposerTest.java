/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.eventbus.DefaultEventBus;
import com.openjiuwen.core.common.eventbus.EventBus;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.subagent_runtime.compose.SubagentComposer;
import com.openjiuwen.harness.subagent_runtime.compose.SubagentDisposeEvent;
import com.openjiuwen.harness.subagent_runtime.compose.SubagentRegisterEvent;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the roster composer: the two short circuits, preset marking, the dispose and register
 * contributions and their independence when a subscriber fails.
 */
class SubagentComposerTest {

    private static final String LANGUAGE = "cn";

    @TempDir
    Path manifestDir;

    // ---------------------------------------------------------------- fixtures

    private static SubAgentConfig spec(String name) {
        return SubAgentConfig.builder()
                .agentCard(new AgentCard(name, name, name + " description"))
                .systemPrompt("you are " + name)
                .build();
    }

    private static SubAgentConfig spec(String name, String origin) {
        SubAgentConfig spec = spec(name);
        spec.setOrigin(origin);
        return spec;
    }

    private static List<String> namesOf(List<Object> specs) {
        List<String> names = new ArrayList<>(specs.size());
        for (Object spec : specs) {
            names.add(SubagentTypeResolver.registeredSubagentName(spec));
        }
        return names;
    }

    private static List<Object> roster(Object... specs) {
        return new ArrayList<>(List.of(specs));
    }

    // ---------------------------------------------------------------- short circuits

    @Test
    void withoutABusTheRosterIsReturnedAsIs() {
        List<Object> specs = roster(spec("alpha"), spec("beta"));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(specs, null, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "beta"), namesOf(composed));
        assertNull(((SubAgentConfig) specs.get(0)).getOrigin(),
                "without a bus no spec is relabelled");
    }

    @Test
    void withoutSubscribersTheRosterIsReturnedAsIs() {
        EventBus bus = new DefaultEventBus();
        List<Object> specs = roster(spec("alpha"), spec("beta"));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(specs, bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "beta"), namesOf(composed));
    }

    @Test
    void anEmptyRosterComposesToAnEmptyRoster() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> event.addSpec(spec("gamma")));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(List.of(), bus, LANGUAGE, List.of());

        assertEquals(List.of("gamma"), namesOf(composed));
    }

    // ---------------------------------------------------------------- preset marking

    @Test
    void specsWithoutAnOriginAreMarkedAsPresets() {
        EventBus bus = new DefaultEventBus();
        SubAgentConfig alpha = spec("alpha");
        bus.subscribe(SubagentDisposeEvent.class, event -> {
            assertEquals(List.of("alpha"), event.presetNames, "the preset roster is offered for disposal");
            event.remove("alpha");
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(roster(alpha), bus, LANGUAGE, List.of());

        assertEquals(SubagentComposer.PRESET_ORIGIN, alpha.getOrigin());
        assertTrue(composed.isEmpty(), "the only preset was removed");
    }

    @Test
    void aSpecThatAlreadyDeclaresAnOriginKeepsIt() {
        EventBus bus = new DefaultEventBus();
        SubAgentConfig packaged = spec("packaged", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "my-pkg");
        bus.subscribe(SubagentDisposeEvent.class, event -> {
            assertTrue(event.presetNames.isEmpty(), "a packaged spec is not part of the preset roster");
            event.remove("packaged");
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(roster(packaged), bus, LANGUAGE, List.of());

        assertEquals(List.of("packaged"), namesOf(composed), "a packaged spec cannot be disposed");
        assertEquals(SubagentComposer.PACKAGE_ORIGIN_PREFIX + "my-pkg", packaged.getOrigin());
    }

    @Test
    void theLanguageIsHandedToBothEvents() {
        EventBus bus = new DefaultEventBus();
        List<String> seen = new ArrayList<>();
        bus.subscribe(SubagentDisposeEvent.class, event -> seen.add("dispose:" + event.language));
        bus.subscribe(SubagentRegisterEvent.class, event -> seen.add("register:" + event.language));

        SubagentComposer.composeSubagentSpecs(roster(spec("alpha")), bus, "en", List.of());

        assertEquals(List.of("dispose:en", "register:en"), seen);
    }

    // ---------------------------------------------------------------- dispose

    @Test
    void disposeRemovesOnlyThePresets() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentDisposeEvent.class, event -> {
            event.remove("alpha");
            event.remove("packaged");
            event.remove("reserved");
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha"), spec("beta"), spec("packaged", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg")),
                bus, LANGUAGE, List.of("reserved"));

        assertEquals(List.of("beta", "packaged"), namesOf(composed),
                "a non-preset removal is ignored, only the preset goes");
    }

    @Test
    void disposeRunsBeforeRegisterSoANameCanBeReused() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentDisposeEvent.class, event -> event.remove("alpha"));
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            assertEquals(List.of("beta"), event.occupiedNames,
                    "the disposed preset no longer occupies its name");
            event.addSpec(spec("alpha", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha"), spec("beta")), bus, LANGUAGE, List.of());

        assertEquals(List.of("beta", "alpha"), namesOf(composed), "the replacement takes the name after dispose");
        assertEquals(SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg",
                ((SubAgentConfig) composed.get(1)).getOrigin());
    }

    @Test
    void aDisposeSubscriberThatThrowsDoesNotStopTheRegisterEvent() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentDisposeEvent.class, event -> {
            event.remove("alpha");
            throw new IllegalStateException("dispose handler is broken");
        });
        bus.subscribe(SubagentRegisterEvent.class, event -> event.addSpec(spec("gamma")));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha"), spec("beta")), bus, LANGUAGE, List.of());

        assertEquals(List.of("beta", "gamma"), namesOf(composed),
                "a removal requested before the subscriber failed still stands, and the register applies");
    }

    // ---------------------------------------------------------------- register

    @Test
    void registerContributionsAreAppendedInDeclareOrder() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            event.addSpec(spec("gamma", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
            event.addSpec(spec("delta", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "gamma", "delta"), namesOf(composed));
    }

    @Test
    void aDuplicateRegistrationIsSkipped() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            event.addSpec(spec("alpha", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
            event.addSpec(spec("gamma", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "gamma"), namesOf(composed),
                "the duplicate alpha is skipped, gamma is kept");
        assertEquals(SubagentComposer.PRESET_ORIGIN, ((SubAgentConfig) composed.get(0)).getOrigin(),
                "the original preset stays in place");
    }

    @Test
    void aRegistrationCollidingWithAReservedNameIsSkipped() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            assertEquals(List.of("alpha", "general_purpose_agent"), event.occupiedNames,
                    "reserved names occupy their slot");
            event.addSpec(spec("general_purpose_agent", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
            event.addSpec(spec("gamma", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of("general_purpose_agent"));

        assertEquals(List.of("alpha", "gamma"), namesOf(composed));
        assertNotSame(List.of("general_purpose_agent"), namesOf(composed));
    }

    @Test
    void aContributionThatClaimsPresetOriginIsRelabelled() {
        EventBus bus = new DefaultEventBus();
        SubAgentConfig contributed = spec("gamma", SubagentComposer.PRESET_ORIGIN);
        bus.subscribe(SubagentRegisterEvent.class, event -> event.addSpec(contributed));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "gamma"), namesOf(composed));
        assertEquals(SubagentComposer.UNKNOWN_PACKAGE_ORIGIN, contributed.getOrigin(),
                "a contributed spec cannot claim to be a host preset");
    }

    @Test
    void aContributionWithoutANameIsSkipped() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            event.addSpec(SubAgentConfig.builder().build());
            event.addSpec(spec("gamma", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg"));
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "gamma"), namesOf(composed));
    }

    @Test
    void aRegisterSubscriberThatThrowsDoesNotStopTheDisposeEvent() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentDisposeEvent.class, event -> event.remove("alpha"));
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            event.addSpec(spec("gamma"));
            throw new IllegalStateException("register handler is broken");
        });

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha"), spec("beta")), bus, LANGUAGE, List.of());

        assertEquals(List.of("beta", "gamma"), namesOf(composed),
                "a contribution made before the subscriber failed is kept, and the disposal stands");
    }

    @Test
    void twoSubscribersContributeIndependently() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> event.addSpec(spec("gamma")));
        bus.subscribe(SubagentRegisterEvent.class, event -> {
            throw new NullPointerException("second subscriber is broken");
        });
        bus.subscribe(SubagentRegisterEvent.class, event ->
                event.addSpec(spec("delta", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg")));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "gamma", "delta"), namesOf(composed),
                "one broken subscriber must not stop the others");
    }

    // ---------------------------------------------------------------- invalid roster

    @Test
    void aRosterWithADuplicateNameIsKeptAsIs() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> event.addSpec(spec("gamma")));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha"), spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "alpha"), namesOf(composed),
                "an invalid initial roster is returned untouched");
    }

    @Test
    void aRosterWithAnUnnamedSpecIsKeptAsIs() {
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class, event -> event.addSpec(spec("gamma")));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha"), SubAgentConfig.builder().build()), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", ""), namesOf(composed),
                "an invalid initial roster is returned untouched, the contributor never runs");
        assertEquals(2, composed.size(), "the unnamed spec is still part of the roster");
    }

    // ---------------------------------------------------------------- equivalence

    @Test
    void twoIdenticalDeclarationsAreEqual() {
        assertTrue(SubagentComposer.sameSubagentDeclaration(spec("alpha"), spec("alpha")));
    }

    @Test
    void declarationsDifferingInTheirPromptAreNotEqual() {
        SubAgentConfig left = spec("alpha");
        SubAgentConfig right = spec("alpha");
        right.setSystemPrompt("a different prompt");

        assertFalse(SubagentComposer.sameSubagentDeclaration(left, right));
    }

    @Test
    void declarationsDifferingOnlyInTheirOriginAreStillEqualAfterComposition() {
        SubAgentConfig left = spec("alpha", SubagentComposer.PRESET_ORIGIN);
        SubAgentConfig right = spec("alpha", SubagentComposer.PACKAGE_ORIGIN_PREFIX + "pkg");

        // The origin is part of the declaration, so a relabelled spec is a different declaration.
        assertFalse(SubagentComposer.sameSubagentDeclaration(left, right));
        right.setOrigin(SubagentComposer.PRESET_ORIGIN);
        assertTrue(SubagentComposer.sameSubagentDeclaration(left, right));
    }

    @Test
    void aNullDeclarationMatchesNothingButItself() {
        assertTrue(SubagentComposer.sameSubagentDeclaration(null, null));
        assertFalse(SubagentComposer.sameSubagentDeclaration(spec("alpha"), null));
        assertFalse(SubagentComposer.sameSubagentDeclaration(null, spec("alpha")));
    }

    // ---------------------------------------------------------------- manifest loading

    @Test
    void aManifestDirectoryBecomesOneDeclaration() throws Exception {
        Path dir = manifestDir.resolve("writer");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"),
                "{\"agent_name\":\"writer\",\"display_description\":{\"en\":\"writes docs\",\"zh\":\"写文档\"}}",
                StandardCharsets.UTF_8);

        List<Object> specs = SubagentComposer.loadManifest(dir, LANGUAGE);

        assertEquals(1, specs.size());
        SubAgentConfig spec = (SubAgentConfig) specs.get(0);
        assertEquals("writer", spec.getAgentCard().getName());
        assertEquals("writer", spec.getAgentCard().getId());
        assertEquals("writes docs", spec.getAgentCard().getDescription());
        assertEquals(LANGUAGE, spec.getLanguage());
    }

    @Test
    void theChineseDescriptionIsUsedWhenEnglishIsAbsent() throws Exception {
        Path dir = manifestDir.resolve("writer");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"),
                "{\"agent_name\":\"writer\",\"display_description\":{\"zh\":\"写文档\"}}",
                StandardCharsets.UTF_8);

        List<Object> specs = SubagentComposer.loadManifest(dir, LANGUAGE);

        assertEquals("写文档", ((SubAgentConfig) specs.get(0)).getAgentCard().getDescription());
    }

    @Test
    void aManifestWithoutAnAgentNameIsRejected() throws Exception {
        Path dir = manifestDir.resolve("broken");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"), "{\"display_description\":{}}",
                StandardCharsets.UTF_8);

        assertTrue(SubagentComposer.loadManifest(dir, LANGUAGE).isEmpty());
    }

    @Test
    void aManifestThatDeclaresSubagentsIsRejected() throws Exception {
        Path dir = manifestDir.resolve("nested");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"),
                "{\"agent_name\":\"nested\",\"subagents\":[]}", StandardCharsets.UTF_8);

        assertTrue(SubagentComposer.loadManifest(dir, LANGUAGE).isEmpty());
    }

    @Test
    void aManifestThatDeclaresARuntimeIsRejected() throws Exception {
        Path dir = manifestDir.resolve("external");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"),
                "{\"agent_name\":\"external\",\"runtime\":\"claude\"}", StandardCharsets.UTF_8);

        assertTrue(SubagentComposer.loadManifest(dir, LANGUAGE).isEmpty());
    }

    @Test
    void aMissingManifestYieldsNoDeclaration() {
        assertTrue(SubagentComposer.loadManifest(manifestDir.resolve("absent"), LANGUAGE).isEmpty());
    }

    @Test
    void aManifestWithAByteOrderMarkIsReadAnyway() throws Exception {
        Path dir = manifestDir.resolve("bom");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"),
                "\uFEFF{\"agent_name\":\"bom\"}", StandardCharsets.UTF_8);

        List<Object> specs = SubagentComposer.loadManifest(dir, LANGUAGE);

        assertEquals(1, specs.size());
        assertEquals("bom", ((SubAgentConfig) specs.get(0)).getAgentCard().getName());
    }

    @Test
    void aManifestPersonaDirectoryBecomesTheSystemPrompt() throws Exception {
        Path dir = manifestDir.resolve("persona");
        Files.createDirectories(dir.resolve("persona/cn"));
        Files.writeString(dir.resolve(".subagent.json"),
                "{\"agent_name\":\"persona\",\"persona\":{\"dir\":\"persona\"}}", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("persona/cn/identity.md"), "你是写作助手。", StandardCharsets.UTF_8);

        List<Object> specs = SubagentComposer.loadManifest(dir, LANGUAGE);

        assertEquals(1, specs.size());
        assertEquals("你是写作助手。", ((SubAgentConfig) specs.get(0)).getSystemPrompt());
    }

    @Test
    void aManifestSkillListBecomesSkillDirectories() throws Exception {
        Path dir = manifestDir.resolve("skilled");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"),
                "{\"agent_name\":\"skilled\",\"skills\":[{\"dir\":\"skills/review\"}]}",
                StandardCharsets.UTF_8);

        List<Object> specs = SubagentComposer.loadManifest(dir, LANGUAGE);

        assertEquals(1, specs.size());
        List<String> directories = ((SubAgentConfig) specs.get(0)).getSkillDirectories();
        assertEquals(1, directories.size());
        assertTrue(directories.get(0).endsWith(Path.of("skills", "review").toString()));
    }

    @Test
    void aLoadedManifestCanBeRegisteredThroughTheBus() throws Exception {
        Path dir = manifestDir.resolve("writer");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(".subagent.json"), "{\"agent_name\":\"writer\"}", StandardCharsets.UTF_8);
        EventBus bus = new DefaultEventBus();
        bus.subscribe(SubagentRegisterEvent.class,
                event -> SubagentComposer.loadManifest(dir, LANGUAGE).forEach(event::addSpec));

        List<Object> composed = SubagentComposer.composeSubagentSpecs(
                roster(spec("alpha")), bus, LANGUAGE, List.of());

        assertEquals(List.of("alpha", "writer"), namesOf(composed));
        assertEquals(SubagentComposer.PRESET_ORIGIN, ((SubAgentConfig) composed.get(0)).getOrigin());
    }
}

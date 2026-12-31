/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers Unicode normalization, the six legacy aliases and the scope-preserving resolution rules.
 */
class SubagentTypeResolverTest {

    private static SubAgentConfig spec(String name) {
        return SubAgentConfig.builder()
                .agentCard(new AgentCard(name, name, "test"))
                .systemPrompt("test")
                .build();
    }

    private static DeepAgent parent(String... names) {
        DeepAgent parent = mock(DeepAgent.class);
        java.util.Map<String, Object> subagents = new java.util.LinkedHashMap<>();
        for (String name : names) {
            subagents.put(name, spec(name));
        }
        when(parent.getSubagents()).thenReturn(subagents);
        return parent;
    }

    private static List<SubagentTypeResolver.Candidate> candidates(String... names) {
        List<SubagentTypeResolver.Candidate> result = new ArrayList<>();
        for (String name : names) {
            result.add(new SubagentTypeResolver.Candidate(spec(name), name));
        }
        return result;
    }

    @Test
    void normalizeCollapsesEightUnicodeDashVariants() {
        String[] variants = {
                "general\u2010purpose",
                "general\u2011purpose",
                "general\u2012purpose",
                "general\u2013purpose",
                "general\u2014purpose",
                "general\u2015purpose",
                "general\u2212purpose",
                "general\uff0dpurpose",
        };
        for (String variant : variants) {
            assertEquals("general-purpose", SubagentTypeResolver.normalizeSubagentType(variant), variant);
        }
    }

    @Test
    void normalizeDropsSoftHyphenAndFoldsNoBreakSpace() {
        assertEquals("generalpurpose", SubagentTypeResolver.normalizeSubagentType("general\u00adpurpose"));
        assertEquals("general purpose", SubagentTypeResolver.normalizeSubagentType("general\u00a0purpose"));
    }

    @Test
    void normalizeTrimsSurroundingWhitespaceAndHandlesEmptyInput() {
        assertEquals("general-purpose", SubagentTypeResolver.normalizeSubagentType(" general-purpose "));
        assertEquals("", SubagentTypeResolver.normalizeSubagentType(""));
        assertEquals("", SubagentTypeResolver.normalizeSubagentType(null));
    }

    @Test
    void canonicalKeyIgnoresCaseAndSeparators() {
        for (String value : List.of("general-purpose", "general_purpose", "GENERAL PURPOSE",
                "general\u2011purpose", " general-purpose ")) {
            assertEquals("generalpurpose", SubagentTypeResolver.canonicalSubagentKey(value), value);
        }
    }

    @Test
    void canonicalKeyOfSeparatorOnlyValueIsEmpty() {
        assertEquals("", SubagentTypeResolver.canonicalSubagentKey(" -_ "));
        assertEquals("", SubagentTypeResolver.canonicalSubagentKey(null));
    }

    @Test
    void registeredSubagentNameRejectsMissingAndNonStringNames() {
        assertEquals("general-purpose", SubagentTypeResolver.registeredSubagentName(spec("general-purpose")));
        assertEquals("", SubagentTypeResolver.registeredSubagentName(SubAgentConfig.builder().build()));
        assertEquals("", SubagentTypeResolver.registeredSubagentName(null));
        assertEquals("", SubagentTypeResolver.registeredSubagentName("general-purpose"));
    }

    @Test
    void registeredSubagentNameReadsLegacySpecAndNestedAgentCards() {
        DeepAgentConfig.SubAgentConfig legacy = new DeepAgentConfig.SubAgentConfig();
        legacy.setName("legacy-agent");
        assertEquals("legacy-agent", SubagentTypeResolver.registeredSubagentName(legacy));

        DeepAgent nested = mock(DeepAgent.class);
        when(nested.getCard()).thenReturn(new AgentCard("nested", "nested-agent", "test"));
        assertEquals("nested-agent", SubagentTypeResolver.registeredSubagentName(nested));
    }

    @Test
    void legacyMatchesKeepsHistoricalAliases() {
        assertTrue(SubagentTypeResolver.legacyMatches("CODE_AGENT", "code"));
        assertTrue(SubagentTypeResolver.legacyMatches("explore_agent", "explore"));
        assertTrue(SubagentTypeResolver.legacyMatches("plan_agent", "plan"));
        assertTrue(SubagentTypeResolver.legacyMatches("research_agent", "research"));
        assertTrue(SubagentTypeResolver.legacyMatches("verification_agent", "verification"));
        assertTrue(SubagentTypeResolver.legacyMatches("browser_agent", "browser"));
        assertTrue(SubagentTypeResolver.legacyMatches("general-purpose", "GENERAL-PURPOSE"));
        assertFalse(SubagentTypeResolver.legacyMatches("code_agent", "coder"));
        assertFalse(SubagentTypeResolver.legacyMatches(null, "code"));
        assertFalse(SubagentTypeResolver.legacyMatches("code_agent", null));
    }

    @Test
    void legacyAliasKeysStayCaseSensitiveLikeTheExistingMatcher() {
        // TaskTool and createSubagent hand the alias over already normalized, so an upper-case
        // alias was never matched before this change and must still not be.
        assertFalse(SubagentTypeResolver.legacyMatches("plan_agent", "PLAN"));
    }

    @Test
    void findCandidateResolvesExactNormalizedAndCanonicalVariants() {
        List<SubagentTypeResolver.Candidate> pool = candidates("general-purpose", "explore_agent");

        assertNotNull(SubagentTypeResolver.findCandidate(pool, "general-purpose"));
        assertNotNull(SubagentTypeResolver.findCandidate(pool, "general\u2011purpose"));
        assertNotNull(SubagentTypeResolver.findCandidate(pool, "general_purpose"));
        assertNotNull(SubagentTypeResolver.findCandidate(pool, "GENERAL-PURPOSE"));
        assertNotNull(SubagentTypeResolver.findCandidate(pool, "explore_agent"));
    }

    @Test
    void findCandidateRejectsAmbiguousCanonicalMatch() {
        List<SubagentTypeResolver.Candidate> pool = candidates("writer-v1", "writer_v1");

        assertNotNull(SubagentTypeResolver.findCandidate(pool, "writer-v1"));
        // A request that matches neither candidate case-insensitively falls through to the
        // canonical key, which is shared by both candidates and therefore ambiguous.
        assertNull(SubagentTypeResolver.findCandidate(pool, "WRITER V1"));
    }

    @Test
    void findCandidatePrefersLegacyCaseInsensitiveMatch() {
        List<SubagentTypeResolver.Candidate> pool = candidates("writer-v1", "writer_v1");

        SubagentTypeResolver.Candidate match = SubagentTypeResolver.findCandidate(pool, "WRITER_V1");
        assertNotNull(match);
        assertEquals("writer_v1", match.registeredName());
    }

    @Test
    void findCandidateKeepsUnknownNamesUnresolved() {
        List<SubagentTypeResolver.Candidate> pool = candidates("general-purpose");

        assertNull(SubagentTypeResolver.findCandidate(pool, "general-purpos"));
        assertNull(SubagentTypeResolver.findCandidate(pool, "writer"));
        assertNull(SubagentTypeResolver.findCandidate(pool, ""));
        assertNull(SubagentTypeResolver.findCandidate(List.of(), "general-purpose"));
    }

    @Test
    void resolveUsesRegisteredNameBeforeAllowedList() {
        DeepAgent parent = parent("general-purpose");

        assertEquals("general-purpose",
                SubagentTypeResolver.resolveSubagentTypeName(parent, "general_purpose", Set.of("general-purpose")));
    }

    @Test
    void resolveKeepsRegisteredNameWhenAllowedExcludesIt() {
        DeepAgent parent = parent("writer-v1", "writer_v1");

        // The registry resolves writer_v1 to itself; it must not be remapped to the allowed sibling.
        assertEquals("writer_v1",
                SubagentTypeResolver.resolveSubagentTypeName(parent, "writer_v1", Set.of("writer-v1")));
    }

    @Test
    void resolveFallsBackToUniqueAllowedMatchForHostParent() {
        DeepAgent parent = mock(DeepAgent.class);
        when(parent.getSubagents()).thenReturn(null);

        assertEquals("general-purpose",
                SubagentTypeResolver.resolveSubagentTypeName(parent, "GENERAL_PURPOSE", Set.of("general-purpose")));
    }

    @Test
    void resolveKeepsNormalizedInputWhenAllowedIsAmbiguous() {
        DeepAgent parent = mock(DeepAgent.class);
        when(parent.getSubagents()).thenReturn(null);

        assertEquals("FOO_BAR",
                SubagentTypeResolver.resolveSubagentTypeName(parent, "FOO_BAR", Set.of("foo-bar", "foo_bar")));
    }

    @Test
    void resolveDoesNotGuessUnknownNames() {
        DeepAgent parent = parent("general-purpose");

        assertEquals("general-purpos",
                SubagentTypeResolver.resolveSubagentTypeName(parent, "general-purpos", Set.of("general-purpose")));
    }

    @Test
    void resolveReturnsNormalizedInputWhenNoAllowedListIsGiven() {
        DeepAgent parent = parent("general-purpose");

        assertEquals("general-purpose",
                SubagentTypeResolver.resolveSubagentTypeName(parent, "GENERAL_PURPOSE", null));
        assertEquals("unknown",
                SubagentTypeResolver.resolveSubagentTypeName(parent, " unknown ", null));
    }

    @Test
    void candidatesOfSkipsSpecsWithoutRegisteredName() {
        DeepAgent parent = mock(DeepAgent.class);
        java.util.Map<String, Object> subagents = new java.util.LinkedHashMap<>();
        subagents.put("general-purpose", spec("general-purpose"));
        subagents.put("subagent-1", SubAgentConfig.builder().build());
        when(parent.getSubagents()).thenReturn(subagents);

        Collection<SubagentTypeResolver.Candidate> result = SubagentTypeResolver.candidatesOf(parent);
        assertEquals(1, result.size());
        assertEquals("general-purpose", result.iterator().next().registeredName());
        assertEquals(List.of(), SubagentTypeResolver.candidatesOf(null));
    }
}

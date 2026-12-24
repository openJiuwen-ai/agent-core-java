/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.harness.tools.skills.ListSkillTool;
import com.openjiuwen.harness.tools.skills.SkillDescriptor;
import com.openjiuwen.harness.tools.skills.SkillTool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies that {@link SkillAccessFilter} hides denied skills on every consumer
 * channel of the visible-skill snapshot: prompt section, {@code list_skill}
 * output and {@code skill_tool} lookups, and that {@link SkillAccessContext}
 * carries the tenant and session bound to the calling thread.
 */
class SkillAccessFilterTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    @AfterEach
    void clearThreadLocals() {
        TenantContextHolder.clearCurrentTenant();
        SessionContextHolder.clearCurrentSession();
    }

    @Test
    void nullFilterKeepsAllSkillsVisible() throws IOException {
        Path skillsRoot = skillsRoot();
        writeSkill(skillsRoot, "invoice-parser", "Parse invoice pdf files");
        writeSkill(skillsRoot, "xlsx-writer", "Write xlsx reports");
        SkillUseRail rail = allModeRail(skillsRoot);

        rail.beforeInvoke(ctx());

        assertThat(rail.getSkillAccessFilter()).isNull();
        assertThat(names(rail.getSkillsMeta())).containsExactly("invoice-parser", "xlsx-writer");
    }

    @Test
    void filterReceivesTenantAndSessionContext() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser"));
        AtomicReference<SkillAccessContext> received = new AtomicReference<>();
        rail.setSkillAccessFilter((context, skill) -> {
            received.set(context);
            return true;
        });
        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId("acme").build());
        SessionContextHolder.setCurrentSession("session-1");

        rail.beforeInvoke(ctx());
        assertThat(names(rail.getSkillsMeta())).isNotEmpty();

        SkillAccessContext context = received.get();
        assertThat(context).isNotNull();
        assertThat(context.hasIdentity()).isTrue();
        assertThat(context.tenant().getTenantId()).isEqualTo("acme");
        assertThat(context.session()).isEqualTo("session-1");
    }

    @Test
    void filterReceivesNoneContextWhenUnbound() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser"));
        AtomicReference<SkillAccessContext> received = new AtomicReference<>();
        rail.setSkillAccessFilter((context, skill) -> {
            received.set(context);
            return true;
        });

        rail.beforeInvoke(ctx());
        assertThat(names(rail.getSkillsMeta())).isNotEmpty();

        assertThat(received.get()).isEqualTo(SkillAccessContext.NONE);
        assertThat(received.get().hasIdentity()).isFalse();
    }

    @Test
    void deniedSkillIsExcludedFromSnapshot() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("xlsx-writer"));
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name()));

        rail.beforeInvoke(ctx());

        assertThat(names(rail.getSkillsMeta())).containsExactly("xlsx-writer");
    }

    @Test
    void allModePromptSectionExcludesDeniedSkill() throws IOException {
        Path skillsRoot = skillsRoot();
        writeSkill(skillsRoot, "invoice-parser", "Parse invoice pdf files");
        writeSkill(skillsRoot, "xlsx-writer", "Write xlsx reports");
        SkillUseRail rail = allModeRail(skillsRoot);
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name()));

        rail.beforeInvoke(ctx());
        CallbackContext modelCtx = ctx("language", "en");
        rail.beforeModelCall(modelCtx);

        String content = ((com.openjiuwen.core.singleagent.prompts.PromptSection)
                modelCtx.get("skills_section")).render("en");
        assertThat(content)
                .contains("xlsx-writer")
                .doesNotContain("invoice-parser");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listSkillOutputExcludesDeniedSkill() throws Exception {
        SkillUseRail rail = railWithFilter(Set.of("xlsx-writer"));
        rail.beforeInvoke(ctx());
        ListSkillTool tool = new ListSkillTool(rail::getSkillsMeta);

        ToolOutput result = (ToolOutput) tool.invoke(Map.of(), Map.of());

        Map<String, Object> data = (Map<String, Object>) result.getData();
        assertThat(result.isSuccess()).isTrue();
        List<Map<String, Object>> skills = (List<Map<String, Object>>) data.get("skills");
        assertThat(skills).hasSize(1);
        assertThat(skills.get(0).get("name")).isEqualTo("xlsx-writer");
    }

    @Test
    void skillToolDeniesFilteredOutSkillButReadsAllowedSkill() throws Exception {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer"));
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name()));
        rail.beforeInvoke(ctx());
        SkillTool tool = new SkillTool(rail::getSkillsMeta);

        ToolOutput denied = (ToolOutput) tool.invoke(Map.of("skill_name", "invoice-parser"), Map.of());
        ToolOutput allowed = (ToolOutput) tool.invoke(Map.of("skill_name", "xlsx-writer"), Map.of());

        assertThat(denied.isSuccess()).isFalse();
        assertThat(denied.getError()).contains("Skill not found");
        assertThat(allowed.isSuccess()).isTrue();
        Map<String, Object> data = (Map<String, Object>) allowed.getData();
        assertThat(String.valueOf(data.get("skill_content"))).contains("# Skill");
    }

    @Test
    void throwingFilterDeniesOnlyTheFailingSkill() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer", "legacy-skill"));
        rail.setSkillAccessFilter((context, skill) -> {
            if ("invoice-parser".equals(skill.name())) {
                throw new IllegalStateException("permission service unavailable");
            }
            return true;
        });

        rail.beforeInvoke(ctx());

        assertThat(names(rail.getSkillsMeta())).containsExactly("legacy-skill", "xlsx-writer");
    }

    @Test
    void accessFilterAppliesOnTopOfStaticFilters() throws IOException {
        Path skillsRoot = skillsRoot();
        writeSkill(skillsRoot, "invoice-parser", "Parse invoice pdf files");
        writeSkill(skillsRoot, "xlsx-writer", "Write xlsx reports");
        writeSkill(skillsRoot, "legacy-skill", "Old skill");
        SkillUseRail rail = new SkillUseRail(
                skillsRoot.toString(),
                SkillUseRail.SKILL_MODE_ALL,
                true,
                true,
                List.of("invoice-parser,xlsx-writer,legacy-skill"),
                List.of("legacy-skill"));
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name()));

        rail.beforeInvoke(ctx());

        assertThat(names(rail.getSkillsMeta())).containsExactly("xlsx-writer");
    }

    @Test
    void filterChangeAppliesWithoutReload() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer"));
        rail.beforeInvoke(ctx());
        assertThat(names(rail.getSkillsMeta())).containsExactly("invoice-parser", "xlsx-writer");

        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name()));

        assertThat(names(rail.getSkillsMeta())).containsExactly("xlsx-writer");
    }

    @Test
    void copyForSubagentPreservesFilter() throws IOException {
        Path skillsRoot = skillsRoot();
        writeSkill(skillsRoot, "invoice-parser", "Parse invoice pdf files");
        writeSkill(skillsRoot, "xlsx-writer", "Write xlsx reports");
        SkillUseRail rail = allModeRail(skillsRoot);
        SkillAccessFilter filter = (context, skill) -> !"invoice-parser".equals(skill.name());
        rail.setSkillAccessFilter(filter);

        SkillUseRail copy = rail.copyForSubagent();

        assertThat(copy.getSkillAccessFilter()).isSameAs(filter);
        copy.beforeInvoke(ctx());
        assertThat(names(copy.getSkillsMeta())).containsExactly("xlsx-writer");
    }

    @Test
    void perTenantFilterServesDifferentPrincipalsFromOneRail() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer"));
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name())
                || (context.tenant() != null && "analyst".equals(context.tenant().getTenantId())));
        rail.beforeInvoke(ctx());

        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId("analyst").build());
        assertThat(names(rail.getSkillsMeta())).containsExactly("invoice-parser", "xlsx-writer");

        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId("guest").build());
        assertThat(names(rail.getSkillsMeta())).containsExactly("xlsx-writer");

        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId("analyst").build());
        assertThat(names(rail.getSkillsMeta())).containsExactly("invoice-parser", "xlsx-writer");
    }

    @Test
    void strictFilterDeniesAllSkillsWhenNoIdentityBound() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser"));
        rail.setSkillAccessFilter((context, skill) -> context.hasIdentity());

        rail.beforeInvoke(ctx());

        assertThat(names(rail.getSkillsMeta())).isEmpty();
    }

    @Test
    void concurrentPrincipalsDoNotCrossLeakOnSharedRail() throws Exception {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer"));
        rail.beforeInvoke(ctx());
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name())
                || (context.tenant() != null && "analyst".equals(context.tenant().getTenantId())));

        CyclicBarrier barrier = new CyclicBarrier(2);
        List<Callable<List<String>>> readers = List.of(
                () -> readAsTenant(barrier, "analyst", rail, 50),
                () -> readAsTenant(barrier, "guest", rail, 50));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<List<String>>> futures = pool.invokeAll(readers);
            assertThat(futures.get(0).get()).containsExactly("invoice-parser", "xlsx-writer");
            assertThat(futures.get(1).get()).containsExactly("xlsx-writer");
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<String> readAsTenant(
            CyclicBarrier barrier, String tenantId, SkillUseRail rail, int rounds) throws Exception {
        TenantContextHolder.setCurrentTenant(TenantContext.builder().tenantId(tenantId).build());
        int expectedSize = "analyst".equals(tenantId) ? 2 : 1;
        barrier.await();
        for (int round = 0; round < rounds; round++) {
            List<String> visible = names(rail.getSkillsMeta());
            if (visible.size() != expectedSize
                    || ("guest".equals(tenantId) && visible.contains("invoice-parser"))) {
                return List.of("cross-leak@" + tenantId + ": " + visible);
            }
        }
        return names(rail.getSkillsMeta());
    }

    @Test
    void explicitSessionFromCallbackValuesReachesFilter() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer"));
        AtomicReference<SkillAccessContext> received = new AtomicReference<>();
        rail.setSkillAccessFilter((context, skill) -> {
            received.set(context);
            return true;
        });

        rail.beforeInvoke(ctx());
        rail.beforeModelCall(ctx("session", "session-9", "language", "en"));

        assertThat(received.get()).isNotNull();
        assertThat(received.get().session()).isEqualTo("session-9");
        assertThat(received.get().tenant()).isNull();
    }

    @Test
    void accessFilterResultsAreCachedPerPrincipalAndSnapshot() throws IOException {
        SkillUseRail rail = railWithFilter(Set.of("invoice-parser", "xlsx-writer"));
        AtomicInteger filterCalls = new AtomicInteger();
        rail.setSkillAccessFilter((context, skill) -> {
            filterCalls.incrementAndGet();
            return true;
        });
        rail.beforeInvoke(ctx());

        for (int round = 0; round < 3; round++) {
            assertThat(names(rail.getSkillsMeta())).hasSize(2);
        }
        assertThat(filterCalls.get()).isEqualTo(2);

        rail.reloadSkills();
        assertThat(names(rail.getSkillsMeta())).hasSize(2);
        assertThat(filterCalls.get()).isEqualTo(4);
    }

    @Test
    @SuppressWarnings("unchecked")
    void autoListModeFilterAppliesToRailRegisteredTools() throws Exception {
        Path skillsRoot = skillsRoot();
        writeSkill(skillsRoot, "invoice-parser", "Parse invoice pdf files");
        writeSkill(skillsRoot, "xlsx-writer", "Write xlsx reports");
        SkillUseRail rail = new SkillUseRail(
                skillsRoot.toString(), SkillUseRail.SKILL_MODE_AUTO_LIST, true, true, null, null);
        rail.setSkillAccessFilter((context, skill) -> !"invoice-parser".equals(skill.name()));
        DeepAgent agent = new DeepAgent();

        try (agent) {
            agent.registerRail(rail).join();

            Tool listSkillTool = registeredTool(agent, "list_skill");
            ToolOutput listed = (ToolOutput) listSkillTool.invoke(Map.of());
            Map<String, Object> listedData = (Map<String, Object>) listed.getData();
            List<Map<String, Object>> listedSkills = (List<Map<String, Object>>) listedData.get("skills");
            assertThat(listed.isSuccess()).isTrue();
            assertThat(listedSkills).hasSize(1);
            assertThat(listedSkills.get(0).get("name")).isEqualTo("xlsx-writer");

            Tool skillTool = registeredTool(agent, "skill_tool");
            ToolOutput denied = (ToolOutput) skillTool.invoke(Map.of("skill_name", "invoice-parser"));
            assertThat(denied.isSuccess()).isFalse();
            assertThat(denied.getError()).contains("Skill not found");

            ToolOutput allowed = (ToolOutput) skillTool.invoke(Map.of("skill_name", "xlsx-writer"));
            assertThat(allowed.isSuccess()).isTrue();
        }
    }

    private static Tool registeredTool(DeepAgent agent, String name) {
        return agent.getRegisteredTools().stream()
                .filter(Tool.class::isInstance)
                .map(Tool.class::cast)
                .filter(tool -> name.equals(tool.getCard().getName()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("tool not registered: " + name));
    }

    private SkillUseRail railWithFilter(Set<String> skillNames) throws IOException {
        Path skillsRoot = skillsRoot();
        for (String name : skillNames) {
            writeSkill(skillsRoot, name, "Skill " + name);
        }
        return allModeRail(skillsRoot);
    }

    private SkillUseRail allModeRail(Path skillsRoot) {
        return new SkillUseRail(skillsRoot.toString(), SkillUseRail.SKILL_MODE_ALL, true, false, null, null);
    }

    private Path skillsRoot() throws IOException {
        return Files.createDirectories(tempDir.resolve("skills-" + System.nanoTime()));
    }

    private CallbackContext ctx(Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            map.put(String.valueOf(values[index]), values[index + 1]);
        }
        return new CallbackContext(new DeepAgent(), map);
    }

    private static Path writeSkill(Path root, String name, String description) throws IOException {
        Path skillDir = Files.createDirectories(root.resolve(name));
        Path skillMd = skillDir.resolve("SKILL.md");
        Files.writeString(skillMd, """
                ---
                description: %s
                ---

                # Skill
                """.formatted(description), StandardCharsets.UTF_8);
        return skillMd;
    }

    private static List<String> names(List<SkillDescriptor> skills) {
        return skills.stream().map(SkillDescriptor::name).sorted().toList();
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.singleagent.skills.repository.AbstractRemoteSkillRepository;
import com.openjiuwen.core.singleagent.skills.repository.FileSystemSkillRepository;
import com.openjiuwen.core.singleagent.skills.repository.SkillSandboxConfig;
import com.openjiuwen.core.singleagent.skills.repository.SkillSandboxTarget;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.BaseShellOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.FileSystemData;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileData;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.WriteFileResult;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.skills.SkillDescriptor;
import com.openjiuwen.harness.workspace.Workspace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class RemoteSkillInstallationTest {
    @TempDir
    Path temp;
    private final String id = UUID.randomUUID().toString();

    @AfterEach
    void releaseOperation() {
        Runner.resourceMgr().removeSysOperation(id);
    }

    @Test
    void remoteSkillWithoutExplicitNameUsesDirectoryInBothAgents() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        hub.shouldOmitName = true;
        ReActAgent react = react();
        react.setSkillRepository(hub);
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), deepConfig(hub), null)) {
            react.prepareSkillsAsync().toCompletableFuture().join();
            deep.prepareSkillsAsync().toCompletableFuture().join();
            var prepared = hub.prepareAsync().toCompletableFuture().join();
            var directory = prepared.scanRoot().resolve("translate");
            Skill skill = react.getSkillUtil().getSkillManager().get("translate");
            assertThat(skill.getDirectory()).isEqualTo(directory);
            assertThat(SkillDocumentLoader.readMainDocument(skill))
                    .hasValue("---\ndescription: V1\n---\nV1");
            assertThat(rail(deep).getSkillsMeta()).singleElement()
                    .satisfies(item -> {
                        assertThat(item.name()).isEqualTo("translate");
                        assertThat(item.directory()).isEqualTo(directory.toString());
                    });
        }
    }

    @Test
    void sharedRepositoryHasIndependentAgentInstallations() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Path local = local("report");
        ReActAgent react = react();
        react.registerSkill(local.toString()).toCompletableFuture().join();
        react.setSkillRepository(hub);
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), deepConfig(hub), null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            react.prepareSkillsAsync().toCompletableFuture().join();
            react.prepareSkillsAsync().toCompletableFuture().join();
            SkillUseRail rail = rail(deep);
            rail.beforeInvoke((CallbackContext) null);
            rail.reloadSkills();
            assertThat(hub.checks.get()).isOne();
            assertThat(rail.getSkillsMeta()).extracting(SkillDescriptor::name).containsExactlyInAnyOrder("report",
                    "translate");
            SkillManager registry = react.getSkillUtil().getSkillManager();
            assertThat(SkillDocumentLoader.readMainDocument(registry.get("translate"))).hasValue(doc("translate",
                    "V1"));
            assertThat(SkillDocumentLoader.readMainDocument(registry.get("report"))).hasValue(doc("report", "local"));
            Path v1 = registry.get("translate").getDirectory();
            hub.version = "V2";
            react.refreshSkillsAsync().toCompletableFuture().join();
            assertThat(registry.get("translate").getDescription()).isEqualTo("V2");
            assertThat(rail.getSkillsMeta()).filteredOn(item -> "translate".equals(item.name())).singleElement()
                    .satisfies(item -> assertThat(item.directory()).isEqualTo(v1.toString()));
            deep.refreshSkillsAsync().toCompletableFuture().join();
            assertThat(rail.getSkillsMeta()).extracting(SkillDescriptor::description).contains("V2");
            hub.version = "";
            react.refreshSkillsAsync().toCompletableFuture().join();
            deep.refreshSkillsAsync().toCompletableFuture().join();
            assertThat(registry.getAll()).extracting(Skill::getName).containsExactly("report");
            assertThat(rail.getSkillsMeta()).extracting(SkillDescriptor::name).containsExactly("report");
        }
    }

    @Test
    void reactSkillToolReadsItsOwnSkillsAcrossRefreshAndRecreation() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        AgentCard sharedCard = card();
        try (ReActAgent localAgent = configure(new ReActAgent(sharedCard))) {
            try (ReActAgent remote = configure(new ReActAgent(sharedCard))) {
                remote.setSkillRepository(hub);
                remote.prepareSkillsAsync().toCompletableFuture().join();
                localAgent.registerSkill(local("translate").toString()).toCompletableFuture().join();
                assertThat(readTranslateSkill(remote)).contains("V1");
                assertThat(readTranslateSkill(localAgent)).contains("description: local");

                hub.version = "V2";
                remote.refreshSkillsAsync().toCompletableFuture().join();
                assertThat(readTranslateSkill(remote)).contains("V2");
                assertThat(readTranslateSkill(localAgent)).contains("description: local");
            }

            assertThat(readTranslateSkill(localAgent)).contains("description: local");
            try (ReActAgent replacement = configure(new ReActAgent(sharedCard))) {
                replacement.setSkillRepository(hub);
                replacement.prepareSkillsAsync().toCompletableFuture().join();
                assertThat(readTranslateSkill(replacement)).contains("V2");
                assertThat(readTranslateSkill(localAgent)).contains("description: local");
            }
        }
    }

    private static String readTranslateSkill(ReActAgent agent) {
        var result = agent.getAbilityManager().execute(ToolCall.builder().id("skill-read")
                .name("skill_tool").arguments("{\"skill_name\":\"translate\"}").build());
        return result.get(0).result().toString();
    }

    @Test
    void injectedChainUsesInstalledSnapshotEvenAfterStandaloneHubRefresh() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Path report = local("report");
        ReActAgent react = react();
        SkillManager manager = react.getSkillUtil().getSkillManager();
        var local = new FileSystemSkillRepository(report.getParent());
        manager.setRepositories(List.of(local));
        react.setSkillRepository(hub);
        react.prepareSkillsAsync().toCompletableFuture().join();
        Path installed = manager.get("translate").getDirectory();
        hub.version = "V2";
        hub.refreshAsync().toCompletableFuture().join();
        manager.refreshIncrementally(List.of());
        assertThat(manager.getExplicitSkill(null, installed.toString())).isPresent();
        assertThat(manager.get("translate").getDescription()).isEqualTo("V1");
        assertThat(manager.get("report")).isNotNull();
        assertThat(manager.getRepositories()).containsExactly(local);
        local("translate");
        assertThatThrownBy(() -> react.refreshSkillsAsync().toCompletableFuture().join())
                .hasStackTraceContaining("Skill name conflict");
        assertThat(manager.get("translate").getDirectory()).isEqualTo(installed);
    }

    @Test
    void directDeepHonorsExplicitRailFilterAndRecoversOnRemoval() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Path report = local("report");
        SkillUseRail explicit = new SkillUseRail(List.of(report.getParent().toString()), "all", List.of(),
                List.of("translate"));
        DeepAgentConfig config = deepConfig(hub);
        config.setRails(List.of(explicit));
        try (DeepAgent deep = new DeepAgent(card(), config, new Workspace(temp.toString(), "cn"))) {
            assertThatThrownBy(() -> deep.prepareSkillsAsync().toCompletableFuture().join())
                    .hasStackTraceContaining("filtered by Rail: translate");
            assertThat(rail(deep)).isSameAs(explicit);
            assertThat(explicit.getSkillsMeta()).extracting(SkillDescriptor::name).containsExactly("report");
            explicit.configureRemoteRepositories(List.of());
            deep.prepareSkillsAsync().toCompletableFuture().join();
        }
    }

    @Test
    void delayedPreparationCannotOverwriteNewConfigurationOrLocalSkill() throws Exception {
        ReActAgent react = react();
        Hub hub = new Hub(temp.resolve("storage"));
        hub.release = new CompletableFuture<>();
        react.setSkillRepository(hub);
        var stale = react.prepareSkillsAsync().toCompletableFuture();
        hub.started.get(5, TimeUnit.SECONDS);
        var shared = hub.prepareAsync();
        react.setSkillRepositories(List.of());
        react.prepareSkillsAsync().toCompletableFuture().join();
        hub.release.complete(null);
        assertThatThrownBy(stale::join).hasStackTraceContaining("superseded");
        shared.toCompletableFuture().join();
        assertThat(hub.checks.get()).isOne();
        assertThat(react.getSkillUtil().getSkillManager().get("translate")).isNull();
        Path existing = local("translate");
        react.registerSkill(existing.toString()).toCompletableFuture().join();
        react.setSkillRepository(hub);
        assertThatThrownBy(() -> react.prepareSkillsAsync().toCompletableFuture().join())
                .hasStackTraceContaining("Skill name conflict");
        assertThat(react.getSkillUtil().getSkillManager().get("translate").getDirectory()).isEqualTo(existing);
    }

    @Test
    void incompleteRegistrationRollsBackEarlierOverwritesAndRemovals() throws Exception {
        ReActAgent react = new ReActAgent(card()) {
            @Override
            public CompletionStage<Boolean> registerSkill(Object path, Path root) {
                if ("unregistered".equals(path)) {
                    return CompletableFuture.completedStage(true);
                }
                return super.registerSkill(path, root);
            }
        };
        configure(react);
        Path local = local("report");
        react.registerSkill(local.toString()).toCompletableFuture().join();
        Hub hub = new Hub(temp.resolve("storage"));
        react.setSkillRepository(hub);
        react.prepareSkillsAsync().toCompletableFuture().join();
        SkillManager manager = react.getSkillUtil().getSkillManager();
        Skill v1 = manager.get("translate");
        hub.version = "partial";
        assertThatThrownBy(() -> react.refreshSkillsAsync().toCompletableFuture().join())
                .hasStackTraceContaining("Registration missing for unregistered");
        assertThat(manager.get("translate")).isSameAs(v1);
        assertThat(manager.get("report").getDirectory()).isEqualTo(local);
        assertThat(manager.get("unregistered")).isNull();
        hub.version = "V3";
        react.refreshSkillsAsync().toCompletableFuture().join();
        assertThat(manager.get("translate").getDescription()).isEqualTo("V3");
    }

    @Test
    void slowDownloadDoesNotBlockFactoryAndRailPreparesBeforeInvoke() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        hub.release = new CompletableFuture<>();
        DeepAgentConfig config = deepConfig(hub);
        config.setSkillDirectories(List.of());
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            hub.started.get(5, TimeUnit.SECONDS);
            var readiness = deep.prepareSkillsAsync().toCompletableFuture();
            assertThat(readiness).isNotDone();
            hub.release.complete(null);
            readiness.get(5, TimeUnit.SECONDS);
            assertThat(rail(deep).getSkillsMeta()).extracting(SkillDescriptor::name).containsExactly("translate");
            assertThat(deep.getTools().get("skill_tool").invoke(Map.of("skill_name", "translate")).toString())
                    .contains("V1");
            assertThat(hub.checks.get()).isOne();
        } finally {
            hub.release.complete(null);
        }
    }

    @Test
    void duplicateLegacyAndNewGithubSelectionsFailBeforeDownloading() {
        GitHubTree tree = new GitHubTree("owner", "repo", "main", "group");
        var repo = new GitHubSkillRepository(tree, temp.resolve("storage"), null);
        var legacy = new SkillUseRail.RemoteSkillSource("owner", "repo", "main", "group", null);
        SkillUseRail explicit = new SkillUseRail(List.of(), "all", List.of(), List.of(), List.of(legacy));
        DeepAgentConfig config = DeepAgentConfig.builder().rails(List.of(explicit))
                .remoteSkillRepositories(List.of(repo)).workspacePath(temp.toString()).build();
        assertThatThrownBy(() -> HarnessFactory.createDeepAgent(card(), config, null))
                .hasStackTraceContaining("Duplicate legacy and remote GitHub");
        assertThat(temp.resolve("storage")).doesNotExist();
    }

    @Test
    void fixedTargetPublishesOnlyVerifiedBatchesAndRetries() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Sandbox box = new Sandbox(null);
        ReActAgent react = react();
        react.setSkillRepository(hub);
        react.setSkillSandbox(SkillSandboxConfig.fixed(box.target));
        var config = deepConfig(hub);
        config.setSkillSandbox(SkillSandboxConfig.fixed(box.target));
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            react.prepareSkillsAsync().toCompletableFuture().join();
            SkillUseRail rail = rail(deep);
            String v1 = executionPath(rail);
            Path reactHost = react.getSkillUtil().getSkillManager().get("translate").getDirectory();
            assertThat(v1).startsWith("/skills/install-");
            assertThat(rail.getSkillsMeta().get(0).directory()).isEqualTo(reactHost.toString());
            assertThat(box.files.get(v1 + "/attachments/body.bin")).containsExactly(0, -1, 10);
            assertThat(box.modes.get(v1 + "/scripts/demo.sh")).isEqualTo("755");
            assertDeepAgentV1Tools(deep, v1);
            String reactDir = reactPath(box, v1);
            assertReActV1Tools(react, reactDir);
            int count = box.writes.get();
            deep.prepareSkillsAsync().toCompletableFuture().join();
            react.prepareSkillsAsync().toCompletableFuture().join();
            assertThat(box.writes.get()).isEqualTo(count);
            react.updateSkillPromptBuilderSection("agent");
            assertThat(react.getPromptBuilder().build()).contains(reactDir).doesNotContain(reactHost.toString());
            hub.version = "V2";
            box.shouldFailWrite = true;
            assertThatThrownBy(() -> deep.refreshSkillsAsync()
                    .toCompletableFuture().join()).hasStackTraceContaining("write failed");
            assertThatThrownBy(() -> react.refreshSkillsAsync()
                    .toCompletableFuture().join()).hasStackTraceContaining("write failed");
            assertThat(react.getSkillUtil().getSkillManager().get("translate").getDirectory()).isEqualTo(reactHost);
            box.shouldFailWrite = false;
            box.hasExtraFile = true;
            assertThatThrownBy(() -> deep.prepareSkillsAsync()
                    .toCompletableFuture().join()).hasStackTraceContaining("inventory");
            assertThat(executionPath(rail)).isEqualTo(v1);
            assertDeepAgentV1Tools(deep, v1);
            assertReActV1Tools(react, reactDir);
            box.hasExtraFile = false;
            deep.prepareSkillsAsync().toCompletableFuture().join();
            react.prepareSkillsAsync().toCompletableFuture().join();
            assertThat(executionPath(rail)).isNotEqualTo(v1);
            assertThat(new String(box.files.get(v1 + "/SKILL.md"), StandardCharsets.UTF_8)).contains("V1");
            assertThat(react.getSkillUtil().getSkillManager().get("translate").getDescription()).isEqualTo("V2");
            assertRegistrationConflictKeepsV2(hub, deep, react, rail);
        }
    }

    @Test
    void failedTargetPermissionsKeepInstalledVersion() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Sandbox box = new Sandbox(null);
        ReActAgent react = react();
        react.setSkillRepository(hub);
        react.setSkillSandbox(SkillSandboxConfig.fixed(box.target));
        var config = deepConfig(hub);
        config.setSkillSandbox(SkillSandboxConfig.fixed(box.target));
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            react.prepareSkillsAsync().toCompletableFuture().join();
            String v1 = executionPath(rail(deep));
            String reactV1 = reactPath(box, v1);
            hub.version = "V2";
            box.shouldFailPermissions = true;
            assertThatThrownBy(() -> deep.refreshSkillsAsync().toCompletableFuture().join())
                    .hasStackTraceContaining("Sandbox write failed");
            assertThatThrownBy(() -> react.refreshSkillsAsync().toCompletableFuture().join())
                    .hasStackTraceContaining("Sandbox write failed");
            assertThat(executionPath(rail(deep))).isEqualTo(v1);
            assertThat(box.modes.get(v1 + "/attachments/body.bin")).isEqualTo("644");
            assertDeepAgentV1Tools(deep, v1);
            assertReActV1Tools(react, reactV1);
        }
    }

    private static void assertDeepAgentV1Tools(DeepAgent deep, String skillDirectory) throws Exception {
        assertThat(deep.getTools().get("skill_tool").invoke(Map.of("skill_path", skillDirectory)).toString())
                .contains("V1", skillDirectory);
        assertThat(deep.getTools().get("list_skill").invoke(Map.of()).toString())
                .contains(skillDirectory + "/SKILL.md");
        Map<String, Object> readArgs = Map.of("file_path", skillDirectory + "/SKILL.md");
        assertThat(deep.getTools().get("read_file").invoke(readArgs).toString()).contains("V1");
        assertThat(deep.getTools().get("bash").invoke(Map.of("command", "pwd", "workdir", skillDirectory)).toString())
                .contains(skillDirectory);
    }

    private void assertReActV1Tools(ReActAgent react, String reactDir) {
        assertThat(react.findSkillNameByDocumentPath(reactDir + "/SKILL.md")).contains("translate");
        var ability = react.getAbilityManager();
        var meta = ability.execute(com.openjiuwen.core.foundation.llm.schema.ToolCall.builder().id("skill-read")
                .name("skill_tool").arguments("{\"skill_name\":\"translate\"}").build());
        assertThat(meta.get(0).result().toString()).contains(reactDir, "V1");
        var readCard = Runner.resourceMgr().getTool(id + ".fs.read_file").getCard();
        ability.add(readCard);
        var read = ability.execute(com.openjiuwen.core.foundation.llm.schema.ToolCall.builder().id("target-read")
                .name(readCard.getName())
                        .arguments("{\"path\":\"" + reactDir + "/SKILL.md\",\"mode\":\"text\"}").build());
        assertThat(read.get(0).toolMessage().getContent().toString()).contains("V1");
    }

    private void assertRegistrationConflictKeepsV2(Hub hub, DeepAgent deep, ReActAgent react, SkillUseRail rail)
            throws Exception {
        hub.version = "partial";
        Path conflict = local("unregistered");
        react.registerSkill(conflict.toString()).toCompletableFuture().join();
        String deepV2 = executionPath(rail);
        Path reactV2 = react.getSkillUtil().getSkillManager().get("translate").getDirectory();
        assertThatThrownBy(() -> react.refreshSkillsAsync()
                .toCompletableFuture().join()).hasStackTraceContaining("conflict");
        assertThatThrownBy(() -> deep.refreshSkillsAsync()
                .toCompletableFuture().join()).hasStackTraceContaining("conflict");
        assertThat(executionPath(rail)).isEqualTo(deepV2);
        assertThat(react.getSkillUtil().getSkillManager().get("translate").getDirectory()).isEqualTo(reactV2);
    }

    private static String reactPath(Sandbox box, String deepPath) {
        return box.files.keySet().stream().filter(path -> path.endsWith("/SKILL.md")
                && !path.startsWith(deepPath + "/"))
                .findFirst().orElseThrow().replace("/SKILL.md", "");
    }

    private static String executionPath(SkillUseRail rail) {
        String prompt = rail.buildSkillPrompt("en", "all", List.of());
        var matcher = java.util.regex.Pattern.compile("(/skills/[^\\s<>]+?)/SKILL[.]md").matcher(prompt);
        assertThat(matcher.find()).as(prompt).isTrue();
        return matcher.group(1);
    }

    @Test
    void sessionTargetsAreIndependentAndUseOnlyInstalledHostFiles() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Sandbox a = new Sandbox(null);
        Sandbox b = new Sandbox(null);
        var targets = new java.util.HashMap<Object, SkillSandboxTarget>();
        targets.put("A", a.target);
        targets.put("B", b.target);
        var config = deepConfig(hub);
        config.setSkillSandbox(SkillSandboxConfig.sessions(targets::get));
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            var rail = rail(deep);
            SessionContextHolder.setCurrentSession("A");
            assertThatThrownBy(() -> executionPath(rail)).hasMessageContaining("not been installed");
            var first = deep.ensureSkillsInstalledAsync(a.target);
            deep.ensureSkillsInstalledAsync(a.target).toCompletableFuture().join();
            first.toCompletableFuture().join();
            String dirA = executionPath(rail);
            int installedWrites = a.writes.get();
            Sandbox wrapper = new Sandbox(null);
            var equivalent = new SkillSandboxTarget(a.target.authorizationScope(), a.target.instanceId(),
                    wrapper.op, null, a.target.targetRoot());
            targets.put("A", equivalent);
            deep.ensureSkillsInstalledAsync(equivalent).toCompletableFuture().join();
            assertThat(wrapper.writes.get()).isZero();
            assertThat(a.writes.get()).isEqualTo(installedWrites);
            assertThat(executionPath(rail)).isEqualTo(dirA);
            assertThat(deep.currentSkillSandboxOperation()).containsSame(wrapper.op);
            targets.put("A", new SkillSandboxTarget(equivalent.authorizationScope(), equivalent.instanceId(),
                    wrapper.op, null, "/changed"));
            assertThatThrownBy(() -> deep.currentSkillSandboxOperation()).hasMessageContaining("not been installed");
            SessionContextHolder.setCurrentSession("B");
            assertThatThrownBy(() -> executionPath(rail)).hasMessageContaining("not been installed");
            deep.ensureSkillsInstalledAsync(b.target).toCompletableFuture().join();
            assertThat(executionPath(rail)).isNotEqualTo(dirA);
            targets.put("B", new SkillSandboxTarget(b.target.authorizationScope(), "rebuilt", b.op, null, "/skills"));
            assertThatThrownBy(() -> executionPath(rail)).hasMessageContaining("not been installed");
            deep.ensureSkillsInstalledAsync(targets.get("B")).toCompletableFuture().join();
            assertThat(hub.checks.get()).isOne();
            hub.version = "V2";
            deep.refreshSkillsAsync().toCompletableFuture().join();
            assertThatThrownBy(() -> executionPath(rail)).hasMessageContaining("not been installed");
            deep.ensureSkillsInstalledAsync(targets.get("B")).toCompletableFuture().join();
            assertThat(hub.checks.get()).isEqualTo(2);
            assertThat(rail.getSkillsMeta().get(0).directory()).startsWith(temp.toRealPath().toString());
        } finally {
            SessionContextHolder.clearCurrentSession();
        }
    }

    @Test
    void deepPreviewRendersExplicitSessionAcrossThreads() {
        var requested = Mockito.mock(AgentSessionApi.class);
        var other = Mockito.mock(AgentSessionApi.class);
        Sandbox box = new Sandbox(null);
        Sandbox second = new Sandbox(null);
        var config = deepConfig(new Hub(temp.resolve("storage")));
        config.setSkillMode("all");
        config.setSkillSandbox(SkillSandboxConfig.sessions(Map.of(requested, box.target, other, second.target)::get));
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            deep.ensureSkillsInstalledAsync(box.target).toCompletableFuture().join();
            rail(deep).beforeModelCall(new com.openjiuwen.harness.rails.CallbackContext(deep,
                    Map.of("session", requested)));
            String path = box.files.keySet().stream().filter(key -> key.endsWith("/SKILL.md"))
                    .findFirst().orElseThrow();
            var modelContext = Mockito.mock(ModelContext.class);
            String prompt = CompletableFuture.supplyAsync(() -> {
                SessionContextHolder.setCurrentSession(other);
                try {
                    return deep.getAgent().buildPreviewMessages(modelContext, requested).get(0).getContent().toString();
                } finally {
                    SessionContextHolder.clearCurrentSession();
                }
            }).join();
            assertThat(prompt).contains(path);
        }
    }

    @Test
    void explicitPreviewUsesAuthorizedSessionAndRestoresCaller() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Sandbox first = new Sandbox(null);
        Sandbox second = new Sandbox(null);
        var a = Mockito.mock(AgentSessionApi.class);
        var b = Mockito.mock(AgentSessionApi.class);
        ReActAgent agent = react();
        agent.setSkillRepository(hub);
        agent.setSkillSandbox(SkillSandboxConfig.sessions(Map.of(a, first.target, b, second.target)::get));
        agent.prepareSkillsAsync().toCompletableFuture().join();
        agent.ensureSkillsInstalledAsync(first.target).toCompletableFuture().join();
        agent.ensureSkillsInstalledAsync(second.target).toCompletableFuture().join();
        agent.updateSkillPromptBuilderSection("agent", a);
        ModelContext context = Mockito.mock(ModelContext.class);
        SessionContextHolder.setCurrentSession(a);
        try {
            String firstPath = first.files.keySet().stream().filter(p -> p.endsWith("/SKILL.md")).findFirst()
                    .orElseThrow().replace("/SKILL.md", "");
            String secondPath = second.files.keySet().stream().filter(p -> p.endsWith("/SKILL.md")).findFirst()
                    .orElseThrow().replace("/SKILL.md", "");
            assertThat(agent.buildPreviewMessages(context, b).get(0).getContent().toString())
                    .contains(secondPath).doesNotContain(firstPath);
            assertThat(agent.buildPreviewMessages(context).get(0).getContent().toString())
                    .contains(firstPath).doesNotContain(secondPath);
            assertThatThrownBy(() -> agent.buildPreviewMessages(context, null)).hasMessageContaining("installed");
            assertThat(SessionContextHolder.getCurrentSession()).isSameAs(a);
        } finally {
            SessionContextHolder.clearCurrentSession();
        }
    }

    @Test
    void defaultChildOwnsSkillRailAndUsesItsAuthorizedSandbox() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Sandbox parentBox = new Sandbox(null);
        Sandbox childBox = new Sandbox(null);
        var config = deepConfig(hub);
        config.setRails(List.of(new SkillUseRail()));
        config.setGeneralPurposeAgentEnabled(true);
        config.setSkillSandbox(SkillSandboxConfig.sessions(Map.of("p", parentBox.target, "c", childBox.target)::get));
        try (DeepAgent parent = HarnessFactory.createDeepAgent(card(), config, null)) {
            parent.prepareSkillsAsync().toCompletableFuture().join();
            parent.ensureSkillsInstalledAsync(parentBox.target).toCompletableFuture().join();
            SessionContextHolder.setCurrentSession("p");
            String parentDir = executionPath(rail(parent));
            try (DeepAgent child = parent.createSubagent("general-purpose", "c")) {
                assertThat(rail(child)).isNotSameAs(rail(parent));
                child.prepareSkillsAsync().toCompletableFuture().join();
                SessionContextHolder.setCurrentSession("c");
                assertThatThrownBy(child::currentSkillSandboxOperation).hasMessageContaining("not been installed");
                child.ensureSkillsInstalledAsync(childBox.target).toCompletableFuture().join();
                String childDir = executionPath(rail(child));
                assertThat(childDir).isNotEqualTo(parentDir);
                var readCard = child.getAbilityManager().getTools().get("read_file");
                try (DeepAgent sibling = parent.createSubagent("general-purpose", "other")) {
                    sibling.prepareSkillsAsync().toCompletableFuture().join();
                    assertThat(sibling.getAbilityManager().getTools().get("read_file").getId())
                            .isNotEqualTo(readCard.getId());
                }
                assertThat(Runner.resourceMgr().getTool(readCard.getId())
                        .invoke(Map.of("file_path", childDir + "/SKILL.md")).toString()).contains("V1");
            }
            SessionContextHolder.setCurrentSession("p");
            assertDeepAgentV1Tools(parent, parentDir);
        } finally {
            SessionContextHolder.clearCurrentSession();
        }
    }

    @Test
    void longBashOutputCanBeReadFromSandbox() throws Exception {
        Sandbox box = new Sandbox(null);
        var config = deepConfig(new Hub(temp.resolve("storage")));
        config.setSkillSandbox(SkillSandboxConfig.fixed(box.target));
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            String output = "head" + "x".repeat(4096) + "tail";
            Mockito.when(box.op.shell().executeCmd(anyString(), anyString(), anyInt(), isNull(), isNull(), any()))
                    .thenReturn(CompletableFuture.completedFuture(new ExecuteCmdResult(0, "",
                            ExecuteCmdData.builder().stdout(output).exitCode(0).build())));
            var result = deep.getTools().get("bash").invoke(Map.of("command", "pwd", "workdir", "/skills",
                    "max_output_chars", 100));
            String path = box.files.keySet().stream().filter(key -> key.endsWith(".txt") && key.contains("bash_"))
                    .findFirst().orElseThrow();
            assertThat(result.toString()).contains(path).doesNotContain(output);
            assertThat(deep.getTools().get("read_file").invoke(Map.of("file_path", path)).toString()).contains(output);
        }
    }

    @Test
    void sandboxToolFailuresNeverUseHostFilesOrCommands() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        Sandbox box = new Sandbox(null);
        var config = deepConfig(hub);
        config.setSkillSandbox(SkillSandboxConfig.sessions(session -> box.target));
        Path local = Files.writeString(temp.resolve("host.txt"), "host-only-content");
        try (DeepAgent deep = HarnessFactory.createDeepAgent(card(), config, null)) {
            deep.prepareSkillsAsync().toCompletableFuture().join();
            SessionContextHolder.setCurrentSession("test");
            var skillTool = deep.getTools().get("skill_tool");
            assertThat(skillTool.invoke(Map.of("skill_path", "/skills/translate")).toString())
                    .contains("not been installed");
            var read = deep.getTools().get("read_file");
            var bash = deep.getTools().get("bash");
            assertThat(read.invoke(Map.of("file_path", local.toString())).toString())
                    .contains("not been installed").doesNotContain("host-only-content");
            assertThat(bash.invoke(Map.of("command", "echo hello > marker.txt", "workdir", temp.toString()))
                    .toString()).contains("not been installed");
            assertThat(temp.resolve("marker.txt")).doesNotExist();
            deep.ensureSkillsInstalledAsync(box.target).toCompletableFuture().join();
            var fs = box.op.fs();
            Mockito.doReturn(CompletableFuture.failedFuture(new IOException("read offline"))).when(fs)
                    .readFile(anyString(), any(), isNull(), isNull(), isNull(), isNull(), anyInt(), isNull());
            Mockito.when(box.op.shell().executeCmd(anyString(), anyString(), anyInt(), isNull(), isNull(), any()))
                    .thenReturn(CompletableFuture.failedFuture(new IOException("shell offline")));
            assertThat(read.invoke(Map.of("file_path", local.toString())).toString())
                    .contains("read offline").doesNotContain("host-only-content");
            var command = Map.<String, Object>of("command", "pwd", "workdir", "/skills");
            assertThat(bash.invoke(command).toString()).contains("shell offline");
        } finally {
            SessionContextHolder.clearCurrentSession();
        }
    }

    @Test
    void differentMountPrefixesVerifyInventoryAndBytesWithoutWriting() throws Exception {
        Hub hub = new Hub(temp.resolve("storage"));
        var skill = hub.prepareAsync().toCompletableFuture().join().skills().get(0);
        Sandbox mounted = new Sandbox(skill.directory().getParent());
        ReActAgent agent = react();
        agent.setSkillRepository(hub);
        agent.setSkillSandbox(SkillSandboxConfig.fixed(mounted.target));
        try (var entries = Files.walk(skill.directory())) {
            for (Path p : entries.filter(Files::isRegularFile).toList()) {
                mounted.files.put("/skills/translate/" + skill.directory().relativize(p).toString().replace('\\',
                        '/'), Files.readAllBytes(p));
            }
        }
        mounted.hasExtraFile = true;
        assertThatThrownBy(() -> agent.prepareSkillsAsync()
                .toCompletableFuture().join()).hasStackTraceContaining("inventory");
        mounted.hasExtraFile = false;
        mounted.files.remove("/skills/translate/attachments/body.bin");
        assertThatThrownBy(() -> agent.prepareSkillsAsync()
                .toCompletableFuture().join()).hasStackTraceContaining("inventory");
        mounted.files.put("/skills/translate/attachments/body.bin", new byte[0]);
        assertThatThrownBy(() -> agent.prepareSkillsAsync()
                .toCompletableFuture().join()).hasStackTraceContaining("content differs");
        mounted.files.put("/skills/translate/attachments/body.bin", new byte[]{0, -1, 10});
        agent.prepareSkillsAsync().toCompletableFuture().join();
        assertThat(agent.findSkillNameByDocumentPath("/skills/translate/SKILL.md")).contains("translate");
        assertThat(mounted.writes.get()).isZero();
    }

    private static final class Sandbox {
        final Map<String, byte[]> files = new java.util.concurrent.ConcurrentHashMap<>();
        final Map<String, String> modes = new java.util.concurrent.ConcurrentHashMap<>();
        final AtomicInteger writes = new AtomicInteger();
        final SysOperation op = Mockito.mock(SysOperation.class);
        final SkillSandboxTarget target;
        volatile boolean shouldFailWrite;
        volatile boolean shouldFailPermissions;
        volatile boolean hasExtraFile;

        Sandbox(Path mountedRoot) {
            var fs = Mockito.mock(BaseFsOperation.class);
            var shell = Mockito.mock(BaseShellOperation.class);
            Mockito.when(op.getMode()).thenReturn(OperationMode.SANDBOX);
            Mockito.when(fs.getMode()).thenReturn(OperationMode.SANDBOX);
            Mockito.when(shell.getMode()).thenReturn(OperationMode.SANDBOX);
            Mockito.when(op.getOperation("fs")).thenReturn(fs);
            Mockito.when(op.getOperation("shell")).thenReturn(shell);
            Mockito.when(op.fs()).thenReturn(fs);
            Mockito.when(op.shell()).thenReturn(shell);
            Mockito.when(shell.executeCmd(anyString(), anyString(), anyInt(), isNull(), isNull(), any()))
                    .thenAnswer(call -> CompletableFuture.completedFuture(new ExecuteCmdResult(0, "",
                            ExecuteCmdData.builder().stdout(call.getArgument(1)).exitCode(0).build())));
            target = new SkillSandboxTarget("scope", UUID.randomUUID().toString(), op, mountedRoot, "/skills");
            mockWrites(fs);
            Mockito.when(fs.listFiles(anyString(), anyBoolean(), isNull(), any(), anyBoolean(), isNull(), isNull()))
                    .thenAnswer(call -> {
                        String dir = call.getArgument(0);
                        var items = new java.util.ArrayList<>(files.keySet()
                                .stream().filter(path -> path.startsWith(dir + "/"))
                                .map(path -> FileSystemItem.builder().path(path).build()).toList());
                        if (hasExtraFile) {
                            items.add(FileSystemItem.builder().path(dir + "/extra").build());
                        }
                        return CompletableFuture.completedFuture(new ListFilesResult(0, "",
                                FileSystemData.builder().listItems(items).totalCount(items.size()).build()));
                    });
            Mockito.when(fs.readFile(anyString(), any(), isNull(), isNull(), isNull(), isNull(), anyInt(), isNull()))
                    .thenAnswer(call -> {
                        byte[] bytes = files.get(call.getArgument(0, String.class));
                        Object content = call.getArgument(1) == BaseFsOperation.FileMode.TEXT
                                ? new String(bytes, StandardCharsets.UTF_8) : bytes;
                        var result = new ReadFileResult();
                        result.setData(ReadFileData.builder().content(content).build());
                        return CompletableFuture.completedFuture(result);
                    });
        }

        private void mockWrites(BaseFsOperation fs) {
            Mockito.when(fs.writeFile(anyString(), any(byte[].class), any(), anyBoolean(), anyBoolean(),
                    anyBoolean(), anyBoolean(), anyString(), isNull(), isNull())).thenAnswer(call -> {
                String path = call.getArgument(0);
                var result = new WriteFileResult();
                if (shouldFailWrite && path.endsWith("/scripts/demo.sh")) {
                    return CompletableFuture.failedFuture(new IOException("write offline"));
                } else {
                    files.put(path, call.getArgument(1));
                    if (shouldFailPermissions && "755".equals(call.getArgument(7))) {
                        result.setCode(1);
                    } else {
                        modes.put(path, call.getArgument(7));
                    }
                    writes.incrementAndGet();
                }
                return CompletableFuture.completedFuture(result);
            });
        }

    }

    private DeepAgentConfig deepConfig(Hub hub) {
        return DeepAgentConfig.builder().workspacePath(temp.toString())
                .skillDirectories(List.of(temp.resolve("local")
                        .toString())).remoteSkillRepositories(List.of(hub)).build();
    }

    private AgentCard card() {
        return new AgentCard(UUID.randomUUID().toString(), "skills", "test");
    }

    private ReActAgent react() {
        return configure(new ReActAgent(card()));
    }

    private ReActAgent configure(ReActAgent agent) {
        Runner.resourceMgr().addSysOperation(new SysOperationCard(id, OperationMode.LOCAL,
                LocalWorkConfig.builder().sandboxRoot(List.of(temp.toString())).build()));
        ReActAgentConfig config = new ReActAgentConfig();
        config.setSysOperationId(id);
        agent.configure(config);
        return agent;
    }

    private static SkillUseRail rail(DeepAgent deep) {
        var rails = deep.getRails().stream()
                .filter(SkillUseRail.class::isInstance).map(SkillUseRail.class::cast).toList();
        assertThat(rails).hasSize(1);
        return rails.get(0);
    }

    private Path local(String name) throws IOException {
        Path dir = Files.createDirectories(temp.resolve("local").resolve(name));
        Files.writeString(dir.resolve("SKILL.md"), doc(name, "local"));
        return dir;
    }

    private static String doc(String name, String description) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n" + description;
    }

    private record HubSelection(String resolvedRevision) implements AbstractRemoteSkillRepository.ResolvedSelection {
    }

    private static final class Hub extends AbstractRemoteSkillRepository<HubSelection> {
        private volatile String version = "V1";
        private boolean shouldOmitName;
        private final AtomicInteger checks = new AtomicInteger();
        private final CompletableFuture<Void> started = new CompletableFuture<>();
        private CompletableFuture<Void> release = CompletableFuture.completedFuture(null);

        Hub(Path storage) {
            super(storage);
        }

        protected void authenticate() {
            // The fixture supplies already trusted skill content.
        }
        protected HubSelection resolve() {
            checks.incrementAndGet();
            started.complete(null);
            release.join();
            return new HubSelection(version);
        }
        protected Map<String, String> download(HubSelection selection, CandidateFiles files) throws IOException {
            String revision = selection.resolvedRevision();
            if (revision.isEmpty()) {
                return Map.of();
            }
            String document = shouldOmitName ? "---\ndescription: " + revision + "\n---\n" + revision
                    : doc("translate", revision);
            files.write(Path.of("translate/SKILL.md"), document.getBytes(StandardCharsets.UTF_8));
            files.write(Path.of("translate/scripts/test.txt"), revision.getBytes(StandardCharsets.UTF_8));
            files.write(Path.of("translate/attachments/body.bin"), new byte[]{0, -1, 10});
            files.write(Path.of("translate/scripts/demo.sh"), "#!/bin/sh\npwd\n".getBytes(StandardCharsets.UTF_8),
                    true);
            if ("partial".equals(revision)) {
                files.write(Path.of("unregistered/SKILL.md"), doc("unregistered",
                        revision).getBytes(StandardCharsets.UTF_8));
                return Map.of("translate", "demo/translate", "unregistered", "demo/skip");
            }
            return Map.of("translate", "demo/translate");
        }
        protected void verify(HubSelection selection, Path staging) {
            // The fixture supplies already trusted skill content.
        }
    }
}

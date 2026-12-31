/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.skills.GitHubSkillRepository;
import com.openjiuwen.core.singleagent.skills.GitHubTree;
import com.openjiuwen.core.singleagent.skills.RemoteSkillUtil;
import com.openjiuwen.core.singleagent.skills.repository.PreparedSkill;
import com.openjiuwen.core.singleagent.skills.repository.RemoteSkillInstallation.Source;
import com.openjiuwen.core.singleagent.skills.repository.RemoteSkillInstallation;
import com.openjiuwen.core.singleagent.skills.repository.RemoteSkillRepository;
import com.openjiuwen.core.singleagent.skills.repository.SkillSandboxTarget;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.prompts.sections.SectionName;
import com.openjiuwen.harness.prompts.sections.SkillsSection;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.CodeTool;
import com.openjiuwen.harness.tools.FilesystemTools;
import com.openjiuwen.harness.tools.shell.bash.BashTool;
import com.openjiuwen.harness.tools.shell.bash.PermissionMode;
import com.openjiuwen.harness.tools.skills.ListSkillTool;
import com.openjiuwen.harness.tools.skills.SkillDescriptor;
import com.openjiuwen.harness.tools.skills.SkillTool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rail that manages skill prompt injection, local skill discovery and remote skill sync.
 *
 * @since 0.1.7
 */
public class SkillUseRail extends DeepAgentRail {

    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    public static final String SKILL_MODE_ALL = "all";
    public static final String SKILL_MODE_AUTO_LIST = "auto_list";
    private static final Set<String> VALID_SKILL_MODES =
            Set.of(SKILL_MODE_ALL, SKILL_MODE_AUTO_LIST);

    private final List<Path> skillDirs;
    private List<Path> remoteRoots = List.of();
    private List<RemoteSkillRepository> configuredSources = List.of();
    private final RemoteSkillInstallation remoteInstallation = new RemoteSkillInstallation(this::mountRemoteSkills);
    private CompletionStage<Void> initialPreparation;
    private final String skillMode;
    private final boolean enableCache;
    private final boolean includeTools;
    private final Set<String> enabledSkills;
    private final Set<String> disabledSkills;
    private final List<RemoteSkillSource> remoteSkillSources;

    /**
     * Host-supplied visibility policy applied on every read channel — the skills prompt
     * section, {@code list_skill} output and {@code skill_tool} lookups — with the identity
     * of the calling thread, so concurrent sessions on one shared rail never observe each
     * other's permissions. {@code null} keeps every statically configured skill visible.
     */
    private volatile SkillAccessFilter skillAccessFilter;

    /**
     * Immutable snapshot of the statically visible skills (enabled/disabled lists only),
     * swapped atomically by {@link #reloadSkills()}. Readers (skill_tool lookups via
     * {@link #getSkillsMeta()}) copy this list without locking, so it must never be
     * mutated in place — a shared rail serves concurrent sessions on one agent. The
     * {@link #skillAccessFilter} is NOT applied here; it is applied per principal by the
     * read channels through {@link #accessFiltered(List, Object)}.
     */
    private volatile List<SkillDescriptor> skills = List.of();
    private final Map<Path, SkillDescriptor> skillCache = new LinkedHashMap<>();
    private final Map<Path, Long> skillUpdatedAt = new LinkedHashMap<>();

    /**
     * Per-principal access-filter results, keyed by principal identity plus snapshot
     * identity; cleared whenever the snapshot is rescanned or the filter is replaced.
     */
    private final ConcurrentHashMap<String, List<SkillDescriptor>> accessCache =
            new ConcurrentHashMap<>();

    /** Serializes reload / clear mutations of {@code skills}, {@code skillCache} and {@code skillDirs}. */
    private final Object skillStateLock = new Object();
    private final Set<String> ownedToolNames = new LinkedHashSet<>();
    private final Set<String> ownedToolIds = new LinkedHashSet<>();
    private final Map<String, String> evolutionTexts = new LinkedHashMap<>();
    private String language = "cn";
    private DeepAgent ownerAgent;

    public SkillUseRail() {
        this("", SKILL_MODE_AUTO_LIST, true, true, null, null);
    }

    public SkillUseRail(String skillsDir) {
        this(skillsDir, SKILL_MODE_AUTO_LIST, true, true, null, null);
    }

    public SkillUseRail(List<String> skillDirectories, String skillMode) {
        this(skillDirectories, skillMode, null, null);
    }

    public SkillUseRail(
            List<String> skillDirectories,
            String skillMode,
            Iterable<String> enabledSkills,
            Iterable<String> disabledSkills) {
        this(skillDirectories, skillMode, enabledSkills, disabledSkills, List.of());
    }

    /**
     * Constructs a rail that can sync remote GitHub skill sources before local discovery.
     *
     * @param skillDirectories local skill directories
     * @param skillMode skill mode
     * @param enabledSkills enabled skill names
     * @param disabledSkills disabled skill names
     * @param remoteSkillSources GitHub skill sources to download during init
     */
    public SkillUseRail(
            List<String> skillDirectories,
            String skillMode,
            Iterable<String> enabledSkills,
            Iterable<String> disabledSkills,
            List<RemoteSkillSource> remoteSkillSources) {
        this(
                skillDirectories,
                skillMode,
                enabledSkills,
                disabledSkills,
                remoteSkillSources,
                true,
                true);
    }

    /**
     * Full constructor matching the 930 public surface used by DeepAgentDemo.
     *
     * @param skillDirectories local skill directories
     * @param skillMode skill mode
     * @param enabledSkills enabled skill names
     * @param disabledSkills disabled skill names
     * @param remoteSkillSources GitHub skill sources to download during init
     * @param enableCache whether to cache skill markdown
     * @param hasTools whether fallback read_file / code / bash may be registered
     */
    public SkillUseRail(
            List<String> skillDirectories,
            String skillMode,
            List<String> enabledSkills,
            List<String> disabledSkills,
            List<RemoteSkillSource> remoteSkillSources,
            boolean enableCache,
            boolean hasTools) {
        this(
                (Iterable<String>) skillDirectories,
                skillMode,
                enabledSkills,
                disabledSkills,
                remoteSkillSources,
                enableCache,
                hasTools);
    }

    public SkillUseRail(
            String skillsDir,
            String skillMode,
            boolean enableCache,
            boolean includeTools,
            Iterable<String> enabledSkills,
            Iterable<String> disabledSkills) {
        this(
                parseNameList(skillsDir),
                skillMode,
                enabledSkills,
                disabledSkills,
                List.of(),
                enableCache,
                includeTools);
    }

    private SkillUseRail(
            Iterable<String> skillDirectories,
            String skillMode,
            Iterable<String> enabledSkills,
            Iterable<String> disabledSkills,
            List<RemoteSkillSource> remoteSkillSources,
            boolean enableCache,
            boolean hasTools) {
        setPriority(100);
        String resolvedMode =
                skillMode == null || skillMode.isBlank() ? SKILL_MODE_AUTO_LIST : skillMode;
        if (!VALID_SKILL_MODES.contains(resolvedMode)) {
            throw new IllegalArgumentException("Unsupported skill_mode: " + skillMode);
        }
        this.skillDirs = normalizeSkillDirs(joinSkillDirectories(skillDirectories));
        this.skillMode = resolvedMode;
        this.enableCache = enableCache;
        this.includeTools = hasTools;
        this.enabledSkills = normalizeNameSet(enabledSkills);
        this.disabledSkills = normalizeNameSet(disabledSkills);
        this.remoteSkillSources = normalizeRemoteSources(remoteSkillSources);
    }

    /**
     * Copies the configured sources and filters for an independently initialized child agent.
     *
     * @return a rail with its own installation and tool state
     */
    public synchronized SkillUseRail copyForSubagent() {
        List<String> dirs;
        synchronized (skillStateLock) {
            dirs = skillDirs.stream().map(Path::toString).toList();
        }
        var copy = new SkillUseRail(dirs, skillMode,
                List.copyOf(enabledSkills), List.copyOf(disabledSkills), remoteSkillSources, enableCache, includeTools);
        copy.configuredSources = configuredSources;
        copy.skillAccessFilter = this.skillAccessFilter;
        copy.setPriority(getPriority());
        return copy;
    }

    @Override
    public void init(DeepAgent agent) {
        super.init(agent);
        ownerAgent = agent;
        if (agent != null && agent.deepConfig() != null) {
            language = agent.deepConfig().getLanguage();
        }
        List<RemoteSkillRepository> sources = agent == null || agent.deepConfig() == null
                || agent.deepConfig().getRemoteSkillRepositories() == null ? List.of()
                : agent.deepConfig().getRemoteSkillRepositories();
        List<RemoteSkillRepository> combined = new ArrayList<>(configuredSources);
        combined.addAll(sources);
        remoteInstallation.configureSandbox(agent == null || agent.deepConfig() == null ? null
                : agent.deepConfig().getSkillSandbox());
        setRemoteSources(combined);
        registerSkillTools(agent);
        registerFallbackTools(agent);
        syncRemoteSkills(agent);
        reloadSkills();
        initialPreparation = remoteInstallation.prepare(false);
    }

    @Override
    public void uninit(DeepAgent agent) {
        if (agent != null) {
            for (Object registered : agent.getRegisteredTools()) {
                if (registered instanceof Tool tool && ownedToolIds.contains(tool.getCard().getId())) {
                    agent.unregisterHarnessTool(tool);
                }
            }
        }
        remoteInstallation.detach();
        initialPreparation = null;
        accessCache.clear();
        synchronized (skillStateLock) {
            if (!remoteRoots.isEmpty()) {
                remoteRoots = List.of();
                skills = scanSkills();
            }
        }
        ownedToolNames.clear();
        ownedToolIds.clear();
    }

    @Override
    public void beforeInvoke(CallbackContext ctx) {
        reloadSkills();
    }

    @Override
    public void beforeModelCall(CallbackContext ctx) {
        reloadSkills();
        String resolvedLanguage = language;
        if (ctx != null) {
            resolvedLanguage = String.valueOf(ctx.getValues().getOrDefault("language", language));
        }
        applySkillsSection(ctx, buildSkillsSection(resolvedLanguage, ctx == null ? currentSession()
                : ctx.getValues().getOrDefault("session", currentSession())));
    }

    /**
     * Injects the skill prompt section using the owning DeepAgent when the context has no agent.
     *
     * @param context callback context from ReAct or a direct Demo call
     */
    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        reloadSkills();
        String resolvedLanguage = language;
        if (context != null
                && context.getExtra() != null
                && context.getExtra().get("language") != null) {
            resolvedLanguage = String.valueOf(context.getExtra().get("language"));
        }
        applySkillsSection(null, buildSkillsSection(resolvedLanguage, context == null ? currentSession()
                : context.getSession()));
    }

    /**
     * Returns the skills visible to the identity bound to the calling thread. Used by
     * {@code skill_tool} lookups, so a denied skill cannot be read by name.
     *
     * @return visible skill descriptors for the current principal
     */
    public List<SkillDescriptor> getSkillsMeta() {
        return new ArrayList<>(accessFiltered(skills, null));
    }

    public List<String> getSkillDirs() {
        synchronized (skillStateLock) {
            return scanRoots().stream().map(Path::toString).toList();
        }
    }

    public String getSkillMode() {
        return skillMode;
    }

    public Set<String> getEnabledSkills() {
        return new LinkedHashSet<>(enabledSkills);
    }

    /**
     * Installs a host-supplied visibility policy. The policy is applied on every read
     * channel (skills prompt section, {@code list_skill} output, {@code skill_tool}
     * lookups) with the identity of the calling thread, so the change takes effect
     * immediately — no snapshot reload is required.
     *
     * @param filter access filter, or {@code null} to remove it
     */
    public void setSkillAccessFilter(SkillAccessFilter filter) {
        this.skillAccessFilter = filter;
        accessCache.clear();
    }

    /**
     * Returns the installed access filter.
     *
     * @return the filter, or {@code null} when none is installed
     */
    public SkillAccessFilter getSkillAccessFilter() {
        return skillAccessFilter;
    }

    public void prependSkillDirs(List<String> dirs) {
        List<Path> normalized = normalizeSkillDirs(dirs == null ? "" : String.join(",", dirs));
        synchronized (skillStateLock) {
            skillDirs.removeAll(normalized);
            skillDirs.addAll(0, normalized);
            clearSkillsLocked();
        }
    }

    public void removeSkillDirs(List<String> dirs) {
        List<Path> normalized = normalizeSkillDirs(dirs == null ? "" : String.join(",", dirs));
        synchronized (skillStateLock) {
            skillDirs.removeAll(normalized);
            clearSkillsLocked();
        }
    }

    private List<Path> scanRoots() {
        List<Path> roots = new ArrayList<>(skillDirs);
        roots.addAll(remoteRoots);
        return roots;
    }

    /**
     * Replaces the framework-managed sources for the next prepare or refresh.
     *
     * @param repositories remote sources in selection order
     */
    public synchronized void configureRemoteRepositories(List<RemoteSkillRepository> repositories) {
        setRemoteSources(repositories);
        configuredSources = List.copyOf(repositories);
    }

    private synchronized void setRemoteSources(List<RemoteSkillRepository> repositories) {
        for (RemoteSkillRepository repo : repositories) {
            if (repo instanceof GitHubSkillRepository github
                    && remoteSkillSources.stream().anyMatch(old -> github.selects(old.toGitHubTree()))) {
                throw new IllegalArgumentException("Duplicate legacy and remote GitHub skill source");
            }
        }
        remoteInstallation.configure(repositories);
        initialPreparation = null;
    }

    /**
     * Prepares or refreshes the configured remote sources.
     *
     * @param shouldRefresh whether to recheck the remote repositories
     * @return completion after the Rail updates discovery
     */
    public synchronized CompletionStage<Void> prepareRemoteSkills(boolean shouldRefresh) {
        if (!shouldRefresh && initialPreparation != null) {
            CompletionStage<Void> initial = initialPreparation;
            initialPreparation = null;
            return initial;
        }
        initialPreparation = null;
        return remoteInstallation.prepare(shouldRefresh);
    }

    /**
     * Installs the prepared remote skills into an authorized sandbox.
     *
     * @param target concrete sandbox authorized by the application
     * @return completion after target files are verified
     */
    public CompletionStage<Void> ensureSkillsInstalledAsync(SkillSandboxTarget target) {
        return remoteInstallation.ensure(target);
    }

    private Optional<String> executionDirectory(SkillDescriptor skill, Object session) {
        return remoteInstallation.executionDirectory(Path.of(skill.directory()), session);
    }

    private String documentPath(SkillDescriptor skill, Object session) {
        return executionDirectory(skill, session).map(path -> path + "/SKILL.md")
                .orElseGet(() -> Path.of(skill.directory(), "SKILL.md").toString());
    }

    /**
     * Looks up the Skill sandbox operation for the current session.
     *
     * @return the authorized, installed operation when a sandbox is configured
     */
    public Optional<SysOperation> currentSandboxOperation() {
        return remoteInstallation.currentTarget(currentSession()).map(SkillSandboxTarget::operation);
    }

    private static Object currentSession() {
        return com.openjiuwen.core.session.SessionContextHolder.getCurrentSession();
    }

    private List<SkillDescriptor> visibleSkills() {
        return visibleSkills(currentSession());
    }

    private List<SkillDescriptor> visibleSkills(Object session) {
        return accessFiltered(skills, session).stream()
                .map(skill -> executionDirectory(skill, session)
                        .map(dir -> new SkillDescriptor(skill.name(), skill.description(), dir, skill.metadata()))
                        .orElse(skill)).toList();
    }

    private void mountRemoteSkills(List<Source> previous, List<Source> candidate, boolean isSandbox)
            throws IOException {
        Map<String, PreparedSkill> expected = RemoteSkillInstallation.index(candidate);
        for (PreparedSkill skill : expected.values()) {
            if ((!enabledSkills.isEmpty() && !enabledSkills.contains(skill.name()))
                    || disabledSkills.contains(skill.name())) {
                throw new IllegalStateException("Required skill filtered by Rail: " + skill.name());
            }
            SysOperation op = getSysOperation() instanceof SysOperation sys ? sys : null;
            if (!isSandbox && op != null && op.getMode() == OperationMode.SANDBOX) {
                throw new IOException("Missing sandbox filesystem mapping for " + skill.directory());
            }
        }
        synchronized (skillStateLock) {
            List<Path> old = remoteRoots;
            var oldCache = new LinkedHashMap<>(skillCache);
            var oldTimes = new LinkedHashMap<>(skillUpdatedAt);
            boolean isPublished = false;
            remoteRoots = candidate.stream().map(source -> source.prepared().scanRoot()).toList();
            try {
                List<SkillDescriptor> scanned = scanSkills();
                for (SkillDescriptor descriptor : skillCache.values()) {
                    PreparedSkill item = expected.get(descriptor.name());
                    if (item != null && !item.directory().equals(Path.of(descriptor.directory()))) {
                        throw RemoteSkillInstallation.conflict(item, Path.of(descriptor.directory()));
                    }
                }
                verifyMounted(scanned, expected);
                skills = scanned;
                isPublished = true;
            } finally {
                if (!isPublished) {
                    remoteRoots = old;
                    skillCache.clear();
                    skillCache.putAll(oldCache);
                    skillUpdatedAt.clear();
                    skillUpdatedAt.putAll(oldTimes);
                }
            }
        }
    }

    private static void verifyMounted(List<SkillDescriptor> scanned, Map<String, PreparedSkill> expected) {
        Map<String, String> actual = new LinkedHashMap<>();
        scanned.forEach(skill -> actual.put(skill.name(), skill.directory()));
        for (PreparedSkill item : expected.values()) {
            if (!item.directory().toString().equals(actual.get(item.name()))) {
                throw new IllegalStateException("Rail cannot discover " + item.name() + " at " + item.directory());
            }
        }
    }

    public void reloadSkills() {
        synchronized (skillStateLock) {
            skills = scanSkills();
        }
    }

    private List<SkillDescriptor> scanSkills() {
        if (!enableCache) {
            skillCache.clear();
            skillUpdatedAt.clear();
        }
        refreshSkillsIncrementally();
        accessCache.clear();
        return List.copyOf(filterSkills(collectSkillsInOrder()));
    }

    public void clearSkills() {
        synchronized (skillStateLock) {
            clearSkillsLocked();
        }
    }

    private void clearSkillsLocked() {
        skillCache.clear();
        skillUpdatedAt.clear();
        accessCache.clear();
        skills = List.of();
    }

    public Set<String> getOwnedToolNames() {
        return new LinkedHashSet<>(ownedToolNames);
    }

    public Set<String> getOwnedToolIds() {
        return new LinkedHashSet<>(ownedToolIds);
    }

    public boolean isIncludeTools() {
        return includeTools;
    }

    /**
     * Returns whether fallback read_file / code / bash registration is enabled.
     *
     * @return {@code true} when fallback tools may be registered
     */
    public boolean hasTools() {
        return includeTools;
    }

    /**
     * Returns the configured remote GitHub skill sources.
     *
     * @return immutable remote skill sources, never {@code null}
     */
    public List<RemoteSkillSource> remoteSkillSources() {
        return remoteSkillSources;
    }

    /**
     * Returns model-visible names of tools this rail registered.
     * Internal resource IDs are available through {@link #getOwnedToolIds()}.
     *
     * @return registered tool names in registration order
     * @since 0.1.17
     */
    public List<String> registeredToolNames() {
        return new ArrayList<>(ownedToolNames);
    }

    /**
     * Builds the skill prompt text for the given mode without mutating rail state.
     *
     * @param promptLanguage prompt language
     * @param mode skill mode
     * @param selectedSkills unused selected skills, accepted for 930 call sites
     * @return prompt text
     */
    public String buildSkillPrompt(String promptLanguage, String mode, List<?> selectedSkills) {
        String resolvedMode = mode == null || mode.isBlank() ? skillMode : mode;
        if (SKILL_MODE_AUTO_LIST.equals(resolvedMode)) {
            return SkillsSection.buildAutoListModeSkillPrompt(promptLanguage);
        }
        List<String> lines = new ArrayList<>();
        int index = 0;
        for (SkillDescriptor skill : accessFiltered(skills, currentSession())) {
            lines.add(
                    SkillsSection.buildSkillLine(
                            index++,
                            skill.name(),
                            getSkillDescription(skill),
                            documentPath(skill, currentSession()),
                            skill.metadata()));
        }
        return SkillsSection.buildAllModeSkillPrompt(
                SkillsSection.buildSkillLines(lines), promptLanguage);
    }

    public Map<String, String> getEvolutionTexts() {
        return new LinkedHashMap<>(evolutionTexts);
    }

    private void applySkillsSection(CallbackContext ctx, Optional<PromptSection> section) {
        if (ctx != null) {
            if (section.isEmpty()) {
                ctx.put(SectionName.SKILLS, null);
            } else {
                ctx.put("skills_section", section.get());
                ctx.put("skills", dumpSkills(ctx.getValues().getOrDefault("session", currentSession())));
            }
        }
        SystemPromptBuilder builder = resolvePromptBuilder(ctx);
        if (builder == null) {
            return;
        }
        builder.removeSection(SectionName.SKILLS);
        if (remoteInstallation.usesSessionTargets() && section.isPresent()) {
            var template = section.get();
            builder.addSection(new PromptSection(template.getName(), Map.of(), template.getPriority()) {
                @Override
                public String render(String language) {
                    return buildSkillsSection(language,
                            currentSession()).map(value -> value.render(language)).orElse("");
                }
            });
        } else {
            section.ifPresent(builder::addSection);
        }
    }

    private void registerSkillTools(DeepAgent agent) {
        if (agent == null) {
            return;
        }
        SkillTool skillTool = new SkillTool(this::getSkillsMeta, skill -> executionDirectory(skill, currentSession()));
        registerSkillToolInstance(agent, skillTool);
        if (!SKILL_MODE_AUTO_LIST.equals(skillMode)) {
            return;
        }
        ListSkillTool listSkillTool = new ListSkillTool(this::visibleSkills);
        registerSkillToolInstance(agent, listSkillTool);
    }

    private void registerSkillToolInstance(DeepAgent agent, Tool tool) {
        // Skill suppliers belong to this rail; equal schemas do not imply shared instances.
        tool.getCard().setId(tool.getCard().getName() + "-" + UUID.randomUUID());
        agent.registerTool(tool);
        ownedToolNames.add(tool.getCard().getName());
        ownedToolIds.add(tool.getCard().getId());
    }

    private void registerFallbackTools(DeepAgent agent) {
        if (!shouldRegisterFallbackTools(agent)) {
            return;
        }
        java.util.function.Supplier<SysOperation> sandboxTarget = this::resolveSandboxTarget;
        String workspaceRoot = resolveWorkspaceRoot(agent);
        registerOwnedTool(agent, new FilesystemTools.ReadFileTool(workspaceRoot, true, sandboxTarget));
        registerOwnedTool(agent, new CodeTool(null));
        Object operation = getSysOperation();
        // The tool body runs on a shared worker thread, where the current directory is not the one of the
        // agent, so the workspace is handed to it instead of being looked up when a command runs.
        registerOwnedTool(agent, new BashTool(operation instanceof SysOperation sysOperation ? sysOperation : null,
                PermissionMode.AUTO, sandboxTarget, workspaceRoot));
    }

    private SysOperation resolveSandboxTarget() {
        SysOperation skillSandbox = currentSandboxOperation().orElse(null);
        if (skillSandbox != null) {
            return skillSandbox;
        }
        Object operation = getSysOperation();
        if (operation instanceof SysOperation sysOperation && sysOperation.getMode() == OperationMode.SANDBOX) {
            return sysOperation;
        }
        return null;
    }

    private boolean shouldRegisterFallbackTools(DeepAgent agent) {
        if (!includeTools || agent == null) {
            return false;
        }
        DeepAgentConfig config = agent.deepConfig();
        List<Object> rails = config == null ? null : config.getRails();
        if (rails == null) {
            return true;
        }
        for (Object rail : rails) {
            if (rail instanceof SysOperationRail) {
                return false;
            }
        }
        return true;
    }

    private void registerOwnedTool(DeepAgent agent, Tool tool) {
        if (tool == null || tool.getCard() == null) {
            return;
        }
        String toolId = tool.getCard().getId();
        String toolName = tool.getCard().getName();
        boolean hasSandbox = agent.deepConfig() != null && agent.deepConfig().getSkillSandbox() != null;
        if (hasSandbox && (tool instanceof FilesystemTools.ReadFileTool || tool instanceof BashTool)) {
            toolName = toolId;
            tool.getCard().setName(toolName);
        }
        if (isAbilityPresent(agent, toolName) || isAbilityPresent(agent, toolId)) {
            return;
        }
        if (hasSandbox) {
            toolId = toolId + "-" + UUID.randomUUID();
            tool.getCard().setId(toolId);
        }
        agent.registerTool(tool);
        ownedToolNames.add(toolName);
        ownedToolIds.add(toolId);
    }

    private static boolean isAbilityPresent(DeepAgent agent, String name) {
        if (name == null
                || agent.getAgent() == null
                || agent.getAgent().getAbilityManager() == null) {
            return false;
        }
        return agent.getAgent().getAbilityManager().get(name).isPresent();
    }

    private static String resolveWorkspaceRoot(DeepAgent agent) {
        if (agent.getWorkspace() == null || agent.getWorkspace().root() == null) {
            return "./";
        }
        return agent.getWorkspace().root().toString();
    }

    private SystemPromptBuilder resolvePromptBuilder(CallbackContext ctx) {
        if (ctx != null && ctx.getAgent() != null) {
            Object react = ctx.getAgent().reactAgent();
            if (react instanceof ReActAgent reactAgent) {
                return reactAgent.getPromptBuilder();
            }
        }
        if (ownerAgent != null && ownerAgent.getAgent() != null) {
            return ownerAgent.getAgent().getPromptBuilder();
        }
        return null;
    }

    private Optional<PromptSection> buildSkillsSection(String resolvedLanguage, Object session) {
        if (SKILL_MODE_ALL.equals(skillMode)) {
            List<String> lines = new ArrayList<>();
            int index = 0;
            for (SkillDescriptor skill : accessFiltered(skills, session)) {
                lines.add(
                        SkillsSection.buildSkillLine(
                                index++,
                                skill.name(),
                                getSkillDescription(skill),
                                documentPath(skill, session)));
            }
            return SkillsSection.buildSkillsSection(
                    SkillsSection.buildSkillLines(lines), resolvedLanguage, SKILL_MODE_ALL);
        }
        return SkillsSection.buildSkillsSection("", resolvedLanguage, SKILL_MODE_AUTO_LIST);
    }

    private String getSkillDescription(SkillDescriptor skill) {
        String base = skill.description() == null ? "" : skill.description();
        String extra = evolutionTexts.get(skill.name());
        if (extra == null || extra.isBlank()) {
            return base;
        }
        return base + "\n" + extra;
    }

    private void refreshSkillsIncrementally() {
        Set<Path> discovered = new LinkedHashSet<>();
        for (Path root : scanRoots()) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (var stream = Files.list(root)) {
                List<Path> children =
                        stream.filter(Files::isDirectory)
                                .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                                .toList();
                for (Path child : children) {
                    Path skillMd = child.resolve("SKILL.md");
                    if (!Files.isRegularFile(skillMd)) {
                        continue;
                    }
                    Path key = child.toAbsolutePath().normalize();
                    discovered.add(key);
                    long updatedAt = Files.getLastModifiedTime(skillMd).toMillis();
                    if (!skillCache.containsKey(key)
                            || skillUpdatedAt.getOrDefault(key, -1L) != updatedAt) {
                        SkillDescriptor descriptor = loadSkill(child, skillMd);
                        skillCache.put(key, descriptor);
                        skillUpdatedAt.put(key, updatedAt);
                    }
                }
            } catch (IOException ignored) {
                // Python implementation logs and skips unreadable skill roots.
            }
        }
        skillCache.keySet().removeIf(path -> !discovered.contains(path));
        skillUpdatedAt.keySet().removeIf(path -> !discovered.contains(path));
    }

    private SkillDescriptor loadSkill(Path skillDir, Path skillMd) {
        try {
            String text = Files.readString(skillMd, StandardCharsets.UTF_8);
            SkillFrontMatter frontMatter = parseSkillFrontMatter(text);
            String source = normalizedSkillSource(frontMatter.source());
            String name =
                    frontMatter.name() == null || frontMatter.name().isBlank()
                            ? skillDir.getFileName().toString()
                            : frontMatter.name();
            String id =
                    frontMatter.id() == null || frontMatter.id().isBlank()
                            ? source + "/" + name
                            : frontMatter.id();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("source", source);
            metadata.put("id", id);
            if (frontMatter.isProtectedSkill()) {
                metadata.put("protected", true);
            }
            return new SkillDescriptor(
                    name,
                    frontMatter.description(),
                    skillDir.toAbsolutePath().normalize().toString(),
                    metadata);
        } catch (IOException exception) {
            return new SkillDescriptor(
                    skillDir.getFileName().toString(),
                    "Skill located in " + skillDir,
                    skillDir.toAbsolutePath().normalize().toString(),
                    Map.of(
                            "source",
                            "filesystem",
                            "id",
                            "filesystem/" + skillDir.getFileName().toString()));
        }
    }

    private record SkillFrontMatter(
            String name, String description, String id, String source, boolean isProtectedSkill) {}

    private static SkillFrontMatter parseSkillFrontMatter(String text) {
        if (text == null || !text.startsWith("---")) {
            return new SkillFrontMatter(null, "", null, null, false);
        }
        List<String> lines = text.lines().toList();
        int endIndex = -1;
        for (int index = 1; index < lines.size(); index++) {
            if ("---".equals(lines.get(index).trim())) {
                endIndex = index;
                break;
            }
        }
        if (endIndex < 0) {
            return new SkillFrontMatter(null, "", null, null, false);
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (int index = 1; index < endIndex; index++) {
            String line = lines.get(index);
            int separator = line.indexOf(':');
            if (separator <= 0) {
                continue;
            }
            values.put(
                    line.substring(0, separator).strip(),
                    line.substring(separator + 1).strip().replaceAll("^['\"]|['\"]$", ""));
        }
        return new SkillFrontMatter(
                values.get("name"),
                values.getOrDefault("description", ""),
                values.get("id"),
                values.get("source"),
                Boolean.parseBoolean(values.getOrDefault("protected", "false")));
    }

    private static String normalizedSkillSource(String source) {
        if ("classpath".equalsIgnoreCase(source) || "workspace".equalsIgnoreCase(source)) {
            return source.toLowerCase(java.util.Locale.ROOT);
        }
        return "filesystem";
    }

    private static String loadDescription(Path skillMd) throws IOException {
        return parseSkillFrontMatter(Files.readString(skillMd, StandardCharsets.UTF_8))
                .description();
    }

    private List<SkillDescriptor> collectSkillsInOrder() {
        Map<String, SkillDescriptor> byName = new LinkedHashMap<>();
        for (SkillDescriptor skill : skillCache.values()) {
            byName.putIfAbsent(skill.name(), skill);
        }
        return new ArrayList<>(byName.values());
    }

    private List<SkillDescriptor> filterSkills(List<SkillDescriptor> candidates) {
        List<SkillDescriptor> result = new ArrayList<>();
        for (SkillDescriptor skill : candidates) {
            if (!enabledSkills.isEmpty() && !enabledSkills.contains(skill.name())) {
                continue;
            }
            if (disabledSkills.contains(skill.name())) {
                continue;
            }
            result.add(skill);
        }
        return result;
    }

    /**
     * Applies {@link #skillAccessFilter} to a snapshot read with the identity of the
     * calling thread. Results are cached per principal and per snapshot, so repeated
     * {@code list_skill} calls of one principal stay stable while concurrent sessions
     * on one shared rail never observe each other's permissions.
     *
     * @param snapshot statically visible skills of the current snapshot
     * @param explicitSession session already resolved by the caller, or {@code null} to
     *         fall back to {@link com.openjiuwen.core.session.SessionContextHolder}
     * @return skills accessible to the current principal
     */
    private List<SkillDescriptor> accessFiltered(List<SkillDescriptor> snapshot, Object explicitSession) {
        SkillAccessFilter filter = skillAccessFilter;
        if (filter == null) {
            return snapshot;
        }
        SkillAccessContext context = accessContext(explicitSession);
        String key = principalKey(context) + "@" + Integer.toHexString(System.identityHashCode(snapshot));
        return accessCache.computeIfAbsent(key, ignored -> applyAccessFilter(filter, context, snapshot));
    }

    private List<SkillDescriptor> applyAccessFilter(
            SkillAccessFilter filter, SkillAccessContext context, List<SkillDescriptor> snapshot) {
        List<SkillDescriptor> result = new ArrayList<>();
        for (SkillDescriptor skill : snapshot) {
            if (isAccessible(context, skill)) {
                result.add(skill);
            }
        }
        return List.copyOf(result);
    }

    private SkillAccessContext accessContext(Object explicitSession) {
        TenantContext tenant = TenantContextHolder.getCurrentTenant();
        Object session = explicitSession != null ? explicitSession : currentSession();
        if (tenant == null && session == null) {
            return SkillAccessContext.NONE;
        }
        return new SkillAccessContext(tenant, session);
    }

    private static String principalKey(SkillAccessContext context) {
        if (context == null || (context.tenant() == null && context.session() == null)) {
            return "none";
        }
        String tenantId = context.tenant() == null ? "-" : String.valueOf(context.tenant().getTenantId());
        String sessionKey = context.session() == null
                ? "-" : Integer.toHexString(System.identityHashCode(context.session()));
        return tenantId + "/" + sessionKey;
    }

    private boolean isAccessible(SkillAccessContext context, SkillDescriptor skill) {
        SkillAccessFilter filter = skillAccessFilter;
        if (filter == null) {
            return true;
        }
        try {
            return filter.canAccess(context, skill);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException exception) {
            LOGGER.warn("[SkillUseRail] skill '{}' denied because the access filter failed: {}",
                    skill.name(), exception.getMessage(), exception);
            return false;
        }
    }

    private List<Map<String, Object>> dumpSkills(Object session) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (SkillDescriptor skill : visibleSkills(session)) {
            result.add(skill.asMap());
        }
        return result;
    }

    private void syncRemoteSkills(DeepAgent deepAgent) {
        if (remoteSkillSources.isEmpty()) {
            return;
        }
        Path targetRoot = resolveRemoteTargetRoot(deepAgent);
        for (RemoteSkillSource source : remoteSkillSources) {
            uploadRemoteSkill(deepAgent, source, targetRoot);
        }
    }

    /**
     * Downloads one remote skill source into {@code targetRoot}. Tests may override this to avoid
     * real GitHub access.
     *
     * @param deepAgent owning agent
     * @param source remote source
     * @param targetRoot local directory that later skill discovery will scan
     */
    protected void uploadRemoteSkill(
            DeepAgent deepAgent, RemoteSkillSource source, Path targetRoot) {
        RemoteSkillUtil remoteSkillUtil = new RemoteSkillUtil(resolveOwnerId(deepAgent));
        remoteSkillUtil.uploadSkillFromGitHub(
                source.toGitHubTree(), targetRoot.toString(), source.token());
    }

    private Path resolveRemoteTargetRoot(DeepAgent deepAgent) {
        synchronized (skillStateLock) {
            if (!skillDirs.isEmpty()) {
                return skillDirs.get(0);
            }
            Path targetRoot = defaultRemoteTargetRoot(deepAgent);
            skillDirs.add(targetRoot);
            return targetRoot;
        }
    }

    private static Path defaultRemoteTargetRoot(DeepAgent deepAgent) {
        if (deepAgent != null
                && deepAgent.getWorkspace() != null
                && deepAgent.getWorkspace().root() != null) {
            return deepAgent.getWorkspace().root().resolve("skills");
        }
        return Path.of("skills").toAbsolutePath().normalize();
    }

    private static String resolveOwnerId(DeepAgent deepAgent) {
        if (deepAgent == null
                || deepAgent.getCard() == null
                || deepAgent.getCard().getId() == null) {
            return "";
        }
        return deepAgent.getCard().getId();
    }

    private static String joinSkillDirectories(Iterable<String> skillDirectories) {
        if (skillDirectories == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (String directory : skillDirectories) {
            if (directory != null && !directory.isBlank()) {
                parts.add(directory.trim());
            }
        }
        return String.join(",", parts);
    }

    private static List<RemoteSkillSource> normalizeRemoteSources(List<RemoteSkillSource> sources) {
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }
        return List.copyOf(sources);
    }

    private static List<Path> normalizeSkillDirs(String raw) {
        List<Path> result = new ArrayList<>();
        for (String item : parseNameList(raw)) {
            result.add(Path.of(item).toAbsolutePath().normalize());
        }
        return result;
    }

    private static Set<String> normalizeNameSet(Iterable<String> raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw == null) {
            return result;
        }
        for (String item : raw) {
            result.addAll(parseNameList(item));
        }
        return result;
    }

    private static List<String> parseNameList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String normalized = raw.replace(';', ',');
        List<String> result = new ArrayList<>();
        for (String part : normalized.split(",")) {
            String item = part.trim();
            if (!item.isBlank()) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * GitHub skill source accepted by the 930 {@code SkillUseRail} constructor.
     *
     * @param owner repository owner
     * @param repo repository name
     * @param ref git ref, defaults to {@code HEAD}
     * @param directory optional path inside the repository
     * @param token optional GitHub token
     * @since 2026-09-11
     */
    public record RemoteSkillSource(
            String owner, String repo, String ref, String directory, String token) {
        public RemoteSkillSource {
            owner = normalizeRequired(owner, "owner");
            repo = normalizeRequired(repo, "repo");
            ref = ref == null || ref.isBlank() ? "HEAD" : ref.trim();
            directory = normalizeDirectory(directory);
            token = token == null ? "" : token.trim();
        }

        GitHubTree toGitHubTree() {
            return new GitHubTree(owner, repo, ref, directory);
        }

        private static String normalizeRequired(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("remote skill " + field + " must not be blank");
            }
            String normalized = value.trim();
            if (normalized.contains("/") || normalized.contains("\\")) {
                throw new IllegalArgumentException(
                        "remote skill " + field + " must be a single path segment");
            }
            return normalized;
        }

        private static String normalizeDirectory(String value) {
            if (value == null || value.isBlank()) {
                return "";
            }
            String normalized = value.trim().replace('\\', '/');
            try {
                Path path = Path.of(normalized);
                if (isUnsafeDirectory(path, normalized)) {
                    throw new IllegalArgumentException(
                            "remote skill directory must stay within the repository");
                }
                return normalized;
            } catch (InvalidPathException ex) {
                throw new IllegalArgumentException(
                        "remote skill directory is invalid: " + value, ex);
            }
        }

        private static boolean isUnsafeDirectory(Path path, String normalized) {
            return path.isAbsolute()
                    || normalized.startsWith("../")
                    || "..".equals(normalized)
                    || normalized.contains("/../")
                    || normalized.endsWith("/..");
        }
    }
}

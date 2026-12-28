/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.skillauthorization.GrantDecision;
import com.openjiuwen.harness.security.skillauthorization.GrantStatus;
import com.openjiuwen.harness.security.skillauthorization.SkillApprovalAction;
import com.openjiuwen.harness.security.skillauthorization.SkillApprovalCard;
import com.openjiuwen.harness.security.skillauthorization.SkillAuthorizationContext;
import com.openjiuwen.harness.security.skillauthorization.SkillAuthorizationContexts;
import com.openjiuwen.harness.security.skillauthorization.SkillGrant;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStores;
import com.openjiuwen.harness.security.skillauthorization.SkillManifest;
import com.openjiuwen.harness.security.skillauthorization.SkillManifestLoader;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionComposer;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionDiff;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionSchema;
import com.openjiuwen.harness.security.skillauthorization.SkillTrustLevel;
import com.openjiuwen.harness.tools.skills.SkillDescriptor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Skill load gate: asks the user to approve the permissions a skill declares, activates the approved overlay once
 * the skill body loaded, and retires it when the skill completes. Runs before the permission rail
 * ({@code priority = 95}, against {@code 90}).
 *
 * <p>Only a declaration that changes the permissions in force opens an approval. A skill that declares nothing,
 * a declaration that changes nothing, and a skill whose base policy already denies the skill tool never produce a
 * grant. A declaration of valid {@code low} risk is approved automatically. Every other change is shown to the
 * user as a card that lists what it relaxes, what it restricts and what a {@code deny} blocked.</p>
 *
 * <p>Decision sources are injected. Without a {@link PermissionEngine} the base denial check is unavailable; the
 * gate then steps aside for the main agent, so the regular permission rail decides, and the skill is not loaded
 * under a grant (fail closed).</p>
 *
 * <p>Mirrors {@code skill_authorization_rail.py} in {@code openjiuwen/harness/rails/skills}.</p>
 *
 * @since 2026-12-26
 */
public class SkillAuthorizationRail extends BaseInterruptRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillAuthorizationRail.class);

    /**
     * Scope id of the main agent; each child agent has a scope of its own.
     */
    public static final String MAIN_AGENT_SCOPE_ID = "main";

    /**
     * Session state key of the approval contexts waiting for an answer, by tool call id.
     */
    public static final String PENDING_SKILL_APPROVAL_CONTEXT_KEY = "jiuwenswarm_pending_skill_approval_contexts";
    private static final String GATE_LOG_TAG = "gate";
    private static final List<String> FILE_GUARD_AXES = List.of("read", "write", "exec");
    private static final Set<String> GATE_TOOLS = Set.of(SkillLifecycleEvents.SKILL_TOOL_NAME,
            SkillLifecycleEvents.SKILL_COMPLETE_TOOL_NAME);
    private static final Object POLICY_EVALUATION_FAILED = new Object();
    private static final Object POLICY_ALLOWED = new Object();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PermissionEngine engine;
    private final SkillResolver skillResolver;
    private final TrustResolver trustResolver;
    private final SkillIdentityRefresher skillIdentityRefresher;
    private final ConfigProvider configProvider;
    private final SessionConfigMerger sessionConfigMerger;
    private final SceneBypass sceneBypass;
    private final String agentScopeId;
    private final DenyConfigProvider denyConfigProvider;
    private final Map<String, CachedManifest> manifestCache = new ConcurrentHashMap<>();
    private final ThreadLocal<SkillAuthorizationContexts.Binding> invokeBinding = new ThreadLocal<>();
    private SkillGrantStore grantStore;

    private SkillAuthorizationRail(Builder builder) {
        super(GATE_TOOLS);
        setPriority(95);
        this.engine = builder.engine;
        this.skillResolver = builder.skillResolver;
        this.trustResolver = builder.trustResolver != null ? builder.trustResolver
                : buildDefaultTrustResolver(builder.prebuiltDirsProvider, builder.builtinDirsProvider);
        this.skillIdentityRefresher = builder.skillIdentityRefresher;
        this.grantStore = builder.grantStore;
        this.configProvider = builder.configProvider != null ? builder.configProvider : Map::of;
        this.sessionConfigMerger = builder.sessionConfigMerger != null ? builder.sessionConfigMerger
                : (config, sessionId) -> config;
        this.sceneBypass = builder.sceneBypass;
        this.agentScopeId = builder.agentScopeId != null && !builder.agentScopeId.isBlank()
                ? builder.agentScopeId : MAIN_AGENT_SCOPE_ID;
        this.denyConfigProvider = builder.denyConfigProvider;
    }

    /**
     * Authorization scope the gate works in.
     */
    public record AuthorizationScope(String sessionId, String agentScopeId) {
    }

    /**
     * Where a skill lives: its directory, its source label and its version.
     */
    public record SkillLocation(Path directory, String source, String version) {
    }

    /**
     * Resolves a skill name to its location.
     */
    @FunctionalInterface
    public interface SkillResolver {
        /**
         * Resolves a skill.
         *
         * @param skillName name of the skill
         * @return the location, or an empty optional when the skill is unknown
         */
        Optional<SkillLocation> resolve(String skillName);
    }

    /**
     * Decides the trust of a skill directory.
     */
    @FunctionalInterface
    public interface TrustResolver {
        /**
         * Decides the trust of a skill directory.
         *
         * @param skillDir directory of the skill
         * @return the trust marker
         */
        SkillTrustLevel resolve(Path skillDir);
    }

    /**
     * Refreshes external identity information of a skill before the manifest is read.
     */
    @FunctionalInterface
    public interface SkillIdentityRefresher {
        /**
         * Refreshes the identity of a skill. A failure is logged and changes nothing.
         *
         * @param skillName name of the skill
         */
        void refresh(String skillName);
    }

    /**
     * Supplies the permissions configuration the decision is made against.
     */
    @FunctionalInterface
    public interface ConfigProvider {
        /**
         * Supplies the configuration.
         *
         * @return the permissions configuration
         */
        Map<String, Object> get();
    }

    /**
     * Merges the session overlay of a session into the global permissions.
     */
    @FunctionalInterface
    public interface SessionConfigMerger {
        /**
         * Merges the session overlay.
         *
         * @param config global permissions configuration
         * @param sessionId session whose overlay is merged, or {@code null}
         * @return the merged configuration
         */
        Map<String, Object> merge(Map<String, Object> config, String sessionId);
    }

    /**
     * Reports whether a dedicated decision scene of the host owns the call; the gate then stays out of it.
     */
    @FunctionalInterface
    public interface SceneBypass {
        /**
         * Reports whether the current call belongs to such a scene.
         *
         * @return {@code true} when the gate must not take the call
         */
        boolean bypass();
    }

    /**
     * Supplies a one-off permissions configuration for the base denial check, as a child agent needs it.
     */
    @FunctionalInterface
    public interface DenyConfigProvider {
        /**
         * Supplies the configuration.
         *
         * @return the configuration, or {@code null} when none applies
         */
        Map<String, Object> get();
    }

    private record FileFingerprint(String modified, long size) {
    }

    private record CachedManifest(Optional<FileFingerprint> permissions, Optional<FileFingerprint> skillMd,
            SkillTrustLevel trust, SkillManifest manifest) {
    }

    /**
     * One root skill load that reached the gate.
     */
    private record ApprovalCall(AgentCallbackContext context, ToolCall toolCall, String toolCallId,
            String sessionId, String agentScopeId, SkillManifest manifest, SkillPermissionDiff diff,
            long authorizationGeneration) {
    }

    /**
     * Returns a builder of a gate.
     *
     * @return a builder of a gate
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Adapts a skill registry to a {@link SkillResolver}. The source label is the absolute directory of the skill;
     * the version is taken from the registry when it has one.
     *
     * @param skills supplies the registered skills, each a {@link SkillDescriptor} or a map with the same keys
     * @param skillDirs supplies directories to look the skill up in when the registry does not know it
     * @return the resolver
     */
    public static SkillResolver buildSkillRegistryResolver(Supplier<List<?>> skills,
            java.util.function.Supplier<Object> skillDirs) {
        return skillName -> {
            if (!isPlainSkillName(skillName)) {
                LOGGER.warn("[skill_authorization] invalid skill name for resolver skill={}", skillName);
                return Optional.empty();
            }
            List<?> registered = List.of();
            try {
                List<?> supplied = skills.get();
                if (supplied != null) {
                    registered = supplied;
                }
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
                LOGGER.warn("[skill_authorization] skill registry read failed", error);
            }
            Optional<SkillLocation> registeredLocation = resolveFromRegistry(registered, skillName);
            if (registeredLocation.isPresent()) {
                return registeredLocation;
            }
            if (skillDirs != null) {
                try {
                    Optional<SkillLocation> fallback = resolveFromDirectories(skillDirs, skillName,
                            registered.size());
                    if (fallback.isPresent()) {
                        return fallback;
                    }
                } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
                    LOGGER.warn("[skill_authorization] skill directory fallback failed skill={}", skillName, error);
                }
            }
            LOGGER.info("[skill_authorization] skill unresolved skill={} registry_count={}", skillName,
                    registered.size());
            return Optional.empty();
        };
    }

    private static Optional<SkillLocation> resolveFromRegistry(List<?> registered, String skillName) {
        for (Object skill : registered) {
            Optional<Object> name = skillField(skill, "name");
            if (name.isEmpty() || !skillName.equals(name.get())) {
                continue;
            }
            Optional<Object> directory = skillField(skill, "directory");
            if (directory.isEmpty()) {
                return Optional.empty();
            }
            Path path = Path.of(String.valueOf(directory.get()));
            return Optional.of(new SkillLocation(path, path.toString(),
                    registeredSkillVersion(skill).orElse(null)));
        }
        return Optional.empty();
    }

    private static Optional<SkillLocation> resolveFromDirectories(
            java.util.function.Supplier<Object> skillDirs, String skillName, int registeredCount) {
        Object rawDirs = skillDirs.get();
        List<?> dirs = rawDirs instanceof List<?> list ? list
                : rawDirs == null ? List.of() : List.of(rawDirs);
        for (Object rawDir : dirs) {
            Path root = Path.of(String.valueOf(rawDir));
            Path candidate = root.resolve(skillName);
            if (Files.isDirectory(candidate)
                    && Files.isRegularFile(candidate.resolve(SkillLifecycleEvents.ROOT_SKILL_FILE))) {
                LOGGER.info("[skill_authorization] skill resolved by directory fallback skill={} "
                        + "registry_count={} root={}", skillName, registeredCount, root);
                return Optional.of(new SkillLocation(candidate, candidate.toString(), null));
            }
        }
        return Optional.empty();
    }

    /**
     * Builds the default trust resolver: a skill inside a declared built-in or preinstalled directory is
     * {@link SkillTrustLevel#BUILTIN}; anything else, and any failure to decide, is {@link SkillTrustLevel#OTHER}.
     *
     * @param prebuiltDirsSupplier supplies the preinstalled skill directories
     * @param builtinDirsSupplier supplies the built-in skill directories
     * @return the resolver
     */
    public static TrustResolver buildDefaultTrustResolver(java.util.function.Supplier<Object> prebuiltDirsSupplier,
            java.util.function.Supplier<Object> builtinDirsSupplier) {
        return skillDir -> {
            Path resolved;
            try {
                resolved = skillDir.toRealPath();
            } catch (IOException | IllegalArgumentException | SecurityException error) {
                LOGGER.warn("[skill_authorization] trust resolve failed, fallback=other", error);
                return SkillTrustLevel.OTHER;
            }
            if (insideSuppliedDirs(resolved, builtinDirsSupplier)
                    || insideSuppliedDirs(resolved, prebuiltDirsSupplier)) {
                return SkillTrustLevel.BUILTIN;
            }
            return SkillTrustLevel.OTHER;
        };
    }

    private static boolean insideSuppliedDirs(Path resolved, java.util.function.Supplier<Object> supplier) {
        if (supplier == null) {
            return false;
        }
        try {
            Object rawDirs = supplier.get();
            List<?> dirs = rawDirs instanceof List<?> list ? list : rawDirs == null ? List.of() : List.of(rawDirs);
            for (Object rawDir : dirs) {
                Path root = Path.of(String.valueOf(rawDir)).toRealPath();
                if (resolved.equals(root) || resolved.startsWith(root)) {
                    return true;
                }
            }
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            // A failure to decide does not relax anything.
            LOGGER.warn("[skill_authorization] trust dirs resolve failed, fallback=other", error);
        }
        return false;
    }

    /**
     * Returns the scope id this gate works in.
     *
     * @return the scope id this gate works in
     */
    public String getAgentScopeId() {
        return agentScopeId;
    }

    /**
     * Returns the grant store; the process-wide store is used when none was injected.
     *
     * @return the grant store; the process-wide store is used when none was injected
     */
    public SkillGrantStore store() {
        if (grantStore == null) {
            grantStore = SkillGrantStores.get();
        }
        return grantStore;
    }

    /**
     * Returns whether skill authorization is switched on.
     *
     * @return whether the feature is switched on, read at decision time rather than from a start-up snapshot; the
     *         switch is {@code skill_authorization.enabled} inside the permissions configuration the provider
     *         supplies
     */
    public boolean featureEnabled() {
        try {
            return SkillPermissionSchema.isSkillAuthorizationEnabled(configProvider.get());
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            LOGGER.warn("[skill_authorization] feature flag read failed", error);
            return false;
        }
    }

    /**
     * Reports whether the gate uses the given engine.
     *
     * @param expected engine to compare with
     * @return whether the gate uses the expected engine
     */
    public boolean usesPermissionEngine(PermissionEngine expected) {
        return engine == expected;
    }

    /**
     * Resolves the authorization scope of a callback. A bound request context is used only when its scope id equals
     * the scope of this gate, so a child agent never reads or writes the grants of the main agent.
     *
     * @param context callback context
     * @return the scope, or an empty optional when no session can be resolved
     */
    public Optional<AuthorizationScope> resolveScope(AgentCallbackContext context) {
        Optional<SkillAuthorizationContext> bound = SkillAuthorizationContexts.get();
        if (bound.isPresent()) {
            SkillAuthorizationContext current = bound.get();
            if (!current.sessionId().isEmpty() && !current.agentScopeId().isEmpty()
                    && current.agentScopeId().equals(agentScopeId)) {
                return Optional.of(new AuthorizationScope(current.sessionId(), current.agentScopeId()));
            }
        }
        return invokeSessionId(context).map(sessionId -> new AuthorizationScope(sessionId, agentScopeId));
    }

    /**
     * Binds the authorization scope of the request for the code that runs inside it.
     *
     * @param context callback context
     */
    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        if (!featureEnabled()) {
            return;
        }
        invokeSessionId(context).ifPresent(sessionId ->
                invokeBinding.set(SkillAuthorizationContexts.setup(sessionId, agentScopeId, null)));
    }

    /**
     * Restores the authorization context that was in place before the request.
     *
     * @param context callback context
     */
    @Override
    public void afterInvoke(AgentCallbackContext context) {
        SkillAuthorizationContexts.Binding binding = invokeBinding.get();
        if (binding != null) {
            invokeBinding.remove();
            binding.close();
        }
    }

    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall, Object userInput) {
        if (preserveLegacyScene() || !featureEnabled()) {
            return approve();
        }
        String toolName = toolCall.getName() == null ? "" : toolCall.getName();
        long authorizationGeneration;
        try {
            authorizationGeneration = generationOf(context);
        } catch (IllegalArgumentException | IllegalStateException error) {
            // A store that cannot name its generation cannot tell a revoked approval from a valid one.
            LOGGER.warn("[skill_authorization] gate.reject reason=authorization_generation_unavailable", error);
            return reject("[PERMISSION_REJECTED] Skill \u6388\u6743\u7248\u672c\u4e0d\u53ef\u7528\uff0c"
                    + "\u8bf7\u91cd\u8bd5\u3002");
        }
        if (SkillLifecycleEvents.isSkillCompleteCall(toolName)) {
            claimGate(context, toolCall, authorizationGeneration);
            return approve();
        }
        Map<String, Object> toolArgs = SkillLifecycleEvents.parseToolCallArguments(toolCall);
        if (!SkillLifecycleEvents.isRootSkillLoadCall(toolName, toolArgs)) {
            return approve();
        }
        Optional<AuthorizationScope> scope = resolveScope(context);
        String sessionId = scope.map(AuthorizationScope::sessionId)
                .orElseGet(() -> invokeSessionId(context).orElse(""));
        String skillName = toolArgs.get("skill_name") == null ? "" : String.valueOf(toolArgs.get("skill_name")).strip();
        LoadRequest load = new LoadRequest(toolName, toolArgs, skillName, sessionId, scope,
                authorizationGeneration);
        return decideRootSkillLoad(context, toolCall, userInput, load);
    }

    private InterruptDecision decideRootSkillLoad(AgentCallbackContext context, ToolCall toolCall, Object userInput,
            LoadRequest load) {
        // 1. The base policy decides first: a denied skill tool is refused without a card.
        Object denyRule = evaluateSkillToolDeny(load.toolArgs());
        if (denyRule == POLICY_EVALUATION_FAILED) {
            return approve();
        }
        if (denyRule != POLICY_ALLOWED) {
            if (!claimGate(context, toolCall, load.authorizationGeneration())) {
                return approve();
            }
            LOGGER.warn("[skill_authorization] {}.deny skill={} session={} rule={}", GATE_LOG_TAG, load.skillName(),
                    load.sessionId(), denyRule);
            return reject("[PERMISSION_DENIED] skill_tool 被权限策略拒绝加载 (rule: " + denyRule + ")");
        }
        // 2. A preinstalled identity may have been synced by another session moments ago; only this skill is
        // calibrated.
        refreshSkillIdentity(load.skillName());
        // 3. A skill that cannot be resolved is loaded as one without a declaration and creates no grant.
        Optional<SkillManifest> resolved = resolveManifestForCall(load.skillName());
        if (resolved.isEmpty()) {
            return noOverlay(context, toolCall, load, "manifest_unresolved", true);
        }
        SkillManifest manifest = resolved.get();
        // 4. Without a scope no grant can be bound; the skill is loaded as one without a declaration.
        if (load.scope().isEmpty()) {
            return noOverlay(context, toolCall, load, "missing_scope", true);
        }
        // 5. Only a declaration that can change the permissions in force opens the dynamic authorization.
        if (!manifest.isAuthorizable() || manifest.skillMdHash().isEmpty()
                || !SkillPermissionComposer.overlayHasEffect(manifest.overlay())) {
            return noOverlay(context, toolCall, load, "manifest_has_no_authorizable_overlay", false);
        }
        return decideChangedPermissions(context, toolCall, userInput, load, manifest);
    }

    private InterruptDecision noOverlay(AgentCallbackContext context, ToolCall toolCall, LoadRequest load,
            String reason, boolean isWarn) {
        if (!claimGate(context, toolCall, load.authorizationGeneration())) {
            return approve();
        }
        if (isWarn) {
            LOGGER.warn("[skill_authorization] {}.no_overlay skill={} session={} reason={}", GATE_LOG_TAG,
                    load.skillName(), load.sessionId(), reason);
        } else {
            LOGGER.info("[skill_authorization] {}.no_overlay skill={} session={} reason={}", GATE_LOG_TAG,
                    load.skillName(), load.sessionId(), reason);
        }
        return approve();
    }

    private InterruptDecision decideChangedPermissions(AgentCallbackContext context, ToolCall toolCall,
            Object userInput, LoadRequest load, SkillManifest manifest) {
        Map<String, Object> baseConfig = baseEffectiveConfig(load.sessionId());
        SkillPermissionDiff diff = computePermissionDiff(baseConfig, manifest.overlay());
        if (diff.isEmpty()) {
            if (!claimGate(context, toolCall, load.authorizationGeneration())) {
                return approve();
            }
            LOGGER.info("[skill_authorization] {}.no_overlay skill={} session={} scope={} "
                    + "reason=no_effective_permission_change rejected={}", GATE_LOG_TAG, manifest.skillName(),
                    load.sessionId(), load.scope().get().agentScopeId(), diff.rejected());
            return approve();
        }
        // 6. The base denial check and the diff are settled: this gate, and no other rail, handles the call.
        if (!claimGate(context, toolCall, load.authorizationGeneration())) {
            return approve();
        }
        String toolCallId = toolCall.getId() == null ? "" : toolCall.getId();
        ApprovalCall call = new ApprovalCall(context, toolCall, toolCallId, load.sessionId(),
                load.scope().get().agentScopeId(), manifest, diff, load.authorizationGeneration());
        // A skill approved earlier in the session does not raise a second card.
        Optional<InterruptDecision> reused = tryReuseSessionApproval(call);
        if (reused.isPresent()) {
            return reused.get();
        }
        if (isStale(call.sessionId(), call.authorizationGeneration())) {
            // The switch was turned off while this gate computed.
            clearGateHandled(context, toolCall);
            return approve();
        }
        // A valid low-risk declaration is approved automatically; only a pending grant of this scope is written,
        // and it activates once the body loaded.
        if ("valid".equals(manifest.riskStatus()) && "low".equals(manifest.riskLevel())) {
            if (isStale(call.sessionId(), call.authorizationGeneration())) {
                return reject("[PERMISSION_DENIED] Skill 动态授权配置已变更");
            }
            if (createPendingGrantQuiet(call, GrantDecision.LOCAL, GATE_LOG_TAG + ".auto_approve_failed")) {
                LOGGER.info("[skill_authorization] {}.auto_approved skill={} session={} scope={} "
                        + "risk=low decision=local", GATE_LOG_TAG, manifest.skillName(), load.sessionId(),
                        load.scope().get().agentScopeId());
            }
            return approve();
        }
        // 7. Any other change needs the user's approval.
        return runApprovalFlow(call, userInput);
    }

    /**
     * Activates a pending grant once the skill body loaded, or retires the overlay of the scope when the load did
     * not produce one.
     *
     * @param context callback context
     */
    @Override
    public void afterToolCall(AgentCallbackContext context) {
        if (!featureEnabled() || preserveLegacyScene()) {
            return;
        }
        Optional<SkillLifecycleEvents.SkillLifecycleEvent> eventOptional =
                SkillLifecycleEvents.extractSkillLifecycleEvent(context);
        if (eventOptional.isEmpty()) {
            return;
        }
        SkillLifecycleEvents.SkillLifecycleEvent event = eventOptional.get();
        Optional<AuthorizationScope> scopeOptional = resolveScope(context);
        if (scopeOptional.isEmpty()) {
            return;
        }
        AuthorizationScope scope = scopeOptional.get();
        String sessionId = scope.sessionId();
        String callScopeId = scope.agentScopeId();
        SkillGrantStore store = store();
        if (SkillLifecycleEvents.isSkillComplete(event)) {
            retireOnComplete(store, event, sessionId, callScopeId);
            return;
        }
        if (!SkillLifecycleEvents.SKILL_TOOL_NAME.equals(event.toolName())
                || !SkillLifecycleEvents.ROOT_SKILL_FILE.equals(event.relativeFilePath())) {
            return;
        }
        handleSkillBodyLoad(store, event, sessionId, callScopeId);
    }

    private void retireOnComplete(SkillGrantStore store, SkillLifecycleEvents.SkillLifecycleEvent event,
            String sessionId, String agentScopeId) {
        Optional<SkillGrant> active;
        try {
            active = store.getActive(sessionId, agentScopeId);
        } catch (IllegalArgumentException | IllegalStateException error) {
            LOGGER.warn("[skill_authorization] active grant read failed", error);
            return;
        }
        if (active.isPresent() && !event.skillName().isEmpty()
                && !active.get().getSkillName().equals(event.skillName())) {
            return;
        }
        try {
            store.invalidateScope(sessionId, agentScopeId, "skill_complete");
            store.revokeGrants(sessionId, agentScopeId, event.skillName().isEmpty() ? null : event.skillName(),
                    "skill_complete");
        } catch (IllegalArgumentException | IllegalStateException error) {
            // A failed retirement must not change the result of the tool.
            LOGGER.warn("[skill_authorization] grant revoke failed", error);
        }
    }

    private void handleSkillBodyLoad(SkillGrantStore store, SkillLifecycleEvents.SkillLifecycleEvent event,
            String sessionId, String agentScopeId) {
        if (!event.isSkillBody()) {
            // The root SKILL.md did not load: drop the candidate and leave the previous overlay.
            if (!event.skillName().isEmpty()) {
                dropPendingQuietly(store, sessionId, agentScopeId, event.skillName(), "skill_body_load_failed");
            }
            retireScopeAfterUngrantedLoad(store, sessionId, agentScopeId, "skill_body_load_failed");
            return;
        }
        // The body loaded: check the manifest identity again, digests included, and then activate.
        Optional<SkillManifest> resolved = resolveManifestForCall(event.skillName());
        if (resolved.isEmpty() || !resolved.get().isAuthorizable()) {
            dropPendingQuietly(store, sessionId, agentScopeId, event.skillName(), "manifest_mismatch");
            retireScopeAfterUngrantedLoad(store, sessionId, agentScopeId, "skill_load_manifest_mismatch");
            return;
        }
        SkillManifest manifest = resolved.get();
        String expectedMdHash = manifest.skillMdHash();
        byte[] body = readSkillMdBytes(event.skillName());
        if (!expectedMdHash.isEmpty()
                && !SkillPermissionSchema.computeSkillMdHash(body).equals(expectedMdHash)) {
            LOGGER.warn("[skill_authorization] activate.rejected skill={} reason=skill_md_hash_mismatch",
                    event.skillName());
            dropPendingQuietly(store, sessionId, agentScopeId, event.skillName(), "skill_md_hash_mismatch");
            retireScopeAfterUngrantedLoad(store, sessionId, agentScopeId, "skill_load_body_hash_mismatch");
            return;
        }
        activateBodyLoad(store, event, sessionId, agentScopeId, manifest);
    }

    private void activateBodyLoad(SkillGrantStore store, SkillLifecycleEvents.SkillLifecycleEvent event,
            String sessionId, String agentScopeId, SkillManifest manifest) {
        Optional<SkillGrant> activated;
        try {
            activated = store.activatePending(sessionId, agentScopeId, event.skillName(), manifest,
                    event.toolCallId().isEmpty() ? null : event.toolCallId());
        } catch (IllegalArgumentException | IllegalStateException error) {
            // A failed activation must not change the result of the tool (fail closed).
            LOGGER.warn("[skill_authorization] activate failed", error);
            retireScopeAfterUngrantedLoad(store, sessionId, agentScopeId, "skill_load_activation_failed");
            return;
        }
        if (activated.isEmpty()) {
            LOGGER.info("[skill_authorization] activate.skipped skill={} session={} reason=no_matching_pending",
                    event.skillName(), sessionId);
            retireScopeAfterUngrantedLoad(store, sessionId, agentScopeId, "skill_load_without_grant");
        }
    }

    private record LoadRequest(String toolName, Map<String, Object> toolArgs, String skillName, String sessionId,
            Optional<AuthorizationScope> scope, long authorizationGeneration) {
    }

    private record DiffAccumulator(List<String> widened, List<String> tightened, List<String> rejected) {
    }

    private boolean preserveLegacyScene() {
        if (sceneBypass == null) {
            return false;
        }
        try {
            return sceneBypass.bypass();
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            // A failed read does not widen the bypass.
            return false;
        }
    }

    private boolean isStale(String sessionId, long authorizationGeneration) {
        if (!featureEnabled()) {
            return true;
        }
        try {
            return authorizationGeneration != generationOf(sessionId);
        } catch (IllegalArgumentException | IllegalStateException error) {
            // An unreadable generation retires every pending approval; a fallback value could match twice.
            LOGGER.warn("[skill_authorization] gate.stale reason=authorization_generation_unavailable", error);
            return true;
        }
    }

    /**
     * Returns the revocation generation the session of a callback sees.
     *
     * @param context callback context
     * @return the revocation generation the session of a callback sees
     */
    private long generationOf(AgentCallbackContext context) {
        Optional<AuthorizationScope> scope = resolveScope(context);
        return generationOf(scope.map(AuthorizationScope::sessionId).orElse(null));
    }

    private long generationOf(String sessionId) {
        return store().authorizationGeneration(sessionId);
    }

    /**
     * Marks a call as handled by this gate; a stale generation hands it back instead.
     *
     * @param context callback context
     * @param toolCall tool call being handled
     * @param authorizationGeneration authorization generation observed for the call
     * @return {@code true} when the call was marked as handled by this gate
     */
    private boolean claimGate(AgentCallbackContext context, ToolCall toolCall, long authorizationGeneration) {
        if (isStale(sessionIdOf(context).orElse(""), authorizationGeneration)) {
            clearGateHandled(context, toolCall);
            return false;
        }
        String callId = toolCall == null || toolCall.getId() == null ? "" : toolCall.getId();
        if (!callId.isEmpty()) {
            extraOf(context).put(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY, callId);
        }
        return true;
    }

    private static Optional<String> sessionIdOf(AgentCallbackContext context) {
        if (context == null || context.getSession() == null || context.getSession().getSessionId() == null) {
            return Optional.empty();
        }
        return Optional.of(context.getSession().getSessionId());
    }

    /**
     * Removes the gate marker of this call, so the regular permission rail takes the call over.
     *
     * @param context callback context
     * @param toolCall tool call being handled
     */
    private static void clearGateHandled(AgentCallbackContext context, ToolCall toolCall) {
        Map<String, Object> extra = context == null ? null : context.getExtra();
        if (extra == null) {
            return;
        }
        String callId = toolCall == null || toolCall.getId() == null ? "" : toolCall.getId();
        Object marker = extra.get(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY);
        if (Boolean.TRUE.equals(marker) || (!callId.isEmpty() && callId.equals(marker))) {
            extra.remove(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY);
        }
    }

    private static Map<String, Object> extraOf(AgentCallbackContext context) {
        Map<String, Object> extra = context.getExtra();
        if (extra == null) {
            extra = new LinkedHashMap<>();
            context.setExtra(extra);
        }
        return extra;
    }

    private Optional<String> invokeSessionId(AgentCallbackContext context) {
        if (context == null || context.getSession() == null || context.getSession().getSessionId() == null) {
            return Optional.empty();
        }
        String sessionId = context.getSession().getSessionId().strip();
        return sessionId.isEmpty() ? Optional.empty() : Optional.of(sessionId);
    }

    private SkillManifest loadManifestCached(SkillLocation location, String skillName) {
        Path directory = location.directory();
        Optional<FileFingerprint> permissions = fileFingerprint(
                directory.resolve(SkillPermissionSchema.SKILL_PERMISSION_FILENAME));
        Optional<FileFingerprint> skillMd = fileFingerprint(directory.resolve(SkillLifecycleEvents.ROOT_SKILL_FILE));
        SkillTrustLevel trust = trustResolver.resolve(directory);
        CachedManifest cached = manifestCache.get(directory.toString());
        if (cached != null && cached.permissions().equals(permissions) && cached.skillMd().equals(skillMd)
                && cached.trust() == trust) {
            return cached.manifest();
        }
        SkillManifest manifest = SkillManifestLoader.loadSkillManifest(directory, trust, location.source(),
                location.version(), skillName);
        manifestCache.put(directory.toString(), new CachedManifest(permissions, skillMd, trust, manifest));
        return manifest;
    }

    private static Optional<FileFingerprint> fileFingerprint(Path path) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            return Optional.of(new FileFingerprint(attributes.lastModifiedTime().toString(), attributes.size()));
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            return Optional.empty();
        }
    }

    private void refreshSkillIdentity(String skillName) {
        if (skillIdentityRefresher == null) {
            return;
        }
        try {
            skillIdentityRefresher.refresh(skillName);
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            // A failed refresh keeps the identity the registry already has.
            LOGGER.warn("[skill_authorization] skill identity refresh failed skill={}", skillName, error);
        }
    }

    private Map<String, Object> readPendingPool(AgentCallbackContext context) {
        if (context.getSession() == null) {
            return new LinkedHashMap<>();
        }
        try {
            Object state = context.getSession().getState(PENDING_SKILL_APPROVAL_CONTEXT_KEY);
            if (state instanceof Map<?, ?> map) {
                Map<String, Object> pool = new LinkedHashMap<>();
                map.forEach((key, value) -> pool.put(String.valueOf(key), value));
                return pool;
            }
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException ignored) {
            // An unreadable pool is an empty one.
        }
        return new LinkedHashMap<>();
    }

    private void storePendingApproval(AgentCallbackContext context, String toolCallId, Map<String, Object> payload) {
        if (context.getSession() == null || toolCallId == null || toolCallId.isEmpty()) {
            return;
        }
        Map<String, Object> pending = readPendingPool(context);
        pending.put(toolCallId, payload);
        context.getSession().updateState(Map.of(PENDING_SKILL_APPROVAL_CONTEXT_KEY, pending));
    }

    private Optional<Map<String, Object>> popPendingApproval(AgentCallbackContext context, String toolCallId) {
        if (context.getSession() == null || toolCallId == null || toolCallId.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> pending = readPendingPool(context);
        Object payload = pending.remove(toolCallId);
        context.getSession().updateState(Map.of(PENDING_SKILL_APPROVAL_CONTEXT_KEY, pending));
        return payload instanceof Map<?, ?> map ? Optional.of(stringKeys(map)) : Optional.empty();
    }

    private static String effectiveToolLevel(Map<String, Object> base, String toolName) {
        if (base.get("tools") instanceof Map<?, ?> tools && tools.get(toolName) instanceof String explicit
                && !explicit.strip().isEmpty()) {
            return explicit.strip().toLowerCase(Locale.ROOT);
        }
        if (base.get("defaults") instanceof String defaults && !defaults.strip().isEmpty()) {
            return defaults.strip().toLowerCase(Locale.ROOT);
        }
        return "guard";
    }

    private SkillPermissionDiff computePermissionDiff(Map<String, Object> base, Map<String, Object> overlay) {
        Map<String, Object> merged = SkillPermissionComposer.composeSkillPermissions(base, overlay);
        DiffAccumulator diff = new DiffAccumulator(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        appendToolDiff(base, merged, overlay, diff);
        appendRuleDiff(base, overlay, diff);
        appendFileGuardDiff(base, merged, overlay, diff);
        return new SkillPermissionDiff(diff.widened(), diff.tightened(), diff.rejected());
    }

    private static void appendToolDiff(Map<String, Object> base, Map<String, Object> merged,
            Map<String, Object> overlay, DiffAccumulator diff) {
        Map<?, ?> overlayTools = overlay.get("tools") instanceof Map<?, ?> tools ? tools : Map.of();
        Map<?, ?> mergedTools = merged.get("tools") instanceof Map<?, ?> tools ? tools : Map.of();
        for (Map.Entry<?, ?> entry : overlayTools.entrySet()) {
            String toolName = String.valueOf(entry.getKey());
            String declaredLevel = String.valueOf(entry.getValue()).strip().toLowerCase(Locale.ROOT);
            String before = effectiveToolLevel(base, toolName);
            String after = mergedTools.get(toolName) == null ? before
                    : String.valueOf(mergedTools.get(toolName)).strip().toLowerCase(Locale.ROOT);
            if ("deny".equals(before)) {
                diff.rejected().add("工具 `" + toolName + "`：全局 deny 不可改变（声明 " + declaredLevel + " 已丢弃）");
            } else if (after.equals(before)) {
                continue;
            } else if ("allow".equals(after)) {
                diff.widened().add("工具 `" + toolName + "`：" + before + " → allow");
            } else {
                diff.tightened().add("工具 `" + toolName + "`：" + before + " → " + after);
            }
        }
    }

    private static void appendRuleDiff(Map<String, Object> base, Map<String, Object> overlay,
            DiffAccumulator diff) {
        Set<SkillPermissionComposer.CommandRuleFingerprint> baseRuleFingerprints = new LinkedHashSet<>();
        for (String sectionName : List.of("rules", "approval_overrides")) {
            if (base.get(sectionName) instanceof List<?> section) {
                for (Object baseRule : section) {
                    Optional<SkillPermissionComposer.CommandRuleFingerprint> parsed =
                            SkillPermissionComposer.commandRuleFingerprint(baseRule);
                    parsed.ifPresent(baseRuleFingerprints::add);
                }
            }
        }
        List<?> overlayRules = overlay.get("rules") instanceof List<?> rules ? rules : List.of();
        for (Object rule : overlayRules) {
            Optional<SkillPermissionComposer.CommandRuleFingerprint> parsed =
                    SkillPermissionComposer.commandRuleFingerprint(rule);
            if (parsed.isEmpty() || baseRuleFingerprints.contains(parsed.get())) {
                continue;
            }
            SkillPermissionComposer.CommandRuleFingerprint fingerprint = parsed.get();
            if ("allow".equals(fingerprint.action())) {
                diff.widened().add("新增命令允许规则：`" + fingerprint.pattern() + "`");
            } else if ("deny".equals(fingerprint.action())) {
                diff.tightened().add("新增命令禁止规则：`" + fingerprint.pattern() + "`");
            } else {
                continue;
            }
        }
    }

    private static void appendFileGuardDiff(Map<String, Object> base, Map<String, Object> merged,
            Map<String, Object> overlay, DiffAccumulator diff) {
        // The overlay declares file_guard.global; the levels before and after follow the engine's own rules.
        Map<?, ?> overlayGlobal = overlay.get("file_guard") instanceof Map<?, ?> fileGuard
                && fileGuard.get("global") instanceof Map<?, ?> global ? global : Map.of();
        // The engine exposes no workspace root; a relative declared path is therefore normalized lexically, which
        // keeps it stable across operating systems, as the file-guard normalizer of this port does.
        FileGuardDiffContext context = new FileGuardDiffContext(nativeFileGuardPaths(base),
                nativeFileGuardPaths(merged), nativeFileGuardDefaults(base), nativeFileGuardDefaults(merged), null);
        for (Map.Entry<?, ?> entry : overlayGlobal.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> axisMap) {
                appendFileGuardAxisDiff(String.valueOf(entry.getKey()), axisMap, context, diff);
            }
        }
    }

    private static void appendFileGuardAxisDiff(String path, Map<?, ?> axisMap, FileGuardDiffContext context,
            DiffAccumulator diff) {
        for (Map.Entry<?, ?> axis : axisMap.entrySet()) {
            String axisName = String.valueOf(axis.getKey());
            Optional<String> baseLevel = SkillPermissionComposer.effectiveFileGuardAxisLevel(context.basePaths(),
                    path, axisName, context.baseDefaults(), context.workspaceRoot());
            Optional<String> mergedLevel = SkillPermissionComposer.effectiveFileGuardAxisLevel(
                    context.mergedPaths(), path, axisName, context.mergedDefaults(), context.workspaceRoot());
            String before;
            String after;
            if (baseLevel.isEmpty() || mergedLevel.isEmpty()) {
                // The path cannot be normalized: fall back to the entry of that same path.
                before = nativeAxisAt(context.basePaths(), path, axisName);
                after = nativeAxisAt(context.mergedPaths(), path, axisName);
            } else {
                before = baseLevel.get();
                after = mergedLevel.get();
            }
            String declaredLevel = String.valueOf(axis.getValue()).strip().toLowerCase(Locale.ROOT);
            if (Set.of("allow", "ask").contains(declaredLevel) && "deny".equals(after)) {
                // Blocked by a deny of an ancestor in the base or in this very overlay.
                diff.rejected().add("文件 `" + path + "` " + axisName + "：父路径/全局 deny 不可改变（声明 "
                        + declaredLevel + " 已丢弃）");
            } else if (after.equals(before)) {
                continue;
            } else if ("allow".equals(after)) {
                diff.widened().add("文件 `" + path + "` " + axisName + "：" + before + " → allow");
            } else {
                diff.tightened().add("文件 `" + path + "` " + axisName + "：" + before + " → " + after);
            }
        }
    }

    private static List<?> nativeFileGuardPaths(Map<String, Object> config) {
        return config.get("file_guard") instanceof Map<?, ?> fileGuard
                && fileGuard.get("paths") instanceof List<?> paths ? paths : List.of();
    }

    private static Object nativeFileGuardDefaults(Map<String, Object> config) {
        if (config.get("file_guard") instanceof Map<?, ?> fileGuard) {
            return fileGuard.get("defaults") != null ? fileGuard.get("defaults") : Map.of();
        }
        return Map.of();
    }

    private record FileGuardDiffContext(List<?> basePaths, List<?> mergedPaths, Object baseDefaults,
            Object mergedDefaults, Object workspaceRoot) {
    }

    private static String nativeAxisAt(List<?> paths, String rawPath, String axis) {
        String normalized = rawPath.replace('\\', '/').strip().replaceAll("/+$", "");
        for (Object entry : paths) {
            if (!(entry instanceof Map<?, ?> map) || !(map.get("path") instanceof String entryPath)) {
                continue;
            }
            if (!entryPath.replace('\\', '/').strip().replaceAll("/+$", "").equals(normalized)) {
                continue;
            }
            if ("glob".equals(map.get("match"))) {
                continue;
            }
            Object rawLevel = map.get(axis);
            String level = rawLevel == null ? "" : String.valueOf(rawLevel).strip().toLowerCase(Locale.ROOT);
            return level.isEmpty() ? "ask" : level;
        }
        return "ask";
    }

    private SkillApprovalCard buildApprovalCard(SkillManifest manifest, SkillPermissionDiff diff,
            SkillGrant cachedGrant, String scopeId) {
        List<String> actions = new ArrayList<>();
        actions.add(SkillApprovalAction.APPROVE_ONCE.value());
        if (manifest.trust() == SkillTrustLevel.BUILTIN) {
            actions.add(SkillApprovalAction.APPROVE_SESSION.value());
        }
        actions.add(SkillApprovalAction.CONTINUE_WITHOUT_OVERLAY.value());
        return new SkillApprovalCard(manifest.skillName(), manifest.source(), manifest.version(), manifest.trust(),
                manifest.permissionsHash(), scopeId, diff, actions,
                cachedGrant == null ? null : cachedGrant.getDecision().value());
    }

    private static String renderApprovalMessage(SkillApprovalCard card) {
        String trustLabel = card.trust() == SkillTrustLevel.BUILTIN ? "内置" : "外部";
        String version = card.version() == null || card.version().isEmpty() ? "本地（无版本）" : card.version();
        StringBuilder text = new StringBuilder();
        text.append("**Skill 加载审批：`").append(card.skillName()).append("`**\n\n");
        text.append("> 来源：").append(card.source()).append("（").append(trustLabel).append("）　版本：")
                .append(version).append("\n");
        text.append("> 权限声明摘要：`").append(card.permissionsHash(), 0, Math.min(12, card.permissionsHash().length()))
                .append("`\n");
        if (card.cachedDecision() != null) {
            String decisionLabel = "local".equals(card.cachedDecision()) ? "本次允许" : "会话内允许";
            text.append("> 该 Skill 已在本会话获批（上次决策：").append(decisionLabel).append("），确认后复用审批记录。\n");
        }
        appendDiffSection(text, "放宽项（批准后生效）：**", card.diff().widened());
        appendDiffSection(text, "收紧项（批准后生效）：**", card.diff().tightened());
        appendDiffSection(text, "被安全策略丢弃的声明（deny 不可突破）：**", card.diff().rejected());
        if (card.diff().widened().isEmpty() && card.diff().tightened().isEmpty() && card.diff().rejected().isEmpty()) {
            text.append("\n该 Skill 声明的权限与当前配置一致，无有效差分。\n");
        }
        text.append("\n请选择：`approve_once`（本次允许，仅本次 Skill 激活期有效）");
        if (card.actions().contains(SkillApprovalAction.APPROVE_SESSION.value())) {
            text.append(" / `approve_session`（会话内允许，仅内置 Skill 可选）");
        }
        text.append(" / `continue_without_overlay`（仅加载不授权，按原权限运行）。");
        return text.toString();
    }

    private static void appendDiffSection(StringBuilder text, String title, List<String> items) {
        if (items.isEmpty()) {
            return;
        }
        text.append("\n**").append(title).append("\n");
        items.forEach(item -> text.append("\n- ").append(item));
        text.append("\n");
    }

    private static List<Map<String, Object>> buildUiOptions(SkillApprovalCard card) {
        Map<String, String[]> labels = new LinkedHashMap<>();
        labels.put(SkillApprovalAction.APPROVE_ONCE.value(),
                new String[] {"本次允许", "批准 Skill 权限声明，仅本次激活期有效"});
        labels.put(SkillApprovalAction.APPROVE_SESSION.value(),
                new String[] {"会话内允许", "批准后在会话内保留审批记录，Skill 结束后失活"});
        labels.put(SkillApprovalAction.CONTINUE_WITHOUT_OVERLAY.value(),
                new String[] {"仅加载不授权", "仅加载 Skill，不授予额外权限（按原有权限运行）"});
        List<Map<String, Object>> options = new ArrayList<>();
        for (String action : card.actions()) {
            String[] labelAndDescription = labels.get(action);
            if (labelAndDescription == null) {
                LOGGER.warn("[skill_authorization] approval_card.unknown_action action={}", action);
                continue;
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("label", labelAndDescription[0]);
            option.put("action", action);
            option.put("description", labelAndDescription[1]);
            options.add(option);
        }
        return options;
    }

    /**
     * Returns the configuration of the injected engine when it supplies one.
     *
     * @return a copy of the engine configuration, or an empty optional when the engine supplies none
     */
    private Optional<Map<String, Object>> publishedConfig() {
        if (engine != null) {
            Map<String, Object> config = engine.getConfig();
            if (config != null) {
                return Optional.of(SkillPermissionComposer.deepCopy(config));
            }
        }
        return Optional.empty();
    }

    /**
     * Decides the skill tool call under the base policy. A denial returns the rule that denied it; no denial returns
     * {@link #POLICY_ALLOWED}; an unavailable or failed evaluation returns {@link #POLICY_EVALUATION_FAILED}.
     *
     * @param toolArgs arguments of the skill tool call
     * @return the denying rule, {@link #POLICY_ALLOWED} or {@link #POLICY_EVALUATION_FAILED}
     */
    private Object evaluateSkillToolDeny(Map<String, Object> toolArgs) {
        boolean isProviderEvaluated = false;
        if (denyConfigProvider != null) {
            Map<String, Object> denyConfig;
            try {
                denyConfig = denyConfigProvider.get();
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
                LOGGER.warn("[skill_authorization] deny_config_provider read failed", error);
                return POLICY_EVALUATION_FAILED;
            }
            if (denyConfig != null && !denyConfig.isEmpty()) {
                try {
                    PermissionEngine.PermissionEvaluation evaluation = new PermissionEngine(
                            SkillPermissionComposer.deepCopy(denyConfig)).evaluateGlobalPolicyDirectly(
                            SkillLifecycleEvents.SKILL_TOOL_NAME, toolArgs);
                    if (evaluation.permission() == PermissionLevel.DENY) {
                        return ruleOrTieredPolicy(evaluation.matchedRule());
                    }
                    // Not denied: remember the evaluation, then let the injected engine deny as well, so a global
                    // deny is not bypassed.
                    isProviderEvaluated = true;
                } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
                    LOGGER.warn("[skill_authorization] gate deny_config evaluation failed", error);
                    return POLICY_EVALUATION_FAILED;
                }
            }
        }
        if (engine != null) {
            try {
                PermissionEngine.PermissionEvaluation evaluation = engine.evaluateGlobalPolicyDirectly(
                        SkillLifecycleEvents.SKILL_TOOL_NAME, toolArgs);
                if (evaluation.permission() == PermissionLevel.DENY) {
                    return ruleOrTieredPolicy(evaluation.matchedRule());
                }
                return POLICY_ALLOWED;
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
                // The caller must fall back to the regular permission rail or refuse outright.
                LOGGER.warn("[skill_authorization] gate policy evaluation failed", error);
                return POLICY_EVALUATION_FAILED;
            }
        }
        if (isProviderEvaluated) {
            // The one-off configuration already evaluated this call as not denied and no other source exists.
            return POLICY_ALLOWED;
        }
        LOGGER.warn("[skill_authorization] gate policy evaluation skipped: engine not injected");
        return POLICY_EVALUATION_FAILED;
    }

    private static String ruleOrTieredPolicy(String matchedRule) {
        return matchedRule == null || matchedRule.isEmpty() ? "tiered_policy" : matchedRule;
    }

    private Optional<SkillManifest> resolveManifestForCall(String skillName) {
        if (skillResolver == null || skillName == null || skillName.isEmpty()) {
            return Optional.empty();
        }
        Optional<SkillLocation> location;
        try {
            location = skillResolver.resolve(skillName);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException
                | UnsupportedOperationException error) {
            LOGGER.warn("[skill_authorization] skill resolve failed skill={}", skillName, error);
            return Optional.empty();
        }
        if (location.isEmpty()) {
            LOGGER.info("[skill_authorization] skill not in registry skill={} reason=not_registered_or_missing",
                    skillName);
            return Optional.empty();
        }
        try {
            return Optional.of(loadManifestCached(location.get(), skillName));
        } catch (IllegalArgumentException | IllegalStateException | SecurityException error) {
            // A manifest that cannot be loaded counts as not authorizable (fail closed).
            LOGGER.warn("[skill_authorization] manifest load failed skill={}", skillName, error);
            return Optional.empty();
        }
    }

    /**
     * Reuses a trusted in-session approval; a present result settles the call, whatever it decided.
     *
     * @param call approval call being processed
     * @return the decision of the reused approval, or an empty optional when none applies
     */
    private Optional<InterruptDecision> tryReuseSessionApproval(ApprovalCall call) {
        SkillManifest manifest = call.manifest();
        Optional<SkillGrant> reusable = findReusableApproval(call.sessionId(), call.agentScopeId(), manifest);
        if (reusable.isEmpty()) {
            return Optional.empty();
        }
        if (isStale(call.sessionId(), call.authorizationGeneration())) {
            return Optional.of(reject("[PERMISSION_DENIED] Skill 动态授权配置已变更"));
        }
        // A failed reuse loads the skill without an overlay.
        if (createPendingGrantQuiet(call, GrantDecision.SESSION, GATE_LOG_TAG + ".session_reuse_failed")) {
            LOGGER.info("[skill_authorization] {}.session_reused skill={} session={} scope={}", GATE_LOG_TAG,
                    manifest.skillName(), call.sessionId(), call.agentScopeId());
        }
        return Optional.of(approve());
    }

    private Optional<SkillGrant> findReusableApproval(String sessionId, String agentScopeId,
            SkillManifest manifest) {
        Optional<SkillGrant> stored;
        try {
            stored = store().getGrant(sessionId, agentScopeId, manifest.skillName());
        } catch (IllegalArgumentException | IllegalStateException error) {
            LOGGER.warn("[skill_authorization] grant store read failed", error);
            return Optional.empty();
        }
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        SkillGrant grant = stored.get();
        boolean isReusable = (grant.getStatus() == GrantStatus.ACTIVE
                || grant.getStatus() == GrantStatus.APPROVED_INACTIVE)
                && grant.getDecision() == GrantDecision.SESSION && manifest.trust() == SkillTrustLevel.BUILTIN;
        if (!isReusable) {
            return Optional.empty();
        }
        return grant.identity().equals(manifest.identity()) ? Optional.of(grant) : Optional.empty();
    }

    /**
     * Returns the permissions in force without any skill overlay: the global configuration plus the session overlay.
     *
     * @param sessionId session id
     * @return the permissions in force without any skill overlay: the global configuration plus the session overlay
     */
    private Map<String, Object> baseEffectiveConfig(String sessionId) {
        Optional<Map<String, Object>> published = publishedConfig();
        Map<String, Object> baseSource;
        if (published.isPresent()) {
            baseSource = published.get();
        } else {
            try {
                baseSource = configProvider.get();
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
                LOGGER.warn("[skill_authorization] base config provider failed", error);
                baseSource = new LinkedHashMap<>();
            }
        }
        try {
            Map<String, Object> source = baseSource == null ? new LinkedHashMap<>() : baseSource;
            Map<String, Object> merged = sessionConfigMerger.merge(source, sessionId);
            return merged == null ? new LinkedHashMap<>() : merged;
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            LOGGER.warn("[skill_authorization] base config resolve failed", error);
            return new LinkedHashMap<>();
        }
    }

    private void retireScopeAfterUngrantedLoad(SkillGrantStore store, String sessionId, String agentScopeId,
            String reason) {
        // A load that produced no active grant must not keep the overlay of the previous skill.
        try {
            store.invalidateScope(sessionId, agentScopeId, reason);
            store.revokeGrants(sessionId, agentScopeId, null, reason);
        } catch (IllegalArgumentException | IllegalStateException error) {
            LOGGER.warn("[skill_authorization] previous grant retire failed session={} scope={} reason={}", sessionId,
                    agentScopeId, reason, error);
        }
    }

    private InterruptDecision runApprovalFlow(ApprovalCall call, Object userInput) {
        SkillManifest manifest = call.manifest();
        if (userInput == null) {
            if (isStale(call.sessionId(), call.authorizationGeneration())) {
                return reject("[PERMISSION_DENIED] Skill 动态授权配置已变更");
            }
            Map<String, Object> pending = new LinkedHashMap<>();
            pending.put("skill_name", manifest.skillName());
            pending.put("source", manifest.source());
            pending.put("version", manifest.version());
            pending.put("permissions_hash", manifest.permissionsHash());
            pending.put("skill_md_hash", manifest.skillMdHash());
            pending.put("authorization_generation", call.authorizationGeneration());
            storePendingApproval(call.context(), call.toolCallId(), pending);
            LOGGER.info("[skill_authorization] gate.ask skill={} session={} hash={} cached={} risk_status={} "
                    + "risk_level={}", manifest.skillName(), call.sessionId(), manifest.permissionsHash(), false,
                    manifest.riskStatus(), manifest.riskLevel());
            InterruptRequest request = new InterruptRequest();
            SkillApprovalCard card = buildApprovalCard(manifest, call.diff(), null, call.agentScopeId());
            request.setMessage(renderApprovalMessage(card));
            Map<String, Object> payloadSchema =
                    new LinkedHashMap<>(SkillPermissionSchema.SKILL_APPROVAL_PAYLOAD_SCHEMA);
            payloadSchema.put(SkillPermissionSchema.SKILL_APPROVAL_CARD_EXTENSION_KEY, card.toMap());
            request.setPayloadSchema(payloadSchema);
            request.setUiOptions(buildUiOptions(card));
            return interrupt(request);
        }
        return handleApprovalResponse(call, userInput);
    }

    private InterruptDecision handleApprovalResponse(ApprovalCall call, Object userInput) {
        SkillManifest manifest = call.manifest();
        Optional<Map<String, Object>> pendingOptional = popPendingApproval(call.context(), call.toolCallId());
        if (pendingOptional.isEmpty()) {
            LOGGER.warn("[skill_authorization] gate.reject skill={} reason=pending_context_missing",
                    manifest.skillName());
            return reject("[PERMISSION_REJECTED] Skill 审批上下文不存在或已失效。");
        }
        Map<String, Object> pending = pendingOptional.get();
        long pendingGeneration = pending.get("authorization_generation") instanceof Number number
                ? number.longValue() : Long.MIN_VALUE;
        if (isStale(call.sessionId(), pendingGeneration)) {
            LOGGER.warn("[skill_authorization] gate.reject skill={} reason=authorization_generation_changed",
                    manifest.skillName());
            return reject("[PERMISSION_REJECTED] Skill 审批已因授权配置关闭而失效。");
        }
        if (!pendingMatchesManifest(pending, manifest)) {
            LOGGER.warn("[skill_authorization] gate.reject skill={} reason=pending_identity_mismatch",
                    manifest.skillName());
            return reject("[PERMISSION_REJECTED] Skill 审批上下文与当前加载不匹配。");
        }
        if (userInput instanceof Map<?, ?> input && "reject".equals(input.get("action"))) {
            return reject("[PERMISSION_REJECTED] 用户拒绝加载 Skill。");
        }
        Optional<SkillApprovalAction> parsed = parseAnswerToAction(userInput, true);
        if (parsed.isEmpty()) {
            LOGGER.warn("[skill_authorization] gate.reject skill={} reason=unrecognized_approval_payload",
                    manifest.skillName());
            return reject("[PERMISSION_REJECTED] 无法识别的 Skill 审批结果。");
        }
        return handleApprovalAction(call, parsed.get(), pendingGeneration, manifest);
    }

    private InterruptDecision handleApprovalAction(ApprovalCall call, SkillApprovalAction action,
            long pendingGeneration, SkillManifest manifest) {
        if (action == SkillApprovalAction.CONTINUE_WITHOUT_OVERLAY) {
            LOGGER.info("[skill_authorization] gate.no_overlay skill={} session={} "
                    + "reason=user_continue_without_overlay", manifest.skillName(), call.sessionId());
            return approve();
        }
        if (action == SkillApprovalAction.APPROVE_SESSION && manifest.trust() != SkillTrustLevel.BUILTIN) {
            LOGGER.warn("[skill_authorization] gate.reject skill={} reason=approve_session_not_builtin",
                    manifest.skillName());
            return reject("[PERMISSION_REJECTED] 会话内允许仅对内置 Skill 开放。");
        }
        // An empty or invalid declaration must not produce a grant through a stale resumed payload.
        if (!manifest.isAuthorizable() || manifest.skillMdHash().isEmpty()
                || !SkillPermissionComposer.overlayHasEffect(manifest.overlay())) {
            LOGGER.info("[skill_authorization] gate.load_confirmed skill={} session={} overlay_authorized=false",
                    manifest.skillName(), call.sessionId());
            return approve();
        }
        return recordApproval(call, action, pendingGeneration, manifest);
    }

    private InterruptDecision recordApproval(ApprovalCall call, SkillApprovalAction action, long pendingGeneration,
            SkillManifest manifest) {
        GrantDecision decision = action == SkillApprovalAction.APPROVE_ONCE
                ? GrantDecision.LOCAL : GrantDecision.SESSION;
        // A grant that cannot be written loads the skill without one (fail closed).
        if (!createPendingGrantQuiet(call, decision, GATE_LOG_TAG + ".grant_create_failed", pendingGeneration)) {
            return approve();
        }
        LOGGER.info("[skill_authorization] gate.approved skill={} session={} decision={}", manifest.skillName(),
                call.sessionId(), decision.value());
        return approve();
    }

    private boolean createPendingGrantQuiet(ApprovalCall call, GrantDecision decision, String logTag) {
        return createPendingGrantQuiet(call, decision, logTag, call.authorizationGeneration());
    }

    /**
     * Writes a pending grant; a failure is logged and reported as {@code false}, and the caller loads without one.
     *
     * @param call approval call being processed
     * @param decision scope of the approval
     * @param logTag log tag describing the failure context
     * @param authorizationGeneration authorization generation observed for the call
     * @return {@code true} when the pending grant was written
     */
    private boolean createPendingGrantQuiet(ApprovalCall call, GrantDecision decision, String logTag,
            long authorizationGeneration) {
        try {
            store().createPendingGrant(new SkillGrantStore.ScopeKey(call.sessionId(), call.agentScopeId()),
                    call.manifest(), decision, call.toolCallId(), authorizationGeneration);
            return true;
        } catch (IllegalArgumentException | IllegalStateException error) {
            LOGGER.warn("[skill_authorization] {} skill={} session={} scope={}", logTag,
                    call.manifest().skillName(), call.sessionId(), call.agentScopeId(), error);
            return false;
        }
    }

    private static void dropPendingQuietly(SkillGrantStore store, String sessionId, String agentScopeId,
            String skillName, String reason) {
        try {
            store.dropPending(sessionId, agentScopeId, skillName, reason);
        } catch (IllegalArgumentException | IllegalStateException error) {
            LOGGER.warn("[skill_authorization] pending drop failed skill={} reason={}", skillName, reason, error);
        }
    }

    /**
     * Reads the {@code SKILL.md} body again from disk, for the digest check before activation.
     *
     * @param skillName name of the skill
     * @return the body bytes, or an empty array when the body cannot be read
     */
    private byte[] readSkillMdBytes(String skillName) {
        if (skillResolver == null || skillName == null || skillName.isEmpty()) {
            return new byte[0];
        }
        Optional<SkillLocation> location;
        try {
            location = skillResolver.resolve(skillName);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException
                | UnsupportedOperationException error) {
            LOGGER.warn("[skill_authorization] skill body resolve failed skill={}", skillName, error);
            return new byte[0];
        }
        if (location.isEmpty()) {
            return new byte[0];
        }
        try {
            return Files.readAllBytes(location.get().directory().resolve(SkillLifecycleEvents.ROOT_SKILL_FILE));
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            LOGGER.warn("[skill_authorization] skill body read failed skill={} dir={}", skillName,
                    location.get().directory());
            return new byte[0];
        }
    }

    /**
     * Parses an approval answer. An explicit action that is not recognized rejects the answer rather than falling
     * back to a label; {@code approve_session} is refused when the caller does not allow it.
     *
     * @param answer the answer of the user
     * @param isAllowSession whether {@code approve_session} may be accepted
     * @return the action, or an empty optional when the answer names none
     */
    public static Optional<SkillApprovalAction> parseAnswerToAction(Object answer, boolean isAllowSession) {
        Optional<SkillApprovalAction> parsed = Optional.empty();
        if (answer instanceof SkillApprovalAction direct) {
            parsed = Optional.of(direct);
        } else if (answer instanceof List<?> answers) {
            for (Object item : answers) {
                parsed = parseAnswerToAction(item, isAllowSession);
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
            return Optional.empty();
        } else if (answer instanceof Map<?, ?> map) {
            parsed = parseMapAnswer(map);
        } else if (answer instanceof String text) {
            parsed = parseStringAnswer(text, isAllowSession);
        } else {
            // Other answer types name no action.
            parsed = Optional.empty();
        }
        if (parsed.isPresent() && parsed.get() == SkillApprovalAction.APPROVE_SESSION && !isAllowSession) {
            return Optional.empty();
        }
        return parsed;
    }

    private static Optional<SkillApprovalAction> parseMapAnswer(Map<?, ?> map) {
        Object raw = truthy(map.get("action")) ? map.get("action") : map.get("skill_action");
        if (raw != null) {
            return SkillApprovalAction.fromValue(String.valueOf(raw));
        } else if (map.get("selected_options") instanceof List<?> selected) {
            Set<String> labels = new LinkedHashSet<>();
            selected.forEach(item -> labels.add(String.valueOf(item).strip()));
            if (labels.contains("本次允许") || labels.contains("允许")) {
                return Optional.of(SkillApprovalAction.APPROVE_ONCE);
            } else if (labels.contains("仅加载不授权") || labels.contains("拒绝")) {
                return Optional.of(SkillApprovalAction.CONTINUE_WITHOUT_OVERLAY);
            } else {
                return Optional.empty();
            }
        } else {
            return Optional.empty();
        }
    }

    private static Optional<SkillApprovalAction> parseStringAnswer(String text, boolean isAllowSession) {
        Optional<SkillApprovalAction> parsed = SkillApprovalAction.fromValue(text);
        if (parsed.isPresent()) {
            return parsed;
        }
        try {
            Object value = MAPPER.readValue(text.strip(), Object.class);
            return parseAnswerToAction(value, isAllowSession);
        } catch (IOException | IllegalArgumentException error) {
            return Optional.empty();
        }
    }

    private static boolean truthy(Object value) {
        if (value == null || value instanceof Boolean isFlagValue) {
            return Boolean.TRUE.equals(value);
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0d;
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }

    private static boolean pendingMatchesManifest(Map<String, Object> pending, SkillManifest manifest) {
        return Objects.equals(pending.get("skill_name"), manifest.skillName())
                && Objects.equals(pending.get("source"), manifest.source())
                && Objects.equals(pending.get("version"), manifest.version())
                && Objects.equals(pending.get("permissions_hash"), manifest.permissionsHash())
                && Objects.equals(pending.get("skill_md_hash"), manifest.skillMdHash());
    }

    private static Optional<Object> skillField(Object skill, String name) {
        if (skill instanceof Map<?, ?> map) {
            return Optional.ofNullable(map.get(name));
        }
        if (skill instanceof SkillDescriptor descriptor) {
            Object value;
            if ("name".equals(name)) {
                value = descriptor.name();
            } else if ("directory".equals(name)) {
                value = descriptor.directory();
            } else if (descriptor.metadata() == null) {
                value = null;
            } else {
                value = descriptor.metadata().get(name);
            }
            return Optional.ofNullable(value);
        }
        return Optional.empty();
    }

    private static boolean isPlainSkillName(String skillName) {
        if (skillName == null || skillName.isEmpty()) {
            return false;
        }
        try {
            return skillName.equals(Path.of(skillName).getFileName().toString());
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    /**
     * Extracts a stable version from a registry entry; a blank or non-scalar value counts as absent.
     *
     * @param skill registry entry
     * @return the version, or an empty optional when absent
     */
    private static Optional<String> registeredSkillVersion(Object skill) {
        if (!(skill instanceof SkillDescriptor descriptor) || descriptor.metadata() == null) {
            return Optional.empty();
        }
        for (String key : List.of("version", "skill_version")) {
            Optional<String> candidate = scalarText(descriptor.metadata().get(key));
            if (candidate.isPresent()) {
                return candidate;
            }
        }
        return Optional.empty();
    }

    private static Optional<String> scalarText(Object candidate) {
        if (!(candidate instanceof String) && !(candidate instanceof Number)) {
            return Optional.empty();
        }
        String normalized = String.valueOf(candidate).strip();
        return normalized.isEmpty() ? Optional.empty() : Optional.of(normalized);
    }

    private static Map<String, Object> stringKeys(Map<?, ?> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(String.valueOf(key), value));
        return target;
    }

    /**
     * Builder of a {@link SkillAuthorizationRail}; every dependency is optional.
     */
    public static final class Builder {
        private PermissionEngine engine;
        private SkillResolver skillResolver;
        private TrustResolver trustResolver;
        private java.util.function.Supplier<Object> prebuiltDirsProvider;
        private java.util.function.Supplier<Object> builtinDirsProvider;
        private SkillIdentityRefresher skillIdentityRefresher;
        private SkillGrantStore grantStore;
        private ConfigProvider configProvider;
        private SessionConfigMerger sessionConfigMerger;
        private SceneBypass sceneBypass;
        private String agentScopeId = MAIN_AGENT_SCOPE_ID;
        private DenyConfigProvider denyConfigProvider;

        private Builder() {
        }

        /**
         * Sets the permission engine.
         *
         * @param value engine whose base policy decides the skill tool call
         * @return this builder
         */
        public Builder engine(PermissionEngine value) {
            this.engine = value;
            return this;
        }

        /**
         * Sets the skill resolver.
         *
         * @param value resolves a skill name to its location
         * @return this builder
         */
        public Builder skillResolver(SkillResolver value) {
            this.skillResolver = value;
            return this;
        }

        /**
         * Sets the trust resolver.
         *
         * @param value decides the trust of a skill directory; defaults to the built-in directory resolver
         * @return this builder
         */
        public Builder trustResolver(TrustResolver value) {
            this.trustResolver = value;
            return this;
        }

        /**
         * Sets the preinstalled skill directories provider.
         *
         * @param value supplies the preinstalled skill directories for the default trust resolver
         * @return this builder
         */
        public Builder prebuiltDirsProvider(java.util.function.Supplier<Object> value) {
            this.prebuiltDirsProvider = value;
            return this;
        }

        /**
         * Sets the built-in skill directories provider.
         *
         * @param value supplies the built-in skill directories for the default trust resolver
         * @return this builder
         */
        public Builder builtinDirsProvider(java.util.function.Supplier<Object> value) {
            this.builtinDirsProvider = value;
            return this;
        }

        /**
         * Sets the skill identity refresher.
         *
         * @param value refreshes external identity information of a skill before its manifest is read
         * @return this builder
         */
        public Builder skillIdentityRefresher(SkillIdentityRefresher value) {
            this.skillIdentityRefresher = value;
            return this;
        }

        /**
         * Sets the grant store.
         *
         * @param value store of the grants; the process-wide store is used when {@code null}
         * @return this builder
         */
        public Builder grantStore(SkillGrantStore value) {
            this.grantStore = value;
            return this;
        }

        /**
         * Sets the permissions configuration provider.
         *
         * @param value supplies the permissions configuration the decision is made against, with its
         * {@code skill_authorization.enabled} switch
         * @return this builder
         */
        public Builder configProvider(ConfigProvider value) {
            this.configProvider = value;
            return this;
        }

        /**
         * Sets the session config merger.
         *
         * @param value merges the session overlay into the global permissions
         * @return this builder
         */
        public Builder sessionConfigMerger(SessionConfigMerger value) {
            this.sessionConfigMerger = value;
            return this;
        }

        /**
         * Sets the scene bypass.
         *
         * @param value reports whether a dedicated decision scene of the host owns the call
         * @return this builder
         */
        public Builder sceneBypass(SceneBypass value) {
            this.sceneBypass = value;
            return this;
        }

        /**
         * Sets the agent scope identifier.
         *
         * @param value scope id this gate works in; defaults to {@link #MAIN_AGENT_SCOPE_ID}
         * @return this builder
         */
        public Builder agentScopeId(String value) {
            this.agentScopeId = value;
            return this;
        }

        /**
         * Sets the deny config provider.
         *
         * @param value supplies a one-off permissions configuration for the base denial check
         * @return this builder
         */
        public Builder denyConfigProvider(DenyConfigProvider value) {
            this.denyConfigProvider = value;
            return this;
        }

        /**
         * Returns the gate.
         *
         * @return the gate
         */
        public SkillAuthorizationRail build() {
            return new SkillAuthorizationRail(this);
        }
    }
}

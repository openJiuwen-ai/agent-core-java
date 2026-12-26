/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;

/**
 * Process-wide holder of the {@link SkillGrantStore} and of the authorization revocation generation.
 *
 * <p>The store is created lazily and is in-memory by default. A host that needs grants to survive a restart
 * installs a persistent store with {@link #set(SkillGrantStore)} before it accepts requests; the install must
 * happen while the default store is still empty.</p>
 *
 * <p>The generation counts revocations. An approval records the generation it started in, and a late answer to an
 * approval that was revoked in the meantime is refused, because the generation no longer matches. A shared store
 * overrides {@link SkillGrantStore#authorizationGeneration()} with a persisted value.</p>
 *
 * <p>Mirrors the module-level functions of
 * {@code openjiuwen/harness/security/skill_authorization/grant_store.py}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillGrantStores {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillGrantStores.class);

    private static final Object STORE_LOCK = new Object();
    private static final Object GENERATION_LOCK = new Object();
    private static volatile SkillGrantStore store;
    private static long globalGeneration;

    private SkillGrantStores() {
    }

    /**
     * Returns the process-wide store, created on first use.
     *
     * @return the process-wide store, created on first use
     */
    public static SkillGrantStore get() {
        SkillGrantStore current = store;
        if (current == null) {
            synchronized (STORE_LOCK) {
                current = store;
                if (current == null) {
                    current = new SkillGrantStore();
                    store = current;
                }
            }
        }
        return current;
    }

    /**
     * Returns the store installed so far; unlike {@link #get()} this creates nothing.
     *
     * @return the installed store, or an empty optional when none was installed yet
     */
    public static Optional<SkillGrantStore> peek() {
        return Optional.ofNullable(store);
    }

    /**
     * Installs a store implementation, at host start-up or in a test. Call it before requests are accepted.
     *
     * @param replacement the store to use from now on
     */
    public static void set(SkillGrantStore replacement) {
        synchronized (STORE_LOCK) {
            store = Objects.requireNonNull(replacement, "replacement");
        }
    }

    /**
     * Returns the current revocation generation, read through the installed store when there is one.
     *
     * @return the current revocation generation, read through the installed store when there is one
     */
    public static long authorizationGeneration() {
        SkillGrantStore current = store;
        return current != null ? current.authorizationGeneration() : globalAuthorizationGeneration();
    }

    /**
     * Returns the process-local revocation generation.
     *
     * @return the process-local revocation generation
     */
    public static long globalAuthorizationGeneration() {
        synchronized (GENERATION_LOCK) {
            return globalGeneration;
        }
    }

    private static long advanceGlobalAuthorizationGeneration() {
        synchronized (GENERATION_LOCK) {
            globalGeneration += 1;
            return globalGeneration;
        }
    }

    /**
     * Applies a permissions hot reload to the stored grants.
     *
     * <p>When {@code skill_authorization.enabled} turns from on to off, every grant and every pending delegated
     * approval is cleared and the generation advances, so answers still in flight can never restore a grant. When it
     * turns from off to on, skills that are already loaded are not activated; the user loads them again through
     * the skill tool. Any other reload keeps the grants.</p>
     *
     * @param oldConfig permissions config before the reload
     * @param newConfig permissions config after the reload
     */
    public static void syncGrantsOnPermissionsReload(Object oldConfig, Object newConfig) {
        boolean isEnabledBefore = SkillPermissionSchema.isSkillAuthorizationEnabled(oldConfig);
        boolean isEnabledAfter = SkillPermissionSchema.isSkillAuthorizationEnabled(newConfig);
        if (isEnabledBefore && !isEnabledAfter) {
            advanceGlobalAuthorizationGeneration();
            SubagentApprovalRegistry.getInstance().clearAll();
            get().clearAll();
            LOGGER.info("[skill_authorization] feature disabled at runtime; all grants cleared");
        } else if (isEnabledAfter && !isEnabledBefore) {
            LOGGER.info("[skill_authorization] feature enabled at runtime; already-loaded skills are NOT "
                    + "auto-activated (reload via skill_tool required)");
        } else {
            LOGGER.debug("[skill_authorization] permissions reload keeps the existing grants");
        }
    }
}

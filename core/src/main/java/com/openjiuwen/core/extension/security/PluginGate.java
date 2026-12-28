/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.exception.PluginSecurityException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enforces plugin permissions at runtime.
 *
 * <h2>Policy</h2>
 *
 * <p>Effective permissions are the intersection of what the descriptor declares and what the trust tier
 * allows. A {@link TrustLevel#PLATFORM} plugin is unrestricted; every other tier must declare each
 * capability it uses. This means a plugin author cannot escalate by editing a descriptor alone — the
 * tier caps what any declaration can grant.</p>
 *
 * <h2>Fail closed</h2>
 *
 * <p>An unknown plugin, an unparsable grant, or a request with no matching grant is denied. Silently
 * permitting on ambiguity would make the gate decorative.</p>
 *
 * @since 2026-12-17
 */
public final class PluginGate {
    private static final Logger LOG = LoggerFactory.getLogger(PluginGate.class);

    /** Capabilities the PARTNER tier is allowed to request. */
    private static final Set<PluginPermission.PermissionType> PARTNER_ALLOWED = Set.of(
            PluginPermission.PermissionType.FILE_READ,
            PluginPermission.PermissionType.FILE_WRITE,
            PluginPermission.PermissionType.HTTP,
            PluginPermission.PermissionType.THREAD,
            PluginPermission.PermissionType.STATE_READ,
            PluginPermission.PermissionType.STATE_WRITE,
            PluginPermission.PermissionType.PROMPT_CONTRIBUTE);

    /** Capabilities the UNTRUSTED tier is allowed to request. */
    private static final Set<PluginPermission.PermissionType> UNTRUSTED_ALLOWED = Set.of(
            PluginPermission.PermissionType.FILE_READ,
            PluginPermission.PermissionType.HTTP,
            PluginPermission.PermissionType.STATE_READ);

    /** Effective grants per plugin, resolved once at enable time. */
    private final Map<String, Grants> grants = new ConcurrentHashMap<>();

    /** Plugin ids explicitly granted PLATFORM trust by the host. */
    private final Set<String> platformTrusted = ConcurrentHashMap.newKeySet();

    /**
     * Grants PLATFORM trust to a plugin id.
     *
     * <p>A descriptor that declares {@code trustLevel: PLATFORM} is downgraded unless the host has
     * explicitly granted the plugin platform trust through this method first.</p>
     *
     * @param pluginId the plugin id trusted by the platform
     */
    public void grantPlatform(String pluginId) {
        if (pluginId != null && !pluginId.isBlank()) {
            platformTrusted.add(pluginId);
        }
    }

    /**
     * Revokes a previously granted platform trust.
     *
     * @param pluginId the plugin id to revoke
     */
    public void revokePlatform(String pluginId) {
        if (pluginId != null) {
            platformTrusted.remove(pluginId);
        }
    }

    /**
     * Resolves and records a plugin's effective grants.
     *
     * <p>A declared {@code PLATFORM} tier is not trusted on the descriptor's own word: it is
     * downgraded to {@link TrustLevel#UNTRUSTED} unless the host granted platform trust for this
     * plugin id. This prevents a third-party artifact from escalating to full permissions merely by
     * editing its manifest.</p>
     *
     * @param descriptor the plugin descriptor
     * @return the effective permissions
     */
    public Set<PluginPermission> register(PluginDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        TrustLevel declared = TrustLevel.from(descriptor.securityConfig().trustLevel());
        TrustLevel tier = declared;
        if (declared == TrustLevel.PLATFORM && !platformTrusted.contains(descriptor.id())) {
            LOG.warn("plugin {} declared PLATFORM trust without platform grant; downgraded to UNTRUSTED",
                    descriptor.id());
            tier = TrustLevel.UNTRUSTED;
        }
        Set<PluginPermission.PermissionType> ceiling = ceilingFor(tier);

        Set<PluginPermission> granted = ConcurrentHashMap.newKeySet();
        if (tier == TrustLevel.PLATFORM) {
            // Full access, represented by a single all-scope grant per capability family.
            for (PluginPermission.PermissionType type : PluginPermission.PermissionType.values()) {
                granted.add(new PluginPermission(type, ""));
            }
        } else {
            for (String token : descriptor.securityConfig().permissions()) {
                PluginPermission permission;
                try {
                    permission = PluginPermission.parse(token);
                } catch (IllegalArgumentException unknownType) {
                    // A typo in a grant must not grant anything, and must not abort the whole plugin.
                    continue;
                }
                if (ceiling.contains(permission.type())) {
                    granted.add(permission);
                }
            }
        }

        grants.put(descriptor.id(), new Grants(tier, Set.copyOf(granted)));
        return Set.copyOf(granted);
    }

    /**
     * Drops a plugin's grants, called when it is withdrawn.
     *
     * @param pluginId the plugin to forget
     */
    public void unregister(String pluginId) {
        if (pluginId != null) {
            grants.remove(pluginId);
        }
    }

    /**
     * The tier a plugin was registered at.
     *
     * @param pluginId the plugin to inspect
     * @return the tier, {@link TrustLevel#UNTRUSTED} when unknown
     */
    public TrustLevel trustLevelOf(String pluginId) {
        Grants current = pluginId == null ? null : grants.get(pluginId);
        return current == null ? TrustLevel.UNTRUSTED : current.tier();
    }

    /**
     * The effective permissions for a plugin.
     *
     * @param pluginId the plugin to inspect
     * @return the granted permissions, empty when unknown
     */
    public Set<PluginPermission> effectivePermissions(String pluginId) {
        Grants current = pluginId == null ? null : grants.get(pluginId);
        return current == null ? Set.of() : current.permissions();
    }

    /**
     * Checks that a plugin may exercise a capability.
     *
     * @param pluginId   the plugin acting
     * @param permission the capability requested
     * @throws PluginSecurityException when the request is not covered by the plugin's grants
     */
    public void check(String pluginId, PluginPermission permission) throws PluginSecurityException {
        Objects.requireNonNull(permission, "permission");
        if (!isAllowed(pluginId, permission)) {
            throw new PluginSecurityException(pluginId,
                    "operation not permitted at this trust level: " + permission
                            + " (tier=" + trustLevelOf(pluginId) + ")");
        }
    }

    /**
     * Whether a plugin may exercise a capability.
     *
     * @param pluginId   the plugin acting
     * @param permission the capability requested
     * @return {@code true} when a grant covers the request
     */
    public boolean isAllowed(String pluginId, PluginPermission permission) {
        Grants current = pluginId == null ? null : grants.get(pluginId);
        if (current == null) {
            // Fail closed: an unregistered plugin has no grants at all.
            return false;
        }
        if (current.tier() == TrustLevel.PLATFORM) {
            return true;
        }
        for (PluginPermission granted : current.permissions()) {
            if (granted.covers(permission)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks a file operation.
     *
     * @param pluginId the plugin acting
     * @param path     the path it wants to touch
     * @param isWrite  whether the operation writes
     * @throws PluginSecurityException when the operation is not permitted
     */
    public void checkFileAccess(String pluginId, Path path, boolean isWrite)
            throws PluginSecurityException {
        Objects.requireNonNull(path, "path");
        PluginPermission.PermissionType type = isWrite
                ? PluginPermission.PermissionType.FILE_WRITE
                : PluginPermission.PermissionType.FILE_READ;
        check(pluginId, new PluginPermission(type, PluginPermission.normalizePath(path.toString())));
    }

    /**
     * Checks a network operation.
     *
     * @param pluginId the plugin acting
     * @param host     the target host
     * @throws PluginSecurityException when the operation is not permitted
     */
    public void checkNetworkAccess(String pluginId, String host) throws PluginSecurityException {
        check(pluginId, new PluginPermission(PluginPermission.PermissionType.HTTP, host));
    }

    /**
     * Checks thread creation against a declared budget.
     *
     * <p>The grant argument is a count, so {@code THREAD:2} allows two threads. A request exceeding the
     * budget is denied rather than clamped, because silently running with fewer threads than the plugin
     * assumes would hide a real capacity problem.</p>
     *
     * @param pluginId    the plugin acting
     * @param threadCount the number of threads requested
     * @throws PluginSecurityException when the request exceeds the granted budget
     */
    public void checkThreadCreation(String pluginId, int threadCount) throws PluginSecurityException {
        Grants current = pluginId == null ? null : grants.get(pluginId);
        if (current == null) {
            throw new PluginSecurityException(pluginId, "plugin is not registered");
        }
        if (current.tier() == TrustLevel.PLATFORM) {
            return;
        }
        int budget = 0;
        boolean isDeclared = false;
        for (PluginPermission granted : current.permissions()) {
            if (granted.type() != PluginPermission.PermissionType.THREAD) {
                continue;
            }
            isDeclared = true;
            if (granted.argument().isEmpty()) {
                // An argument-less grant means "unbounded within this tier".
                return;
            }
            budget += parseCount(granted.argument());
        }
        if (!isDeclared || threadCount > budget) {
            throw new PluginSecurityException(pluginId,
                    "thread budget exceeded: requested " + threadCount
                            + ", granted " + (isDeclared ? budget : 0));
        }
    }

    private static int parseCount(String argument) {
        try {
            return Integer.parseInt(argument);
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    private static Set<PluginPermission.PermissionType> ceilingFor(TrustLevel tier) {
        return switch (tier) {
            case PLATFORM -> Set.of(PluginPermission.PermissionType.values());
            case PARTNER -> PARTNER_ALLOWED;
            case UNTRUSTED -> UNTRUSTED_ALLOWED;
        };
    }

    /** Resolved state for one plugin. */
    private record Grants(TrustLevel tier, Set<PluginPermission> permissions) {
    }
}

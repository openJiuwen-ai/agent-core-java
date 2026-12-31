/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

import java.util.Objects;

/**
 * A capability a plugin requests at runtime.
 *
 * <p>Permissions are declared in the descriptor as {@code TYPE:argument} tokens, for example
 * {@code FILE_READ:./data} or {@code THREAD:2}. The platform matches a request against the grants by
 * type, then by argument scope.</p>
 *
 * @param type     the capability family
 * @param argument the scope, meaning depends on {@code type}; empty when not applicable
 */
public record PluginPermission(PermissionType type, String argument) {

    public PluginPermission {
        Objects.requireNonNull(type, "type");
        argument = argument == null ? "" : argument.trim();
    }

    /**
     * Parses a descriptor token such as {@code FILE_READ:./data}.
     *
     * @param token the declaration
     * @return the permission
     * @throws IllegalArgumentException when the type is unknown
     */
    public static PluginPermission parse(String token) {
        Objects.requireNonNull(token, "token");
        String trimmed = token.trim();
        int separator = trimmed.indexOf(':');
        String typeToken = separator < 0 ? trimmed : trimmed.substring(0, separator);
        String argument = separator < 0 ? "" : trimmed.substring(separator + 1).trim();
        return new PluginPermission(PermissionType.from(typeToken), argument);
    }

    /**
     * Whether this grant covers a request.
     *
     * <p>Matching is by type, then by scope. An empty grant argument means "any scope"; a non-empty
     * grant only covers requests whose argument equals it or sits beneath it as a path prefix, which
     * matches the {@code FILE_READ:./data} use case without letting {@code ./data2} slip through.</p>
     *
     * @param requested the capability being exercised
     * @return {@code true} when the grant covers the request
     */
    public boolean covers(PluginPermission requested) {
        Objects.requireNonNull(requested, "requested");
        if (type != requested.type) {
            return false;
        }
        if (argument.isEmpty()) {
            return true;
        }
        if (requested.argument().isEmpty()) {
            return false;
        }
        String scope = isPathType(type) ? normalizePath(argument) : argument;
        String target = isPathType(type) ? normalizePath(requested.argument()) : requested.argument();
        if (scope.equals(target)) {
            return true;
        }
        // Path-style scoping: "./data" covers "./data/cache" but not "./database".
        String prefix = scope.endsWith("/") ? scope : scope + "/";
        return target.startsWith(prefix);
    }

    /**
     * Whether the permission's argument is a filesystem path scope.
     *
     * @param type the permission type
     * @return {@code true} for file read and write permissions
     */
    private static boolean isPathType(PermissionType type) {
        return type == PermissionType.FILE_READ || type == PermissionType.FILE_WRITE;
    }

    /**
     * Normalises a path scope by resolving {@code .} and {@code ..} segments.
     *
     * <p>Without normalisation a request such as {@code ./data/../../etc/passwd} would still start
     * with the granted prefix {@code ./data/} and pass the scope check.</p>
     *
     * @param raw the raw path scope
     * @return the normalised scope using forward slashes
     */
    static String normalizePath(String raw) {
        String unified = raw.replace('\\', '/');
        String normalized = java.nio.file.Path.of(unified).normalize().toString().replace('\\', '/');
        return normalized.isEmpty() ? "." : normalized;
    }

    @Override
    public String toString() {
        return argument.isEmpty() ? type.name() : type.name() + ":" + argument;
    }

    /** Capability families a plugin may request. */
    public enum PermissionType {
        /** Read files beneath a directory. */
        FILE_READ,

        /** Write files beneath a directory. */
        FILE_WRITE,

        /** Open outbound network connections to a host pattern. */
        HTTP,

        /** Create background threads, argument is the maximum count. */
        THREAD,

        /** Read platform state through {@code StateKeyPattern}. */
        STATE_READ,

        /** Write platform state through {@code StateKeyPattern}. */
        STATE_WRITE,

        /** Invoke MCP servers. */
        MCP_CALL,

        /** Contribute prompt sections. */
        PROMPT_CONTRIBUTE;

        /**
         * Resolves a descriptor token.
         *
         * @param token the declared type name
         * @return the matching type
         * @throws IllegalArgumentException when the type is unknown, so a typo cannot silently grant
         *                                  nothing and then fail confusingly at runtime
         */
        public static PermissionType from(String token) {
            Objects.requireNonNull(token, "token");
            for (PermissionType type : values()) {
                if (type.name().equalsIgnoreCase(token.trim())) {
                    return type;
                }
            }
            throw new IllegalArgumentException("unknown permission type '" + token + "'");
        }
    }
}

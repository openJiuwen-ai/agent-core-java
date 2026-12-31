/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Application-authorized sandbox instance. Supply a fresh instance ID after recreation.
 *
 * @since 0.1.19
 */
public record SkillSandboxTarget(String authorizationScope, String instanceId, SysOperation operation,
        Path mountedHostRoot, String targetRoot) {
    /**
     * Validates a concrete sandbox operation and normalizes its roots.
     */
    public SkillSandboxTarget {
        Objects.requireNonNull(operation);
        boolean hasIdentity = authorizationScope != null && !authorizationScope.isBlank()
                && instanceId != null && !instanceId.isBlank();
        if (!hasIdentity || operation.getMode() != OperationMode.SANDBOX || !isValidRoot(targetRoot)) {
            throw new IllegalArgumentException("Expected an authorized sandbox and an absolute target root");
        }
        if (operation.getIsolationKeyTemplate() != null
                && operation.getIsolationKeyTemplate().contains(SysOperation.TEMPLATE_SESSION_PLACEHOLDER)) {
            throw new IllegalArgumentException("Bind the sandbox operation to its concrete isolation key first");
        }
        if (mountedHostRoot != null) {
            mountedHostRoot = mountedHostRoot.toAbsolutePath().normalize();
        }
        if (targetRoot.endsWith("/") && targetRoot.length() > 1) {
            targetRoot = targetRoot.substring(0, targetRoot.length() - 1);
        }
    }

    private static boolean isValidRoot(String root) {
        return root != null && root.startsWith("/") && !root.contains("\\") && !root.contains("//")
                && java.util.Arrays.stream(root.split("/")).noneMatch(p -> ".".equals(p) || "..".equals(p));
    }

    String resolve(String relative) {
        return "/".equals(targetRoot) ? "/" + relative : targetRoot + "/" + relative;
    }
}

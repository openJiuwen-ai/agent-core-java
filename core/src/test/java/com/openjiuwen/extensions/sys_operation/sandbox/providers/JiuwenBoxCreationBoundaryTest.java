/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Deterministic direct-provider creation and reuse boundary tests.
 */
class JiuwenBoxCreationBoundaryTest {

    @Test
    void reuseExplicitCreateAThenFreshExplicitCreateBRemainDistinct() throws Exception {
        try (JiuwenBoxFakeService fake = new JiuwenBoxFakeService(false)) {
            String isolationKey = "jiuwenbox:reuse:explicit-ab";
            JiuwenBoxShellProvider providerA = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of(
                            "create_with_sandbox_id", true,
                            "sandbox_id", "explicit-A")));
            JiuwenBoxShellProvider providerB = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of(
                            "create_with_sandbox_id", true,
                            "sandbox_id", "explicit-B")));

            ExecuteCmdResult resultA = providerA.executeCmd(
                    "echo explicit-A", null, 30, null, null).join();
            String resolvedA = providerA.getSandboxId();
            ExecuteCmdResult resultB = providerB.executeCmd(
                    "echo explicit-B", null, 30, null, null).join();
            String resolvedB = providerB.getSandboxId();

            // Characterization logging only; these are not test-name or Maven-status proxies.
            fake.emitEvidence("P1-REUSE", "explicit-a-then-b", List.of(
                    "isolation_key=" + isolationKey,
                    "result_a_code=" + resultA.getCode(),
                    "result_b_code=" + resultB.getCode(),
                    "provider_a_id=" + resolvedA,
                    "provider_b_id=" + resolvedB));

            // Permanent base-compatible behavior assertions.
            assertAll(
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), resultA.getCode()),
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), resultB.getCode()),
                    () -> assertEquals("explicit-A", resolvedA),
                    () -> assertEquals("explicit-B", resolvedB),
                    () -> assertEquals(
                            List.of("explicit-A", "explicit-B"),
                            fake.createTargets,
                            "Each explicit create request must issue its own POST body"),
                    () -> assertEquals(
                            List.of("explicit-A", "explicit-B"),
                            fake.createdIds),
                    () -> assertEquals(
                            List.of("explicit-A", "explicit-B"),
                            fake.execIds,
                            "Each exec must target the physical ID created for that request"),
                    fake::assertNoUnexpectedRequests);
        }
    }

    @Test
    void reuseExistingPinnedPThenFreshDynamicCreateRemainDistinct() throws Exception {
        try (JiuwenBoxFakeService fake = new JiuwenBoxFakeService(false)) {
            String isolationKey = "jiuwenbox:reuse:pinned-dynamic";
            JiuwenBoxShellProvider pinnedProvider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of(
                            "sandbox_id", "pinned-P")));
            JiuwenBoxShellProvider dynamicProvider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of()));

            ExecuteCmdResult pinnedResult = pinnedProvider.executeCmd(
                    "echo pinned-P", null, 30, null, null).join();
            String resolvedPinned = pinnedProvider.getSandboxId();
            ExecuteCmdResult dynamicResult = dynamicProvider.executeCmd(
                    "echo dynamic", null, 30, null, null).join();
            String resolvedDynamic = dynamicProvider.getSandboxId();

            // Characterization logging only.
            fake.emitEvidence("P1-REUSE", "pinned-then-dynamic", List.of(
                    "isolation_key=" + isolationKey,
                    "pinned_result_code=" + pinnedResult.getCode(),
                    "dynamic_result_code=" + dynamicResult.getCode(),
                    "pinned_provider_id=" + resolvedPinned,
                    "dynamic_provider_id=" + resolvedDynamic));

            // Permanent base-compatible behavior assertions.
            assertAll(
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), pinnedResult.getCode()),
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), dynamicResult.getCode()),
                    () -> assertEquals("pinned-P", resolvedPinned),
                    () -> assertEquals(
                            "dynamic-1",
                            resolvedDynamic,
                            "Fresh dynamic creation must not adopt the earlier pinned ID"),
                    () -> assertEquals(
                            List.of("<absent>"),
                            fake.createTargets,
                            "Only the dynamic request may POST, with no explicit sandbox_id"),
                    () -> assertEquals(List.of("dynamic-1"), fake.createdIds),
                    () -> assertEquals(
                            List.of("pinned-P", "dynamic-1"),
                            fake.execIds),
                    () -> assertFalse(
                            fake.deletedIds.contains("pinned-P"),
                            "Dynamic creation and cleanup must never delete the launcher-pinned ID"),
                    fake::assertNoUnexpectedRequests);
        }
    }

    @Test
    void reuseSameDynamicConfigDThenDReusesOneSandbox() throws Exception {
        try (JiuwenBoxFakeService fake = new JiuwenBoxFakeService(false)) {
            String isolationKey = "jiuwenbox:reuse:dynamic-dd";
            JiuwenBoxShellProvider firstProvider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of()));
            JiuwenBoxShellProvider secondProvider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of()));

            ExecuteCmdResult firstResult = firstProvider.executeCmd(
                    "echo dynamic-first", null, 30, null, null).join();
            ExecuteCmdResult secondResult = secondProvider.executeCmd(
                    "echo dynamic-second", null, 30, null, null).join();

            fake.emitEvidence("TC-REUSE-003", "same-dynamic-d-then-d", List.of(
                    "isolation_key=" + isolationKey,
                    "first_result_code=" + firstResult.getCode(),
                    "second_result_code=" + secondResult.getCode(),
                    "first_provider_id=" + firstProvider.getSandboxId(),
                    "second_provider_id=" + secondProvider.getSandboxId()));

            assertAll(
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), firstResult.getCode()),
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), secondResult.getCode()),
                    () -> assertEquals("dynamic-1", firstProvider.getSandboxId()),
                    () -> assertEquals("dynamic-1", secondProvider.getSandboxId()),
                    () -> assertEquals(List.of("<absent>"), fake.createTargets),
                    () -> assertEquals(List.of("dynamic-1"), fake.createdIds),
                    () -> assertEquals(List.of("dynamic-1", "dynamic-1"), fake.execIds),
                    fake::assertNoUnexpectedRequests);
        }
    }

    @Test
    void reuseSameExplicitTargetAThenAStaysInOneReuseDomain() throws Exception {
        try (JiuwenBoxFakeService fake = new JiuwenBoxFakeService(false)) {
            String isolationKey = "jiuwenbox:reuse:explicit-aa";
            Map<String, Object> explicitTarget = Map.of(
                    "create_with_sandbox_id", true,
                    "sandbox_id", "explicit-A");
            JiuwenBoxShellProvider firstProvider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, explicitTarget));
            JiuwenBoxShellProvider secondProvider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, explicitTarget));

            ExecuteCmdResult firstResult = firstProvider.executeCmd(
                    "echo explicit-first", null, 30, null, null).join();
            ExecuteCmdResult secondResult = secondProvider.executeCmd(
                    "echo explicit-second", null, 30, null, null).join();

            fake.emitEvidence("TC-REUSE-003", "same-explicit-a-then-a", List.of(
                    "isolation_key=" + isolationKey,
                    "first_result_code=" + firstResult.getCode(),
                    "second_result_code=" + secondResult.getCode(),
                    "first_provider_id=" + firstProvider.getSandboxId(),
                    "second_provider_id=" + secondProvider.getSandboxId()));

            assertAll(
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), firstResult.getCode()),
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), secondResult.getCode()),
                    () -> assertEquals("explicit-A", firstProvider.getSandboxId()),
                    () -> assertEquals("explicit-A", secondProvider.getSandboxId()),
                    () -> assertEquals(
                            List.of("explicit-A"),
                            fake.createTargets,
                            "The identical explicit target must not issue a second conflicting POST"),
                    () -> assertEquals(List.of("explicit-A"), fake.createdIds),
                    () -> assertEquals(List.of("explicit-A", "explicit-A"), fake.execIds),
                    fake::assertNoUnexpectedRequests);
        }
    }


    private static SandboxGatewayConfig config(
            String baseUrl,
            String isolationKey,
            Map<String, Object> extraParams) {
        PreDeployLauncherConfig launcher = new PreDeployLauncherConfig(baseUrl);
        launcher.setSandboxType("jiuwenbox");
        launcher.setExtraParams(new LinkedHashMap<>(extraParams));
        SandboxGatewayConfig config = SandboxGatewayConfig.builder()
                .launcherConfig(launcher)
                .timeoutSeconds(30)
                .build();
        config.getParams().put(
                SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        Function<String, String> noEnvironmentPin = name -> null;
        config.getParams().put("_ojw_sandbox_env_reader", noEnvironmentPin);
        return config;
    }
}

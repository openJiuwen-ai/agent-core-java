/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.GatewayInvokeRequest;
import com.openjiuwen.core.sysop.config.PreDeployLauncherConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.sandbox.gateway.GatewayResponse;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.JiuwenBoxProviderSupport.JiuwenBoxScopeCoordinator;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Deterministic pre-publication readiness and dynamic-resource cleanup tests.
 */
class JiuwenBoxReadinessCleanupTest {

    private static final String BASE_URL = "http://coord-test.mock:8321";
    private static final String EVIDENCE_DIR_PROPERTY = JiuwenBoxFakeService.EVIDENCE_DIR_PROPERTY;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JiuwenBoxScopeCoordinator coordinator = new JiuwenBoxScopeCoordinator();

    @Test
    void readyCleanupReadiness503RetryAndReleaseDeleteEveryCreatedDynamicId() throws Exception {
        try (JiuwenBoxFakeService fake = new JiuwenBoxFakeService(true)) {
            String isolationKey = "jiuwenbox:ready-cleanup:dynamic";
            SandboxGateway gateway = new SandboxGateway();
            SandboxGatewayConfig config = config(
                    fake.baseUrl(), isolationKey, Map.of());
            GatewayInvokeRequest request = GatewayInvokeRequest.builder()
                    .opType("shell")
                    .method("executeCmd")
                    .params(Map.of("command", "echo ready-cleanup"))
                    .isolationKey(isolationKey)
                    .build();

            GatewayResponse original = gateway.handleRequest(config, request).join();
            GatewayResponse retry = gateway.handleRequest(config, request).join();
            GatewayResponse release = gateway.releaseSandbox(isolationKey, "delete").join();

            // Characterization logging only. createdIds and deletedIds contain actual HTTP IDs.
            fake.emitEvidence(
                    "TC-READY-001",
                    "managed-readiness-503-retry-release",
                    List.of(
                            "isolation_key=" + isolationKey,
                            "original_code=" + original.code(),
                            "original_message=" + original.message(),
                            "retry_code=" + retry.code(),
                            "retry_message=" + retry.message(),
                            "release_code=" + release.code(),
                            "release_message=" + release.message(),
                            "release_data=" + release.data(),
                            "terminal_driver=managed-readiness-retry-then-release-delete"));

            /*
             * Permanent behavior assertions.
             *
             * Both of these compatible outcomes pass:
             *   1. Base-style retry of A followed by DELETE A.
             *   2. Repaired compensation of A, creation of B, then DELETE B.
             *
             * A target sequence that creates A and B but deletes only B fails.
             * deletedIds is populated only for DELETE responses with status 204.
             */
            assertAll(
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), retry.code()),
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), release.code()),
                    () -> assertEquals(Boolean.TRUE, release.data()),
                    () -> assertEquals(
                            "dynamic-A",
                            fake.createdIds.stream().findFirst().orElse("<none>"),
                            "The first scripted POST must actually create A"),
                    () -> assertEquals(
                            List.of("dynamic-A"),
                            fake.describe503Ids,
                            "The A readiness fault must actually be exercised"),
                    () -> assertEquals(
                            1,
                            fake.execIds.size(),
                            "Only the successful business retry should execute"),
                    () -> assertTrue(
                            fake.deletedIds.containsAll(fake.createdIds),
                            "Every dynamically created ID must have a successful client DELETE "
                                    + "by final release; created=" + fake.createdIds
                                    + ", deleted=" + fake.deletedIds),
                    () -> assertTrue(
                            fake.createdIds.containsAll(fake.deletedIds),
                            "Managed readiness cleanup must not delete external or unrelated IDs"),
                    () -> assertTrue(
                            fake.redundantDeleteIds.isEmpty(),
                            "No DELETE attempt may follow a successful DELETE of the same ID"),
                    fake::assertNoUnexpectedRequests);
        }
    }

    @Test
    void readyCleanupDirectReadiness503RetryAndDeleteCompensateEveryCreatedDynamicId() throws Exception {
        try (JiuwenBoxFakeService fake = new JiuwenBoxFakeService(true)) {
            String isolationKey = "jiuwenbox:ready-cleanup:direct-dynamic";
            JiuwenBoxShellProvider provider = new JiuwenBoxShellProvider(
                    new SandboxEndpoint(fake.baseUrl(), null),
                    config(fake.baseUrl(), isolationKey, Map.of()));

            ExecuteCmdResult original = provider.executeCmd(
                    "echo direct-ready-cleanup", null, 30, null, null).join();
            ExecuteCmdResult retry = provider.executeCmd(
                    "echo direct-ready-cleanup", null, 30, null, null).join();
            String resolvedId = provider.getSandboxId();
            provider.deleteSandbox(resolvedId).join();

            fake.emitEvidence(
                    "TC-READY-001",
                    "direct-readiness-503-retry-delete",
                    List.of(
                            "isolation_key=" + isolationKey,
                            "original_code=" + original.getCode(),
                            "original_message=" + original.getMessage(),
                            "retry_code=" + retry.getCode(),
                            "retry_message=" + retry.getMessage(),
                            "resolved_id=" + resolvedId,
                            "terminal_driver=provider-pre-handoff-compensation-for-A;"
                                    + "direct-delete-after-retry-for-B"));

            assertAll(
                    () -> assertTrue(
                            original.getCode() != StatusCode.SUCCESS.getCode(),
                            "The direct request observing A=503 must retain its original failure"),
                    () -> assertTrue(original.getMessage().contains("503")),
                    () -> assertEquals(StatusCode.SUCCESS.getCode(), retry.getCode()),
                    () -> assertEquals(List.of("<absent>", "<absent>"), fake.createTargets),
                    () -> assertEquals(List.of("{}", "{}"), fake.createBodies),
                    () -> assertEquals(List.of("dynamic-A", "dynamic-B"), fake.createdIds),
                    () -> assertEquals(List.of("dynamic-A"), fake.describe503Ids),
                    () -> assertEquals(List.of("dynamic-B"), fake.execIds),
                    () -> assertEquals("dynamic-B", resolvedId),
                    () -> assertTrue(
                            fake.deletedIds.containsAll(fake.createdIds),
                            "Direct pre-candidate compensation must delete A and terminal delete must delete B; "
                                    + "created=" + fake.createdIds + ", deleted=" + fake.deletedIds),
                    () -> assertTrue(fake.createdIds.containsAll(fake.deletedIds)),
                    () -> assertTrue(
                            fake.redundantDeleteIds.isEmpty(),
                            "No direct DELETE attempt may follow a successful DELETE"),
                    fake::assertNoUnexpectedRequests);
        }
    }


    @Test
    void readyCleanupIOExceptionAfterCreateCompensatesDynamicId() throws Exception {
        ReadyProbeLedger ledger = new ReadyProbeLedger();
        IOException injected = new IOException("injected-ready-io");
        HttpClient http = readyHttp(ledger, request -> {
            if (ReadyProbeLedger.isCreate(request)) {
                return mockResp(201, "{\"id\":\"ready-io-D\",\"phase\":\"provisioning\"}");
            }
            if (ReadyProbeLedger.isDescribe(request)) {
                throw injected;
            }
            if (ReadyProbeLedger.isDelete(request)) {
                return ledger.deleteResponse(ReadyProbeLedger.sandboxId(request), false);
            }
            return mockResp(404, "{\"error\":\"unexpected\"}");
        });
        JiuwenBoxProviderSupport.ProviderState state = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-io", http, Map.of(), Map.of()));

        Exception actual = captureFailure(state::getSandboxId);
        ledger.emitEvidence("TC-READY-002", "direct-io-after-create", List.of(
                "terminal_driver=provider-local-finally-after-io",
                "original_failure=" + describeFailure(actual),
                "injected_failure=IOException:injected-ready-io"));

        assertAll(
                () -> assertSame(injected, actual, "Cleanup must not replace the original IOException"),
                () -> assertEquals(List.of("{}"), ledger.createBodies),
                () -> assertEquals(List.of("ready-io-D"), ledger.createdDynamicIds),
                () -> assertTrue(ledger.explicitCreatedIds.isEmpty()),
                () -> assertEquals(
                        List.of("ready-io-D:IOException:injected-ready-io"), ledger.describeFailures),
                () -> assertTrue(ledger.execIds.isEmpty()),
                () -> assertEquals(List.of("ready-io-D"), ledger.deleteAttemptIds),
                () -> assertEquals(List.of("ready-io-D"), ledger.successfulDeleteIds),
                () -> assertTrue(ledger.failedDeleteIds.isEmpty()),
                () -> assertTrue(ledger.redundantDeleteIds.isEmpty()),
                () -> assertEquals(3, ledger.events.size()),
                () -> assertTrue(ledger.unexpectedRequests.isEmpty()));
    }

    @Test
    void readyCleanupInterruptAfterCreateCompensatesDynamicId() throws Exception {
        ReadyProbeLedger ledger = new ReadyProbeLedger();
        InterruptedException injected = new InterruptedException("injected-ready-interrupt");
        HttpClient http = readyHttp(ledger, request -> {
            if (ReadyProbeLedger.isCreate(request)) {
                return mockResp(201, "{\"id\":\"ready-interrupt-D\",\"phase\":\"provisioning\"}");
            }
            if (ReadyProbeLedger.isDescribe(request)) {
                throw injected;
            }
            if (ReadyProbeLedger.isDelete(request)) {
                return ledger.deleteResponse(ReadyProbeLedger.sandboxId(request), false);
            }
            return mockResp(404, "{\"error\":\"unexpected\"}");
        });
        JiuwenBoxProviderSupport.ProviderState state = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-interrupt", http, Map.of(), Map.of()));

        Exception actual = captureFailure(state::getSandboxId);
        ledger.emitEvidence("TC-READY-003", "direct-interrupt-after-create", List.of(
                "terminal_driver=provider-local-finally-after-interrupt",
                "original_failure=" + describeFailure(actual),
                "injected_failure=InterruptedException:injected-ready-interrupt",
                "thread_interrupted_after_call=" + Thread.currentThread().isInterrupted()));

        assertAll(
                () -> assertSame(
                        injected, actual, "The exact InterruptedException must propagate after compensation"),
                () -> assertFalse(Thread.currentThread().isInterrupted()),
                () -> assertEquals(List.of("{}"), ledger.createBodies),
                () -> assertEquals(List.of("ready-interrupt-D"), ledger.createdDynamicIds),
                () -> assertEquals(
                        List.of("ready-interrupt-D:InterruptedException:injected-ready-interrupt"),
                        ledger.describeFailures),
                () -> assertTrue(ledger.execIds.isEmpty()),
                () -> assertEquals(List.of("ready-interrupt-D"), ledger.deleteAttemptIds),
                () -> assertEquals(List.of("ready-interrupt-D"), ledger.successfulDeleteIds),
                () -> assertTrue(ledger.failedDeleteIds.isEmpty()),
                () -> assertTrue(ledger.redundantDeleteIds.isEmpty()),
                () -> assertEquals(3, ledger.events.size()),
                () -> assertTrue(ledger.unexpectedRequests.isEmpty()));
    }

    @Test
    void readyCleanupNeverAutoDeletesExternalOrPinnedIds() throws Exception {
        ReadyProbeLedger ledger = new ReadyProbeLedger();
        IOException dynamicFailure = new IOException("injected-dynamic-control-io");
        IOException explicitFailure = new IOException("injected-explicit-control-io");
        AtomicInteger creates = new AtomicInteger();
        HttpClient http = readyHttp(ledger, request -> {
            if (ReadyProbeLedger.isCreate(request)) {
                String id = creates.incrementAndGet() == 1 ? "ready-control-D" : "ready-explicit-E";
                return mockResp(201, "{\"id\":\"" + id + "\",\"phase\":\"provisioning\"}");
            }
            if (ReadyProbeLedger.isDescribe(request)) {
                String id = ReadyProbeLedger.sandboxId(request);
                throw "ready-control-D".equals(id) ? dynamicFailure : explicitFailure;
            }
            if (ReadyProbeLedger.isDelete(request)) {
                return ledger.deleteResponse(ReadyProbeLedger.sandboxId(request), false);
            }
            return mockResp(404, "{\"error\":\"unexpected\"}");
        });
        JiuwenBoxProviderSupport.ProviderState dynamicState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null),
                config("ready-control-dynamic", http, Map.of(), Map.of()));
        Map<String, Object> explicitCreate = Map.of(
                "create_with_sandbox_id", true,
                "sandbox_id", "ready-explicit-E");
        JiuwenBoxProviderSupport.ProviderState explicitState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null),
                config("ready-control-explicit", http, explicitCreate, Map.of()));
        JiuwenBoxProviderSupport.ProviderState launcherPinState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null),
                config("ready-control-launcher-pin", http, Map.of("sandbox_id", "ready-pinned-P"), Map.of()));
        JiuwenBoxProviderSupport.ProviderState endpointState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, "ready-endpoint-X"),
                config("ready-control-endpoint", http, Map.of(), Map.of()));

        Exception actualDynamic = captureFailure(dynamicState::getSandboxId);
        Exception actualExplicit = captureFailure(explicitState::getSandboxId);
        String pinnedId = launcherPinState.getSandboxId();
        String endpointId = endpointState.getSandboxId();
        Set<String> protectedIds = Set.of(
                "ready-explicit-E", "ready-pinned-P", "ready-endpoint-X", "ready-unrelated-U");
        ledger.emitEvidence("TC-READY-004", "dynamic-explicit-pins-and-unrelated", List.of(
                "terminal_driver=provider-local-finally-for-dynamic-only",
                "dynamic_original_failure=" + describeFailure(actualDynamic),
                "explicit_original_failure=" + describeFailure(actualExplicit),
                "pinned_resolved_id=" + pinnedId,
                "endpoint_resolved_id=" + endpointId,
                "protected_ids=" + protectedIds));

        assertAll(
                () -> assertSame(dynamicFailure, actualDynamic),
                () -> assertSame(explicitFailure, actualExplicit),
                () -> assertEquals("ready-pinned-P", pinnedId),
                () -> assertEquals("ready-endpoint-X", endpointId),
                () -> assertEquals(2, ledger.createBodies.size()),
                () -> assertEquals("{}", ledger.createBodies.get(0)),
                () -> assertEquals(
                        "ready-explicit-E",
                        JSON.readTree(ledger.createBodies.get(1)).get("sandbox_id").asText()),
                () -> assertEquals(List.of("ready-control-D"), ledger.createdDynamicIds),
                () -> assertEquals(List.of("ready-explicit-E"), ledger.explicitCreatedIds),
                () -> assertTrue(ledger.execIds.isEmpty()),
                () -> assertEquals(List.of("ready-control-D"), ledger.deleteAttemptIds),
                () -> assertEquals(List.of("ready-control-D"), ledger.successfulDeleteIds),
                () -> assertTrue(ledger.createdDynamicIds.containsAll(ledger.successfulDeleteIds)),
                () -> assertTrue(Collections.disjoint(ledger.deleteAttemptIds, protectedIds)),
                () -> assertTrue(ledger.failedDeleteIds.isEmpty()),
                () -> assertTrue(ledger.redundantDeleteIds.isEmpty()),
                () -> assertTrue(Collections.disjoint(ledger.createdDynamicIds, protectedIds)),
                () -> assertEquals(5, ledger.events.size()),
                () -> assertTrue(ledger.unexpectedRequests.isEmpty()));
    }

    @Test
    void readyCleanupErrorAndTimeoutDoNotDoubleDeleteOrMaskFailure() throws Exception {
        ReadyProbeLedger ledger = new ReadyProbeLedger();
        AtomicInteger creates = new AtomicInteger();
        AtomicInteger timeoutDeletes = new AtomicInteger();
        HttpClient http = readyHttp(ledger, request -> {
            if (ReadyProbeLedger.isCreate(request)) {
                if (creates.incrementAndGet() == 1) {
                    return mockResp(201, "{\"id\":\"ready-error-E\",\"phase\":\"error\","
                            + "\"error_message\":\"original-error-E\"}");
                }
                return mockResp(201, "{\"id\":\"ready-timeout-T\",\"phase\":\"provisioning\"}");
            }
            if (ReadyProbeLedger.isDescribe(request)) {
                return mockResp(200, "{\"id\":\"ready-timeout-T\",\"phase\":\"provisioning\"}");
            }
            if (ReadyProbeLedger.isDelete(request)) {
                String id = ReadyProbeLedger.sandboxId(request);
                boolean shouldFail = "ready-timeout-T".equals(id)
                        && timeoutDeletes.getAndIncrement() == 0;
                return ledger.deleteResponse(id, shouldFail);
            }
            return mockResp(404, "{\"error\":\"unexpected\"}");
        });
        JiuwenBoxProviderSupport.ProviderState errorState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-error", http, Map.of(), Map.of()));
        JiuwenBoxProviderSupport.ProviderState timeoutState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-timeout", http, Map.of(
                        "provisioning_timeout_seconds", 1,
                        "provisioning_poll_interval_ms", 50), Map.of()));

        Exception actualError = captureFailure(errorState::getSandboxId);
        Exception actualTimeout = captureFailure(timeoutState::getSandboxId);
        ledger.emitEvidence("TC-READY-005", "error-and-timeout-shared-cleanup-guard", List.of(
                "terminal_driver=shared-readiness-guard-then-provider-finally",
                "error_original_failure=" + describeFailure(actualError),
                "timeout_original_failure=" + describeFailure(actualTimeout),
                "injected_failures=create-ERROR:ready-error-E;readiness-timeout:ready-timeout-T;"
                        + "first-delete-500:ready-timeout-T",
                "delete_fake=first-success-204-then-redundant-404;timeout-first-500-then-204"));

        assertAll(
                () -> assertTrue(actualError instanceof IllegalStateException),
                () -> assertEquals(
                        "Sandbox ready-error-E entered error: original-error-E", actualError.getMessage()),
                () -> assertTrue(actualTimeout instanceof TimeoutException),
                () -> assertEquals(
                        "Sandbox ready-timeout-T not ready within 1s", actualTimeout.getMessage()),
                () -> assertEquals(List.of("{}", "{}"), ledger.createBodies),
                () -> assertEquals(
                        List.of("ready-error-E", "ready-timeout-T"), ledger.createdDynamicIds),
                () -> assertTrue(ledger.explicitCreatedIds.isEmpty()),
                () -> assertTrue(ledger.execIds.isEmpty()),
                () -> assertEquals(
                        List.of("ready-error-E", "ready-timeout-T", "ready-timeout-T"),
                        ledger.deleteAttemptIds),
                () -> assertEquals(
                        List.of("ready-error-E", "ready-timeout-T"), ledger.successfulDeleteIds),
                () -> assertEquals(List.of("ready-timeout-T"), ledger.failedDeleteIds),
                () -> assertTrue(
                        ledger.redundantDeleteIds.isEmpty(),
                        "A 204-then-404 fake must observe no second attempt after either successful DELETE"),
                () -> assertEquals(2 + ledger.describeIds.size() + 3, ledger.events.size()),
                () -> assertTrue(ledger.unexpectedRequests.isEmpty()));
    }

    @Test
    void readyCleanupExplicitCreateErrorAndTimeoutPreserveBaseDeleteAndFailure() throws Exception {
        String createErrorId = "ready-explicit-create-error-E";
        String pollErrorId = "ready-explicit-poll-error-E";
        String timeoutId = "ready-explicit-timeout-E";
        String dynamicId = "ready-dynamic-control-D";
        ReadyProbeLedger ledger = new ReadyProbeLedger();
        AtomicInteger creates = new AtomicInteger();
        HttpClient http = readyHttp(ledger, request -> {
            if (ReadyProbeLedger.isCreate(request)) {
                return switch (creates.incrementAndGet()) {
                    case 1 -> mockResp(201, "{\"id\":\"" + createErrorId
                            + "\",\"phase\":\"error\",\"error_message\":\"original-create-E\"}");
                    case 2 -> mockResp(201, "{\"id\":\"" + pollErrorId
                            + "\",\"phase\":\"provisioning\"}");
                    case 3 -> mockResp(201, "{\"id\":\"" + timeoutId
                            + "\",\"phase\":\"provisioning\"}");
                    case 4 -> mockResp(201, "{\"id\":\"" + dynamicId
                            + "\",\"phase\":\"error\",\"error_message\":\"original-dynamic-D\"}");
                    default -> mockResp(500, "{\"error\":\"unexpected extra create\"}");
                };
            }
            if (ReadyProbeLedger.isDescribe(request)) {
                String id = ReadyProbeLedger.sandboxId(request);
                if (pollErrorId.equals(id)) {
                    return mockResp(200, "{\"id\":\"" + pollErrorId
                            + "\",\"phase\":\"error\",\"error_message\":\"original-poll-E\"}");
                }
                return mockResp(200, "{\"id\":\"" + timeoutId + "\",\"phase\":\"provisioning\"}");
            }
            if (ReadyProbeLedger.isDelete(request)) {
                return ledger.deleteResponse(ReadyProbeLedger.sandboxId(request), false);
            }
            return mockResp(404, "{\"error\":\"unexpected\"}");
        });
        JiuwenBoxProviderSupport.ProviderState createErrorState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-explicit-create-error", http, Map.of(
                        "create_with_sandbox_id", true,
                        "sandbox_id", createErrorId), Map.of()));
        JiuwenBoxProviderSupport.ProviderState pollErrorState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-explicit-poll-error", http, Map.of(
                        "create_with_sandbox_id", true,
                        "sandbox_id", pollErrorId), Map.of()));
        JiuwenBoxProviderSupport.ProviderState timeoutState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-explicit-timeout", http, Map.of(
                        "create_with_sandbox_id", true,
                        "sandbox_id", timeoutId,
                        "provisioning_timeout_seconds", 1,
                        "provisioning_poll_interval_ms", 50), Map.of()));
        JiuwenBoxProviderSupport.ProviderState dynamicState = new JiuwenBoxProviderSupport.ProviderState(
                new SandboxEndpoint(BASE_URL, null), config("ready-dynamic-control", http, Map.of(), Map.of()));

        Exception actualCreateError = captureFailure(createErrorState::getSandboxId);
        Exception actualPollError = captureFailure(pollErrorState::getSandboxId);
        Exception actualTimeout = captureFailure(timeoutState::getSandboxId);
        Exception actualDynamic = captureFailure(dynamicState::getSandboxId);
        ledger.emitEvidence("TC-READY-004+005", "explicit-error-timeout-base-delete-and-dynamic-control", List.of(
                "terminal_driver=legacy-best-effort-for-explicit;dynamic-guard-for-D",
                "create_error_original_failure=" + describeFailure(actualCreateError),
                "poll_error_original_failure=" + describeFailure(actualPollError),
                "timeout_original_failure=" + describeFailure(actualTimeout),
                "dynamic_original_failure=" + describeFailure(actualDynamic),
                "delete_fake=first-success-204-then-redundant-404"));

        List<String> expectedDeletes = List.of(createErrorId, pollErrorId, timeoutId, dynamicId);
        assertAll(
                () -> assertTrue(actualCreateError instanceof IllegalStateException),
                () -> assertEquals(
                        "Sandbox " + createErrorId + " entered error: original-create-E",
                        actualCreateError.getMessage()),
                () -> assertTrue(actualPollError instanceof IllegalStateException),
                () -> assertEquals(
                        "Sandbox " + pollErrorId + " entered error: original-poll-E",
                        actualPollError.getMessage()),
                () -> assertTrue(actualTimeout instanceof TimeoutException),
                () -> assertEquals(
                        "Sandbox " + timeoutId + " not ready within 1s", actualTimeout.getMessage()),
                () -> assertTrue(actualDynamic instanceof IllegalStateException),
                () -> assertEquals(
                        "Sandbox " + dynamicId + " entered error: original-dynamic-D",
                        actualDynamic.getMessage()),
                () -> assertEquals(4, ledger.createBodies.size()),
                () -> assertEquals(List.of(dynamicId), ledger.createdDynamicIds),
                () -> assertEquals(
                        List.of(createErrorId, pollErrorId, timeoutId), ledger.explicitCreatedIds),
                () -> assertTrue(ledger.execIds.isEmpty()),
                () -> assertEquals(expectedDeletes, ledger.deleteAttemptIds,
                        "Explicit ERROR/timeout paths must retain base best-effort DELETE"),
                () -> assertEquals(expectedDeletes, ledger.successfulDeleteIds),
                () -> assertTrue(ledger.failedDeleteIds.isEmpty()),
                () -> assertTrue(ledger.redundantDeleteIds.isEmpty(),
                        "No DELETE attempt may follow a successful DELETE"),
                () -> assertEquals(4 + ledger.describeIds.size() + 4, ledger.events.size()),
                () -> assertTrue(ledger.unexpectedRequests.isEmpty()));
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

    private SandboxGatewayConfig config(
            String isolationKey,
            HttpClient httpClient,
            Map<String, Object> extraParams,
            Map<String, Object> customParams) {
        PreDeployLauncherConfig launcher = new PreDeployLauncherConfig(BASE_URL);
        launcher.setSandboxType("jiuwenbox");
        launcher.setExtraParams(new LinkedHashMap<>(extraParams));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(SandboxLifecycleProvider.ISOLATION_KEY_PARAM, isolationKey);
        params.put("_ojw_http_client", httpClient);
        params.put(JiuwenBoxProviderSupport.SCOPE_COORDINATOR_PARAM, coordinator);
        params.put(JiuwenBoxProviderSupport.RECREATE_RETRY_DELAY_MILLIS_PARAM, 0L);
        params.putAll(customParams);
        return SandboxGatewayConfig.builder()
                .launcherConfig(launcher)
                .timeoutSeconds(30)
                .params(params)
                .build();
    }

    private static Exception captureFailure(JiuwenBoxScopeCoordinator.CheckedRunnable action) {
        try {
            action.run();
            return null;
        } catch (Exception exception) {
            return exception;
        }
    }

    private static String describeFailure(Exception failure) {
        return failure == null
                ? "<none>"
                : failure.getClass().getName() + ":" + failure.getMessage();
    }

    private static HttpClient readyHttp(ReadyProbeLedger ledger, HttpHandler handler) throws Exception {
        return mockHttp(request -> {
            try {
                HttpResponse<String> response = handler.handle(request);
                ledger.recordResponse(request, response);
                return response;
            } catch (IOException | InterruptedException exception) {
                ledger.recordFailure(request, exception);
                throw exception;
            }
        });
    }

    private static final class ReadyProbeLedger {
        private static final String SANDBOXES_PATH = "/api/v1/sandboxes";

        private final List<String> events = new CopyOnWriteArrayList<>();
        private final List<String> createBodies = new CopyOnWriteArrayList<>();
        private final List<String> createdDynamicIds = new CopyOnWriteArrayList<>();
        private final List<String> explicitCreatedIds = new CopyOnWriteArrayList<>();
        private final List<String> describeIds = new CopyOnWriteArrayList<>();
        private final List<String> describeFailures = new CopyOnWriteArrayList<>();
        private final List<String> execIds = new CopyOnWriteArrayList<>();
        private final List<String> deleteAttemptIds = new CopyOnWriteArrayList<>();
        private final List<String> successfulDeleteIds = new CopyOnWriteArrayList<>();
        private final List<String> failedDeleteIds = new CopyOnWriteArrayList<>();
        private final List<String> redundantDeleteIds = new CopyOnWriteArrayList<>();
        private final List<String> unexpectedRequests = new CopyOnWriteArrayList<>();

        private static boolean isCreate(HttpRequest request) {
            return "POST".equals(request.method()) && SANDBOXES_PATH.equals(request.uri().getPath());
        }

        private static boolean isDescribe(HttpRequest request) {
            return "GET".equals(request.method())
                    && request.uri().getPath().matches(SANDBOXES_PATH + "/[^/]+");
        }

        private static boolean isDelete(HttpRequest request) {
            return "DELETE".equals(request.method())
                    && request.uri().getPath().matches(SANDBOXES_PATH + "/[^/]+");
        }

        private static boolean isExec(HttpRequest request) {
            return "POST".equals(request.method())
                    && request.uri().getPath().matches(SANDBOXES_PATH + "/[^/]+/exec");
        }

        private static String sandboxId(HttpRequest request) {
            String path = request.uri().getPath();
            String suffix = path.substring((SANDBOXES_PATH + "/").length());
            int slash = suffix.indexOf('/');
            return slash < 0 ? suffix : suffix.substring(0, slash);
        }

        private HttpResponse<String> deleteResponse(String sandboxId, boolean shouldFail) {
            deleteAttemptIds.add(sandboxId);
            if (successfulDeleteIds.contains(sandboxId)) {
                failedDeleteIds.add(sandboxId);
                redundantDeleteIds.add(sandboxId);
                events.add("DELETE id=" + sandboxId + " status=404 redundant=true");
                return mockResp(404, "{\"error\":\"already deleted\"}");
            }
            if (shouldFail) {
                failedDeleteIds.add(sandboxId);
                events.add("DELETE id=" + sandboxId + " status=500");
                return mockResp(500, "{\"error\":\"injected cleanup failure\"}");
            }
            successfulDeleteIds.add(sandboxId);
            events.add("DELETE id=" + sandboxId + " status=204");
            return mockResp(204, "");
        }

        private void recordResponse(HttpRequest request, HttpResponse<String> response) throws Exception {
            if (isCreate(request)) {
                recordCreate(request, response);
                return;
            }
            if (isDescribe(request)) {
                String id = sandboxId(request);
                describeIds.add(id);
                events.add("GET_DESCRIBE id=" + id + " status=" + response.statusCode()
                        + " body=" + response.body());
                return;
            }
            if (isExec(request)) {
                String id = sandboxId(request);
                execIds.add(id);
                events.add("POST_EXEC id=" + id + " status=" + response.statusCode());
                return;
            }
            if (!isDelete(request)) {
                recordUnexpected(request, response.statusCode());
            }
        }

        private void recordCreate(HttpRequest request, HttpResponse<String> response) throws Exception {
            JsonNode body = JSON.readTree(readBody(request));
            String canonicalBody = body == null ? "null" : JSON.writeValueAsString(body);
            createBodies.add(canonicalBody);
            JsonNode targetNode = body == null ? null : body.get("sandbox_id");
            String target = targetNode != null && targetNode.isTextual() && !targetNode.asText().isBlank()
                    ? targetNode.asText() : null;
            JsonNode responseBody = response.statusCode() == 201 ? JSON.readTree(response.body()) : null;
            String responseId = responseBody == null || responseBody.get("id") == null
                    ? "<none>" : responseBody.get("id").asText();
            if (response.statusCode() == 201) {
                if (target == null) {
                    createdDynamicIds.add(responseId);
                } else {
                    explicitCreatedIds.add(responseId);
                }
            }
            events.add("POST_CREATE target=" + (target == null ? "<absent>" : target)
                    + " response_id=" + responseId + " status=" + response.statusCode()
                    + " body=" + canonicalBody);
        }

        private void recordFailure(HttpRequest request, Exception failure) {
            if (isDescribe(request)) {
                String id = sandboxId(request);
                String description = id + ":" + failure.getClass().getSimpleName()
                        + ":" + failure.getMessage();
                describeIds.add(id);
                describeFailures.add(description);
                events.add("GET_DESCRIBE id=" + id + " failure=" + description);
                return;
            }
            events.add(request.method() + " path=" + request.uri().getPath()
                    + " failure=" + failure.getClass().getSimpleName() + ":" + failure.getMessage());
        }

        private void recordUnexpected(HttpRequest request, int status) {
            String event = "UNEXPECTED method=" + request.method()
                    + " path=" + request.uri().getPath() + " status=" + status;
            unexpectedRequests.add(event);
            events.add(event);
        }

        private void emitEvidence(String caseId, String scenario, List<String> observations) throws IOException {
            List<String> lines = new ArrayList<>();
            lines.add("case_id=" + caseId);
            lines.add("scenario=" + scenario);
            lines.addAll(observations);
            lines.add("create_bodies=" + createBodies);
            lines.add("created_dynamic_ids=" + createdDynamicIds);
            lines.add("explicit_created_ids=" + explicitCreatedIds);
            lines.add("describe_ids=" + describeIds);
            lines.add("describe_failures=" + describeFailures);
            lines.add("exec_ids=" + execIds);
            lines.add("delete_attempt_ids=" + deleteAttemptIds);
            lines.add("successful_delete_ids=" + successfulDeleteIds);
            lines.add("failed_delete_ids=" + failedDeleteIds);
            lines.add("redundant_delete_ids=" + redundantDeleteIds);
            lines.add("unexpected_requests=" + unexpectedRequests);
            for (int index = 0; index < events.size(); index++) {
                lines.add("event[" + (index + 1) + "]=" + events.get(index));
            }
            String rendered = String.join(System.lineSeparator(), lines) + System.lineSeparator();
            String marker = caseId + ":" + scenario;
            System.out.print("JIWENBOX-READY-EVIDENCE-BEGIN " + marker + System.lineSeparator()
                    + rendered + "JIWENBOX-READY-EVIDENCE-END " + marker + System.lineSeparator());
            String evidenceDirectory = System.getProperty(EVIDENCE_DIR_PROPERTY);
            if (evidenceDirectory != null && !evidenceDirectory.isBlank()) {
                Path output = Path.of(evidenceDirectory).resolve(scenario + ".log");
                Files.createDirectories(output.getParent());
                Files.writeString(output, rendered, StandardCharsets.UTF_8);
            }
        }
    }

    @FunctionalInterface
    private interface HttpHandler {
        HttpResponse<String> handle(HttpRequest request) throws Exception;
    }

    private static String readBody(HttpRequest request) throws InterruptedException {
        if (request.bodyPublisher().isEmpty()) {
            return "";
        }
        StringBuilder body = new StringBuilder();
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                body.append(new String(bytes, StandardCharsets.UTF_8));
            }

            @Override
            public void onError(Throwable throwable) {
                failure.set(throwable);
                completed.countDown();
            }

            @Override
            public void onComplete() {
                completed.countDown();
            }
        });
        assertTrue(completed.await(5, TimeUnit.SECONDS), "Timed out reading the HTTP request body");
        if (failure.get() != null) {
            throw new AssertionError("Unable to read the HTTP request body", failure.get());
        }
        return body.toString();
    }

    private static HttpClient mockHttp(HttpHandler handler) throws Exception {
        HttpClient client = mock(HttpClient.class);
        when(client.send(any(HttpRequest.class), any())).thenAnswer(inv -> {
            HttpRequest request = inv.getArgument(0);
            return withLifecycleDefaults(request, handler.handle(request));
        });
        return client;
    }

    private static HttpResponse<String> withLifecycleDefaults(
            HttpRequest request, HttpResponse<String> response) {
        String path = request.uri().getPath();
        int status = response.statusCode();
        if ("POST".equals(request.method()) && "/api/v1/sandboxes".equals(path) && status == 201) {
            return mockResp(status, withReadyPhase(response.body()));
        }
        if ("GET".equals(request.method()) && path.matches("/api/v1/sandboxes/[^/]+")
                && status >= 200 && status < 300
                && (response.body() == null || !response.body().contains("\"phase\""))) {
            String sandboxId = path.substring(path.lastIndexOf('/') + 1);
            return mockResp(200, "{\"id\":\"" + sandboxId
                    + "\",\"phase\":\"ready\",\"runtime\":\"process\"}");
        }
        return response;
    }

    private static String withReadyPhase(String body) {
        if (body != null && body.contains("\"phase\"")) {
            return body;
        }
        String payload = body == null || body.isBlank() ? "{}" : body;
        int closingBrace = payload.lastIndexOf('}');
        String separator = payload.substring(0, closingBrace).trim().equals("{") ? "" : ",";
        return payload.substring(0, closingBrace) + separator
                + "\"phase\":\"ready\",\"runtime\":\"process\"}";
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockResp(int statusCode, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        return response;
    }
}

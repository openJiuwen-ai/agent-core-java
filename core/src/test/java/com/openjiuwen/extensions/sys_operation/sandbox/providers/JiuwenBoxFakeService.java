/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

final class JiuwenBoxFakeService implements AutoCloseable {
    static final String EVIDENCE_DIR_PROPERTY = "jiuwenbox.evidence.dir";
    private static final String SANDBOXES_PATH = "/api/v1/sandboxes";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final boolean readinessFailure;
    private final AtomicInteger createSequence = new AtomicInteger();
    private final AtomicInteger aDescribeSequence = new AtomicInteger();

    private final List<String> events = new CopyOnWriteArrayList<>();
    final List<String> createTargets = new CopyOnWriteArrayList<>();
    final List<String> createBodies = new CopyOnWriteArrayList<>();
    final List<String> createdIds = new CopyOnWriteArrayList<>();
    final List<String> describeIds = new CopyOnWriteArrayList<>();
    final List<String> describe503Ids = new CopyOnWriteArrayList<>();
    final List<String> execIds = new CopyOnWriteArrayList<>();
    final List<String> deleteAttemptIds = new CopyOnWriteArrayList<>();
    final List<String> deletedIds = new CopyOnWriteArrayList<>();
    final List<String> failedDeleteIds = new CopyOnWriteArrayList<>();
    final List<String> redundantDeleteIds = new CopyOnWriteArrayList<>();
    private final Set<String> successfulDeleteIds = ConcurrentHashMap.newKeySet();

    JiuwenBoxFakeService(boolean readinessFailure) throws IOException {
        this.readinessFailure = readinessFailure;
        server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String requestBody = new String(
                    exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();

            if ("POST".equals(method) && SANDBOXES_PATH.equals(path)) {
                handleCreate(exchange, requestBody);
                return;
            }

            String prefix = SANDBOXES_PATH + "/";
            if (path.startsWith(prefix)) {
                String[] segments = path.substring(prefix.length()).split("/");
                String sandboxId = segments[0];

                if ("GET".equals(method) && segments.length == 1) {
                    handleDescribe(exchange, sandboxId);
                    return;
                }
                if ("POST".equals(method)
                        && segments.length == 2
                        && "exec".equals(segments[1])) {
                    execIds.add(sandboxId);
                    record("POST_EXEC id=" + sandboxId + " status=200");
                    writeJson(
                            exchange,
                            200,
                            "{\"stdout\":\"ok\\n\","
                                    + "\"stderr\":\"\",\"exit_code\":0}");
                    return;
                }
                if ("DELETE".equals(method) && segments.length == 1) {
                    deleteAttemptIds.add(sandboxId);
                    if (!successfulDeleteIds.add(sandboxId)) {
                        failedDeleteIds.add(sandboxId);
                        redundantDeleteIds.add(sandboxId);
                        record("DELETE id=" + sandboxId + " status=404 redundant=true");
                        writeJson(exchange, 404, "{\"error\":\"already deleted\"}");
                        return;
                    }
                    // Only a successful DELETE is recorded as cleanup.
                    deletedIds.add(sandboxId);
                    record("DELETE id=" + sandboxId + " status=204");
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
            }

            record("UNEXPECTED method=" + method
                    + " path=" + path + " status=404");
            writeJson(
                    exchange,
                    404,
                    "{\"error\":\"unexpected test request\"}");
        } finally {
            exchange.close();
        }
    }

    private void handleCreate(
            HttpExchange exchange,
            String requestBody) throws IOException {
        JsonNode body = JSON.readTree(requestBody);
        JsonNode targetNode = body == null ? null : body.get("sandbox_id");
        String target = targetNode == null || targetNode.isNull()
                ? null
                : targetNode.asText();

        int sequence = createSequence.incrementAndGet();
        String createdId;
        String phase;
        if (readinessFailure) {
            createdId = sequence == 1 ? "dynamic-A" : "dynamic-B";
            phase = "provisioning";
        } else {
            createdId = target == null || target.isBlank()
                    ? "dynamic-" + sequence
                    : target;
            phase = "ready";
        }

        String canonicalBody = body == null
                ? "null"
                : JSON.writeValueAsString(body);
        createTargets.add(target == null ? "<absent>" : target);
        createBodies.add(canonicalBody);
        createdIds.add(createdId);
        record("POST_CREATE target="
                + (target == null ? "<absent>" : target)
                + " response_id=" + createdId
                + " status=201 phase=" + phase
                + " body=" + canonicalBody);
        writeJson(
                exchange,
                201,
                "{\"id\":\"" + createdId + "\",\"phase\":\"" + phase
                        + "\",\"runtime\":\"process\"}");
    }

    private void handleDescribe(
            HttpExchange exchange,
            String sandboxId) throws IOException {
        describeIds.add(sandboxId);
        boolean inject503 = readinessFailure
                && "dynamic-A".equals(sandboxId)
                && aDescribeSequence.incrementAndGet() == 1;
        if (inject503) {
            describe503Ids.add(sandboxId);
            record("GET_DESCRIBE id=" + sandboxId + " status=503");
            writeJson(
                    exchange,
                    503,
                    "{\"error\":\"injected readiness unavailable\"}");
            return;
        }

        record("GET_DESCRIBE id=" + sandboxId
                + " status=200 phase=ready");
        writeJson(
                exchange,
                200,
                "{\"id\":\"" + sandboxId
                        + "\",\"phase\":\"ready\",\"runtime\":\"process\"}");
    }

    private void record(String event) {
        events.add(event);
    }

    void assertNoUnexpectedRequests() {
        assertTrue(
                events.stream().noneMatch(event -> event.startsWith("UNEXPECTED")),
                "Unexpected HTTP events: " + events);
    }

    void emitEvidence(
            String candidate,
            String scenario,
            List<String> observations) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("candidate=" + candidate);
        lines.add("scenario=" + scenario);
        lines.add("base_url=" + baseUrl());
        lines.addAll(observations);
        lines.add("create_targets=" + createTargets);
        lines.add("create_bodies=" + createBodies);
        lines.add("created_ids=" + createdIds);
        lines.add("describe_ids=" + describeIds);
        lines.add("describe_503_ids=" + describe503Ids);
        lines.add("exec_ids=" + execIds);
        lines.add("delete_attempt_ids=" + deleteAttemptIds);
        lines.add("delete_ids=" + deletedIds);
        lines.add("failed_delete_ids=" + failedDeleteIds);
        lines.add("redundant_delete_ids=" + redundantDeleteIds);
        for (int index = 0; index < events.size(); index++) {
            lines.add("event[" + (index + 1) + "]=" + events.get(index));
        }

        String rendered = String.join(System.lineSeparator(), lines)
                + System.lineSeparator();
        String marker = candidate + ":" + scenario;
        System.out.print("JIWENBOX-EVIDENCE-BEGIN " + marker
                + System.lineSeparator()
                + rendered
                + "JIWENBOX-EVIDENCE-END " + marker
                + System.lineSeparator());

        String evidenceDirectory = System.getProperty(EVIDENCE_DIR_PROPERTY);
        if (evidenceDirectory != null && !evidenceDirectory.isBlank()) {
            Path output = Path.of(evidenceDirectory)
                    .resolve(scenario + ".log");
            Files.createDirectories(output.getParent());
            Files.writeString(output, rendered, StandardCharsets.UTF_8);
        }
    }

    private static void writeJson(
            HttpExchange exchange,
            int status,
            String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(
                "Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

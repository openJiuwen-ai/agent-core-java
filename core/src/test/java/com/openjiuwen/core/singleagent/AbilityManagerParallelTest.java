/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Parallel execution coverage for {@link AbilityManager}, mirroring Python's
 * {@code parallel_tool_calls} behaviour.
 */
class AbilityManagerParallelTest {

    private final List<String> toolIds = new ArrayList<>();
    private AbilityManager manager;

    @BeforeEach
    void setUp() {
        manager = new AbilityManager();
    }

    @AfterEach
    void tearDown() {
        for (String toolId : toolIds) {
            Runner.resourceMgr().removeTool(toolId, null, TagMatchStrategy.ALL, true);
        }
        toolIds.clear();
        SessionContextHolder.clearCurrentSession();
    }

    @Test
    @DisplayName("多个 ToolCall 默认并行执行并保持输入顺序")
    void executeRunsMultipleToolCallsInParallelAndKeepsResultOrder() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        String firstId = registerBlockingTool("parallel-first", bothStarted);
        String secondId = registerBlockingTool("parallel-second", bothStarted);

        long start = System.nanoTime();
        List<AbilityManager.ExecutionResult> results = manager.execute(
                List.of(
                        ToolCall.builder().id("tc-1").name(firstId).arguments("{}").build(),
                        ToolCall.builder().id("tc-2").name(secondId).arguments("{}").build()
                ),
                true
        );
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(results).hasSize(2);
        assertThat(String.valueOf(results.get(0).result())).contains("name=" + firstId);
        assertThat(String.valueOf(results.get(1).result())).contains("name=" + secondId);
        assertThat(String.valueOf(results.get(0).result())).contains("parallel=true");
        assertThat(String.valueOf(results.get(1).result())).contains("parallel=true");
        assertThat(elapsedMillis).isLessThan(1500L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void toolBodyKeepsTheCallingSpan(boolean isParallel) {
        String toolId = "trace-context-" + UUID.randomUUID();
        ToolCard card = ToolCard.builder().id(toolId).name(toolId).description("Read the current span").build();
        LocalFunction tool = new LocalFunction(card, inputs -> Span.current().getSpanContext());
        Runner.resourceMgr().addTool(tool, null);
        toolIds.add(toolId);
        manager.add(card);

        var agent = new ReActAgent(AgentCard.builder().id("trace-context-agent").name("trace-context-agent").build());
        var context = new AgentCallbackContext(agent);
        List<ToolCall> calls = List.of(
                ToolCall.builder().id("first").name(toolId).arguments("{}").build(),
                ToolCall.builder().id("second").name(toolId).arguments("{}").build());
        SpanContext parent = SpanContext.create("0123456789abcdef0123456789abcdef", "0123456789abcdef",
                TraceFlags.getSampled(), TraceState.getDefault());

        try (Scope ignored = Span.wrap(parent).makeCurrent()) {
            assertThat(manager.execute(context, calls, isParallel, null))
                    .extracting(AbilityManager.ExecutionResult::result).containsExactly(parent, parent);
        }
        assertThat(manager.execute(context, calls, isParallel, null))
                .extracting(AbilityManager.ExecutionResult::result)
                .containsExactly(SpanContext.getInvalid(), SpanContext.getInvalid());
    }

    @Test
    @DisplayName("parallel_tool_calls=false 时串行执行")
    void executeRunsSequentiallyWhenParallelDisabled() {
        List<String> order = new ArrayList<>();
        String firstId = registerOrderingTool("serial-first", true, order);
        String secondId = registerOrderingTool("serial-second", true, order);

        List<AbilityManager.ExecutionResult> results = manager.execute(
                List.of(
                        ToolCall.builder().id("tc-1").name(firstId).arguments("{}").build(),
                        ToolCall.builder().id("tc-2").name(secondId).arguments("{}").build()
                ),
                false
        );

        assertThat(results).hasSize(2);
        assertThat(order).containsExactly(firstId, secondId);
        assertThat(String.valueOf(results.get(0).result())).contains(firstId);
        assertThat(String.valueOf(results.get(1).result())).contains(secondId);
    }

    @Test
    @DisplayName("同一 file_path 的文件工具按输入顺序串行")
    void executeSerializesSameFilePathInEmittedOrder() {
        List<String> order = new ArrayList<>();
        registerNamedFileTool("read_file", order);
        registerNamedFileTool("write_file", order);

        List<AbilityManager.ExecutionResult> results = manager.execute(
                List.of(
                        ToolCall.builder().id("tc-1").name("read_file")
                                .arguments("{\"file_path\":\"D:/tmp/same.txt\"}").build(),
                        ToolCall.builder().id("tc-2").name("write_file")
                                .arguments("{\"file_path\":\"D:/tmp/same.txt\"}").build()
                ),
                true
        );

        assertThat(results).hasSize(2);
        assertThat(String.valueOf(results.get(0).result())).contains("name=read_file");
        assertThat(String.valueOf(results.get(1).result())).contains("name=write_file");
        assertThat(order).containsExactly("read_file", "write_file");
    }

    @Test
    @DisplayName("仅注册在 resourceMgr 的工具按卡声明并行（resume 路径查找回退）")
    void resourceManagerRegisteredToolWithoutLocalCard_isParallelSafe() {
        String toolId = "resource-only-" + UUID.randomUUID();
        LocalFunction tool = new LocalFunction(
                ToolCard.builder().id(toolId).name(toolId).description("resource-only").build(),
                inputs -> "resource-only-result");
        Runner.resourceMgr().addTool(tool, null);
        toolIds.add(toolId);

        assertThat(manager.isParallelSafeToolCall(
                ToolCall.builder().id("tc-resource-only").name(toolId).arguments("{}").build())).isTrue();
    }

    @Test
    @DisplayName("未注册的工具名默认不并行（未知即串行）")
    void unknownToolName_isNotParallelSafe() {
        ToolCall unknown = ToolCall.builder().id("tc-unknown").name("missing-tool").arguments("{}").build();

        assertThat(manager.isParallelSafeToolCall(unknown)).isFalse();
        assertThat(manager.isParallelSafeToolCall(null)).as("null call keeps legacy no-op semantics").isTrue();
    }

    @Test
    @DisplayName("parallel_safe=false 的工具形成独占屏障")
    void executeTreatsNonParallelSafeToolAsBarrier() {
        List<String> order = new ArrayList<>();
        String firstId = registerOrderingTool("safe-first", true, order);
        String barrierId = registerOrderingTool("unsafe-barrier", false, order);
        String lastId = registerOrderingTool("safe-last", true, order);

        List<AbilityManager.ExecutionResult> results = manager.execute(
                List.of(
                        ToolCall.builder().id("tc-1").name(firstId).arguments("{}").build(),
                        ToolCall.builder().id("tc-2").name(barrierId).arguments("{}").build(),
                        ToolCall.builder().id("tc-3").name(lastId).arguments("{}").build()
                ),
                true
        );

        assertThat(results).hasSize(3);
        assertThat(order).containsExactly(firstId, barrierId, lastId);
        assertThat(String.valueOf(results.get(1).result())).contains("parallel_safe=false");
    }

    @Test
    @DisplayName("并行执行时 worker 线程可读取 SessionContextHolder")
    void parallelExecuteKeepsSessionContextAvailableInWorkerThreads() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        String firstId = registerSessionAwareTool("session-first", bothStarted);
        String secondId = registerSessionAwareTool("session-second", bothStarted);

        AgentSession session = AgentSession.createAgentSession("worker-session", null, null);
        SessionContextHolder.setCurrentSession(session);
        List<AbilityManager.ExecutionResult> results = manager.execute(
                List.of(
                        ToolCall.builder().id("tc-s1").name(firstId).arguments("{}").build(),
                        ToolCall.builder().id("tc-s2").name(secondId).arguments("{}").build()
                ),
                true
        );

        assertThat(results).hasSize(2);
        assertThat(results).extracting(result -> String.valueOf(result.result()))
                .allMatch(text -> text.contains("session=worker-session"));
    }

    @Test
    @DisplayName("maxParallelToolCalls=1 时独立工具串行执行")
    void executeRespectsMaxParallelToolCalls() {
        List<String> order = new ArrayList<>();
        String firstId = registerOrderingTool("cap-first", true, order);
        String secondId = registerOrderingTool("cap-second", true, order);

        AgentCallbackContext ctx = new AgentCallbackContext();
        ctx.setConfig(ReActAgentConfig.builder().maxParallelToolCalls(1).build());

        long start = System.nanoTime();
        List<AbilityManager.ExecutionResult> results = manager.execute(
                ctx,
                List.of(
                        ToolCall.builder().id("tc-1").name(firstId).arguments("{}").build(),
                        ToolCall.builder().id("tc-2").name(secondId).arguments("{}").build()
                ),
                null,
                true,
                null,
                null
        );
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(results).hasSize(2);
        // maxParallelToolCalls 承诺的是并发上限（串行性），而非 FIFO 执行顺序：
        // 每个独立工具进入独立 lane 后并发争抢一个非公平 Semaphore 许可，
        // 哪个 lane 先拿到许可取决于线程池调度，顺序不做保证。
        // 串行性由耗时断言保证（两个 80ms 工具并行执行总耗时约 80ms，串行约 160ms）。
        assertThat(order).containsExactlyInAnyOrder(firstId, secondId);
        assertThat(elapsedMillis).isGreaterThanOrEqualTo(140L);
    }

    private String registerBlockingTool(String prefix, CountDownLatch bothStarted) {
        return registerThreadCapturingTool(prefix, bothStarted, new AtomicReference<>(), true);
    }

    private String registerThreadCapturingTool(
            String prefix,
            CountDownLatch bothStarted,
            AtomicReference<String> threadName,
            boolean awaitPeer
    ) {
        String toolId = prefix + "-" + UUID.randomUUID();
        LocalFunction tool = new LocalFunction(
                ToolCard.builder().id(toolId).name(toolId).description(prefix).inputParams(Map.of(
                        "type", "object", "properties", Map.of(), "required", List.of()
                )).build(),
                inputs -> {
                    threadName.set(Thread.currentThread().getName());
                    bothStarted.countDown();
                    boolean parallel = awaitPeer && await(bothStarted);
                    return "name=" + toolId + ":parallel=" + parallel
                            + ":thread=" + Thread.currentThread().getName();
                }
        );
        Runner.resourceMgr().addTool(tool, null);
        toolIds.add(toolId);
        manager.add(tool.getCard());
        return toolId;
    }

    private void registerNamedFileTool(String name, List<String> order) {
        Runner.resourceMgr().removeTool(name, null, TagMatchStrategy.ALL, true);
        LocalFunction tool = new LocalFunction(
                ToolCard.builder().id(name).name(name).description(name).inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of("file_path", Map.of("type", "string")),
                        "required", List.of("file_path")
                )).build(),
                inputs -> {
                    synchronized (order) {
                        order.add(name);
                    }
                    sleepQuietly(80);
                    return "name=" + name;
                }
        );
        Runner.resourceMgr().addTool(tool, null);
        toolIds.add(name);
        manager.add(tool.getCard());
    }

    private String registerOrderingTool(String prefix, boolean parallelSafe, List<String> order) {
        String toolId = prefix + "-" + UUID.randomUUID();
        LocalFunction tool = new LocalFunction(
                ToolCard.builder()
                        .id(toolId)
                        .name(toolId)
                        .description(prefix)
                        .inputParams(Map.of("type", "object", "properties", Map.of(), "required", List.of()))
                        .parallelSafe(parallelSafe)
                        .build(),
                inputs -> {
                    synchronized (order) {
                        order.add(toolId);
                    }
                    sleepQuietly(80);
                    return "name=" + toolId + ":parallel_safe=" + parallelSafe;
                }
        );
        Runner.resourceMgr().addTool(tool, null);
        toolIds.add(toolId);
        manager.add(tool.getCard());
        return toolId;
    }

    private String registerSessionAwareTool(String prefix, CountDownLatch bothStarted) {
        String toolId = prefix + "-" + UUID.randomUUID();
        LocalFunction tool = new LocalFunction(
                ToolCard.builder().id(toolId).name(toolId).description(prefix).inputParams(Map.of(
                        "type", "object", "properties", Map.of(), "required", List.of()
                )).build(),
                (LocalFunction.ContextFunction) (inputs, kwargs) -> {
                    bothStarted.countDown();
                    await(bothStarted);
                    Object current = SessionContextHolder.getCurrentSession();
                    return "session=" + SessionContextHolder.resolveSessionId(current);
                }
        );
        Runner.resourceMgr().addTool(tool, null);
        toolIds.add(toolId);
        manager.add(tool.getCard());
        return toolId;
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

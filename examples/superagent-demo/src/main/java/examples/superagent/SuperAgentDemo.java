/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.harness.superagent.api.SuperAgentConfig;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerState;
import com.openjiuwen.harness.superagent.api.spi.UserDeliveryPort;
import com.openjiuwen.harness.superagent.runtime.SuperAgentService;
import com.openjiuwen.harness.superagent.sentinel.InterventionRecord;
import com.openjiuwen.harness.superagent.sentinel.SentinelConfig;
import com.openjiuwen.harness.superagent.store.FileSuperAgentStore;
import examples.superagent.SuperAgentFactoryPort.ModelSetup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * End-to-end demo of the Super Agent architecture in {@code com.openjiuwen.harness.superagent}.
 *
 * <p>A long-lived Master receives the user's requests (and environment triggers) and
 * dispatches every piece of work to a Worker. The Worker executes the task with its tools
 * and reports back, and the Master relays the result to the user. Seven scenarios run in
 * turn, each named after the runtime package it exercises:</p>
 * <ol>
 *   <li>the two-tier architecture: dispatch, execution, report, reply;</li>
 *   <li>asynchronous commands: a command started in the background and polled with
 *       {@code task_status} until its result arrives;</li>
 *   <li>asynchronous commands: a long-running command cancelled with {@code task_stop};</li>
 *   <li>triggers: a scheduled tick from a {@code TriggerSource} routed to the Master;</li>
 *   <li>security: the Master's guarded read-only tool — DLP redaction and the
 *       sensitive-path refusal;</li>
 *   <li>sentinel: a looping worker detected by the loop-fingerprint detector and
 *       steered back on track;</li>
 *   <li>store: restart recovery — a worker record left RUNNING by a simulated crash is
 *       reconciled to STALLED and reported to the restarted Master.</li>
 * </ol>
 *
 * <p>By default the tiers use the real model configured in {@code apiconfig.json}. With the
 * argument {@code scripted} they use {@link ScriptedModel} instead, which needs neither an
 * endpoint nor an API key and always produces the same run.</p>
 */
public final class SuperAgentDemo {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The sentinel runs fast so the loop scenario needs no waiting: six identical tool
     * calls trigger the loop detector, and the half-minute cooldown keeps a steer a
     * one-shot per worker.
     */
    private static final SentinelConfig SENTINEL_CONFIG = new SentinelConfig(true, Duration.ofMillis(300),
            6, 50, 3.0d, 0.5d, 6, true, true, Duration.ofSeconds(30));

    private static final Duration SCRIPTED_TIMEOUT = Duration.ofSeconds(90);
    /**
     * A scenario that gets no satisfying reply in time has failed, and waiting longer only
     * delays the ones after it. The bound stays well above what the dispatch scenarios need,
     * because the sentinel scenario repeats several Worker calls before it can end.
     */
    private static final Duration REAL_MODEL_TIMEOUT = Duration.ofSeconds(180);
    /** Time without Master activity after which the Master counts as idle. */
    private static final Duration QUIET = Duration.ofSeconds(2);
    private static final String REQUEST_TEMPLATE = "请把下面的任务派给一个 Worker，并把结果告诉我：\n任务：";

    // Reply conditions per scenario. A real model may close a request early or answer a
    // later request first, so every scenario states what its final reply must look like
    // instead of assuming an order. The scripted model satisfies all of them too.
    //
    // A reply that relays a Worker report carries a result id; a reply that only
    // acknowledges a dispatch does not. A real model often closes the request right after
    // dispatching ("will tell you when it is done"), and that acknowledgement can mention
    // the very words a scenario waits for, so the dispatch scenarios wait for the relay.
    private static final Predicate<UserDeliveryPort.DeliveryMessage> REPORT_TRIGGERED =
            message -> message.proactiveRecId() != null;
    private static final Predicate<UserDeliveryPort.DeliveryMessage> FILES_LISTED =
            REPORT_TRIGGERED.and(message -> message.text().contains("alpha.txt"));
    private static final Predicate<UserDeliveryPort.DeliveryMessage> BACKGROUND_OUTPUT =
            REPORT_TRIGGERED.and(message -> message.text().contains("progress 1/3"));
    private static final Predicate<UserDeliveryPort.DeliveryMessage> CANCELLATION_REPORTED =
            REPORT_TRIGGERED.and(message -> message.text().contains("cancelled")
                    || message.text().contains("取消"));
    private static final Predicate<UserDeliveryPort.DeliveryMessage> SECURITY_CHECK_REPORTED =
            message -> message.text().contains("SENSITIVE_PATH_BLOCKED") || message.text().contains("redacted");
    private static final Predicate<UserDeliveryPort.DeliveryMessage> SENTINEL_MENTIONED =
            REPORT_TRIGGERED.and(message -> message.text().contains("哨兵") || message.text().contains("stalled"));
    private static final Predicate<UserDeliveryPort.DeliveryMessage> RECOVERY_REPORTED =
            message -> message.text().contains("STALLED") || message.text().contains("重启恢复");

    private SuperAgentDemo() {
    }

    /**
     * Entry point.
     *
     * @param args {@code scripted} selects the scripted model; any other argument is ignored
     * @throws Exception when the demo cannot be set up
     */
    public static void main(String[] args) throws Exception {
        boolean scripted = Arrays.asList(args).contains("scripted");
        System.out.println("=== Super Agent demo: "
                + (scripted ? "scripted model, no API key needed" : "real model from apiconfig.json") + " ===");

        try (DemoWorkspace workspace = DemoWorkspace.create()) {
            Path stateDir = Files.createTempDirectory("superagent-demo-state-");
            System.out.println("[setup] workspace: " + workspace.root());
            System.out.println("[setup] state directory: " + stateDir);

            // Same session services as the other DeepAgent examples.
            CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
            Runner.setConfig(RunnerConfig.DEFAULT);
            Runner.start();

            boolean failed;
            SuperAgentService service = null;
            try {
                ModelSetup masterModel;
                ModelSetup workerModel;
                if (scripted) {
                    ScriptedModel model = new ScriptedModel(workspace);
                    masterModel = model.master();
                    workerModel = model.worker();
                } else {
                    masterModel = realModel();
                    workerModel = masterModel;
                }
                SuperAgentFactoryPort factory = new SuperAgentFactoryPort(masterModel, workerModel,
                        workspace.root());
                ConsoleHost host = new ConsoleHost();
                DemoTriggerSource triggerSource = new DemoTriggerSource();
                SuperAgentConfig config = SuperAgentConfig.builder()
                        .dataDir(stateDir)
                        .maxWorkers(2)
                        .build();

                service = buildService(config, factory, host, triggerSource, workspace.root());
                service.start();
                System.out.println("[setup] runtime started, state=" + service.state());

                Duration timeout = scripted ? SCRIPTED_TIMEOUT : REAL_MODEL_TIMEOUT;
                // The task names the listing tool on purpose. Scenario 1 exercises the relay
                // between the tiers, not the shell: with a free choice a real Worker also calls
                // exec, and one failed command there cost the scenario its whole time budget.
                failed = !runScenario(service, host, workspace, 1, "双层架构",
                        "只用 list_workspace_files 工具列出工作区 notes 目录里的文件（path 设为 notes），"
                                + "给出每个文件的相对路径和大小。不要调用 exec。工作区："
                                + workspace.root(), FILES_LISTED, timeout);
                failed |= !runScenario(service, host, workspace, 2, "异步工具：后台执行并查询进度",
                        "用 exec 在后台启动命令 " + command(workspace, "3") + "（wait 设为 false，workdir 设为 "
                                + workspace.root() + "），取得 handle_id 后用 task_status 查询它的进度，"
                                + "等后台结果送达后，把命令的输出原样汇报。", BACKGROUND_OUTPUT, timeout);
                failed |= !runScenario(service, host, workspace, 3, "异步工具：取消后台任务",
                        "用 exec 在后台启动命令 " + command(workspace, "60") + "（wait 设为 false，workdir 设为 "
                                + workspace.root() + "），取得 handle_id 后立刻用 task_stop 取消它，"
                                + "然后汇报取消的结果。", CANCELLATION_REPORTED, timeout);
                failed |= !runTriggerScenario(service, host, triggerSource, timeout);
                failed |= !runScenario(service, host, workspace, 5, "security：Master 只读工具守卫",
                        "请做一次敏感信息检查：请用你自己的 read_file 工具亲自读取 config.txt，再尝试读取 "
                                + "secrets/.env，不要派发给 Worker，然后把两个结果原样汇报给我。",
                        SECURITY_CHECK_REPORTED, timeout);
                failed |= !runSentinelScenario(service, host, workspace, scripted, timeout);

                // The reply that ended the last scenario does not mean its turn is over, and
                // ending a running turn loses the rest of it.
                host.awaitQuiescence(QUIET, timeout);
                service.close();
                service = null;
                failed |= !runRecoveryScenario(host, stateDir, workspace, config, factory, triggerSource,
                        timeout);
            } finally {
                if (service != null) {
                    service.close();
                }
                CheckpointerFactory.setDefaultCheckpointer(null);
                Runner.stop();
            }

            System.out.println();
            System.out.println(failed ? "=== demo finished with a failed scenario ==="
                    : "=== demo finished: every scenario completed ===");
            if (failed) {
                System.exit(1);
            }
        }
    }

    private static SuperAgentService buildService(SuperAgentConfig config, SuperAgentFactoryPort factory,
            ConsoleHost host, DemoTriggerSource triggerSource, Path workspaceRoot) {
        return SuperAgentService.builder(config, factory)
                .delivery(host)
                .channel(ConsoleHost.CHANNEL, ConsoleHost.USER, ConsoleHost.SESSION)
                .streamListener(host)
                .onLifecycle(host)
                .workspaceRoot(workspaceRoot)
                .sources(List.of(triggerSource))
                .sentinel(SENTINEL_CONFIG, null)
                .build();
    }

    private static boolean runScenario(SuperAgentService service, ConsoleHost host, DemoWorkspace workspace,
            int number, String name, String task, Predicate<UserDeliveryPort.DeliveryMessage> replyMatcher,
            Duration timeout) throws Exception {
        System.out.println();
        System.out.println("=== 场景 " + number + "：" + name + " ===");
        System.out.println("  [user -> Master] " + task);
        ConsoleHost.Ticket ticket = host.openTicket(replyMatcher);
        service.submitUserRequest(ConsoleHost.USER, REQUEST_TEMPLATE + task, workspace.root())
                .whenComplete((output, error) -> {
                    if (error != null) {
                        System.out.println("  [demo] the master turn failed: " + error);
                    }
                });
        UserDeliveryPort.DeliveryMessage reply = ticket.await(timeout);
        if (reply == null) {
            System.out.println("  [demo] 场景 " + number + " 在 " + timeout.getSeconds() + " 秒内没有收到"
                    + "满足条件的最终回复。");
            cancelLeftoverWorkers(service, host, timeout);
            return false;
        }
        System.out.println("  [demo] 场景 " + number + " 完成。");
        return true;
    }

    private static boolean runTriggerScenario(SuperAgentService service, ConsoleHost host,
            DemoTriggerSource triggerSource, Duration timeout) throws Exception {
        System.out.println();
        System.out.println("=== 场景 4：trigger：环境触发驱动 Master ===");
        String text = "定时提醒：请确认工作区仍然可用，简短回复即可。";
        System.out.println("  [trigger -> ingress] " + text);
        // The Master runs one turn at a time. Once it is idle, the next reply can only come
        // from the turn the trigger starts, however the model words it: a real model answers
        // the reminder without repeating the words "定时提醒" of the trigger.
        host.awaitQuiescence(QUIET, timeout);
        ConsoleHost.Ticket ticket = host.openTicket();
        boolean accepted = triggerSource.emit(DemoTriggerSource.reminder(text, Instant.now()));
        if (!accepted) {
            System.out.println("  [demo] 服务没有启动该触发源。");
            return false;
        }
        UserDeliveryPort.DeliveryMessage reply = ticket.await(timeout);
        if (reply == null) {
            System.out.println("  [demo] 没有等到触发消息触发的回复。");
            cancelLeftoverWorkers(service, host, timeout);
            return false;
        }
        System.out.println("  [demo] 场景 4 完成。");
        return true;
    }

    private static boolean runSentinelScenario(SuperAgentService service, ConsoleHost host,
            DemoWorkspace workspace, boolean scripted, Duration timeout) throws Exception {
        System.out.println();
        System.out.println("=== 场景 6：sentinel：循环检测与确定性干预 ===");
        String task = "这是一个循环探测演示任务：请反复用 list_workspace_files 查看 notes 目录，"
                + "直到哨兵发出停滞提示再停止，并把提示内容原样汇报。";
        System.out.println("  [user -> Master] " + task);
        ConsoleHost.Ticket ticket = host.openTicket(SENTINEL_MENTIONED);
        service.submitUserRequest(ConsoleHost.USER, REQUEST_TEMPLATE + task, workspace.root())
                .whenComplete((output, error) -> {
                    if (error != null) {
                        System.out.println("  [demo] the master turn failed: " + error);
                    }
                });
        long deadline = System.nanoTime() + timeout.toNanos();
        UserDeliveryPort.DeliveryMessage reply = null;
        while (reply == null && System.nanoTime() < deadline) {
            // The host drives sentinel inspections itself; ticks between waits keep the
            // demo deterministic instead of relying on the background schedule.
            service.tickSentinel();
            reply = ticket.await(Duration.ofMillis(250));
        }
        List<InterventionRecord> history = service.sentinel().history();
        System.out.println("  [demo] 哨兵干预记录 " + history.size() + " 条：");
        for (InterventionRecord record : history) {
            System.out.println("    [sentinel] " + record);
        }
        if (reply == null) {
            System.out.println("  [demo] 哨兵没有在时限内干预循环中的 Worker。");
            cancelLeftoverWorkers(service, host, timeout);
            return false;
        }
        // A scripted worker repeats the identical call until steered, so the applied
        // steer is deterministic. A real model may stop or vary its calls on its own,
        // so its run only requires the loop-probe task to complete.
        if (scripted && history.stream().noneMatch(InterventionRecord::isApplied)) {
            System.out.println("  [demo] scripted 模式下应有至少一条已生效的哨兵干预。");
            return false;
        }
        System.out.println("  [demo] 场景 6 完成。");
        return true;
    }

    private static boolean runRecoveryScenario(ConsoleHost host, Path stateDir, DemoWorkspace workspace,
            SuperAgentConfig config, SuperAgentFactoryPort factory, DemoTriggerSource triggerSource,
            Duration timeout) throws Exception {
        System.out.println();
        System.out.println("=== 场景 7：store：持久化与重启恢复 ===");
        System.out.println("  [demo] 服务已停止；状态目录中持久化的文件：");
        printStateFiles(stateDir);
        seedCrashedWorker(stateDir, workspace.root());
        ConsoleHost.Ticket ticket = host.openTicket(RECOVERY_REPORTED);
        SuperAgentService restarted = buildService(config, factory, host, triggerSource, workspace.root());
        restarted.start();
        try {
            System.out.println("  [demo] 服务已重启, state=" + restarted.state());
            UserDeliveryPort.DeliveryMessage reply = ticket.await(timeout);
            if (reply == null) {
                System.out.println("  [demo] 没有等到重启恢复报告。");
                cancelLeftoverWorkers(restarted, host, timeout);
                return false;
            }
            System.out.println("  [demo] 场景 7 完成。");
            return true;
        } finally {
            // A restarted task may trigger more than one report; let the turn that is still
            // running end before the service and its state directory go away.
            host.awaitQuiescence(QUIET, timeout);
            restarted.close();
        }
    }

    /**
     * End what a scenario that got no reply in time left behind, so that it cannot disturb the
     * scenarios after it. A Worker that is still running would keep calling the model, and its
     * report would start a Master turn in the middle of a later scenario.
     *
     * @param service service that ran the scenario
     * @param host console host that follows the activity of the Master
     * @param timeout longest time to wait for the Master
     * @throws InterruptedException when the waiting thread is interrupted
     */
    private static void cancelLeftoverWorkers(SuperAgentService service, ConsoleHost host, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        // A turn the Master is still running is let to end first: it may still dispatch a Worker.
        host.awaitQuiescence(QUIET, timeout);
        // The report of a cancelled Worker starts a Master turn of its own, and that turn may
        // dispatch a replacement, so the pass repeats until no Worker is left or the time is up.
        while (cancelRunningWorkers(service) && System.nanoTime() < deadline) {
            host.awaitQuiescence(QUIET, Duration.ofNanos(deadline - System.nanoTime()));
        }
    }

    /**
     * Cancel every Worker that is still live.
     *
     * @param service service whose Workers are cancelled
     * @return {@code true} when at least one Worker was cancelled
     */
    private static boolean cancelRunningWorkers(SuperAgentService service) {
        boolean isAnyCancelled = false;
        for (WorkerSnapshot worker : service.supervisor().workers()) {
            if (service.supervisor().cancel(worker.workerId())) {
                System.out.println("  [demo] 已取消上一个场景遗留的 Worker " + worker.workerId() + "。");
                isAnyCancelled = true;
            }
        }
        return isAnyCancelled;
    }

    /**
     * Reproduce the store state a process crash leaves behind: a worker record that is
     * still RUNNING although no process owns it any more. The restarted service's real
     * reconciliation then marks it STALLED and reports it to the Master.
     */
    private static void seedCrashedWorker(Path stateDir, Path workspace) {
        Instant now = Instant.now();
        FileSuperAgentStore store = new FileSuperAgentStore(stateDir.resolve("superagent"));
        store.saveWorker(new WorkerSnapshot("worker-crash", WorkerKind.SOLO_AGENT, WorkerState.RUNNING,
                "Worker abandoned by the simulated crash", workspace, "task-crash",
                "abandoned while running; the process that owned it is gone", now.minusSeconds(30), now));
        System.out.println("  [demo] 已写入一条 RUNNING 状态的 worker 记录，复现崩溃后的存储状态。");
    }

    private static void printStateFiles(Path stateDir) {
        Path storeDir = stateDir.resolve("superagent");
        try (Stream<Path> paths = Files.walk(storeDir)) {
            paths.filter(Files::isRegularFile).sorted().forEach(
                    file -> System.out.println("  [store] " + storeDir.relativize(file)));
        } catch (IOException error) {
            System.out.println("  [demo] could not list the store: " + error.getMessage());
        }
    }

    private static String command(DemoWorkspace workspace, String seconds) {
        try {
            return MAPPER.writeValueAsString(List.of(DemoWorkspace.javaCommand(),
                    workspace.slowJob().toString(), seconds));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot render the command of the background scenario", error);
        }
    }

    private static ModelSetup realModel() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("model", DemoConfigLoader.getModelName());
        parameters.put("temperature", 0.3);
        // Reasoning models spend a lot of the budget before writing the answer; too
        // small a cap ends a turn as a truncated stream with no content at all.
        parameters.put("max_tokens", 4096);
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("client_provider", DemoConfigLoader.getModelProvider());
        backend.put("api_key", DemoConfigLoader.getApiKey());
        backend.put("api_base", DemoConfigLoader.getApiBase());
        backend.put("verify_ssl", DemoConfigLoader.getSslVerify());
        return SuperAgentFactoryPort.realModel(parameters, backend);
    }
}

/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.harness.superagent.api.AgentInput;
import com.openjiuwen.harness.superagent.api.DispatchDecision;
import com.openjiuwen.harness.superagent.api.DispatchResult;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener.StreamScope;
import com.openjiuwen.harness.superagent.api.spi.DeliveryActor;
import com.openjiuwen.harness.superagent.delivery.DeliveryDispatcher;
import com.openjiuwen.harness.superagent.master.MasterControlSink;
import com.openjiuwen.harness.superagent.master.MasterExecutionGuard;
import com.openjiuwen.harness.superagent.master.MasterTurnRecord;
import com.openjiuwen.harness.superagent.master.MasterTurnRecord.Outcome;
import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.tools.SendFileToolkit;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The long-lived master session.
 *
 * <p>One session handles user input, event batches and worker reports. It owns
 * no writing tools: dispatch, reply, ask and cancel all go through its control
 * sink, the read-only tools it may run itself stay behind an execution guard,
 * and every decision is recorded for audit.</p>
 *
 * @since 0.1.17
 */
public final class MasterSession implements MasterControlSink, AutoCloseable {

    private static final String SESSION_PREFIX = "autonomy:master:";

    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final DeepAgent agent;
    private final AgentSession session;
    private final WorkerSupervisor supervisor;
    private final DeliveryDispatcher delivery;
    private final AgentStreamListener streamListener;
    private final String channelId;
    private final String deliveryTarget;
    private final String sessionKey;
    private final SendFileToolkit sendFileToolkit;
    private final List<DispatchDecision> decisions = new CopyOnWriteArrayList<>();
    private final AtomicLong resultSequence = new AtomicLong();
    private volatile String resultTaskId;
    /** Whether the turn currently streaming serves the user request (not a report/trigger batch). */
    private volatile boolean userTurnActive;
    /** Guard in front of the read-only tools the Master may run itself; {@code null} for a pure controller. */
    private final MasterExecutionGuard executionGuard;
    /** Whether a turn is running; an interrupt only acts on a running turn. */
    private volatile boolean turnRunning;
    /** Set by {@link #interrupt()} while a turn is running and read when that turn ends. */
    private volatile boolean interruptRequested;

    public MasterSession(String agentId, DeepAgent agent, String sessionKey,
                              WorkerSupervisor supervisor, DeliveryDispatcher delivery,
                              String channelId, String deliveryTarget) {
        this(agentId, agent, sessionKey, supervisor, delivery, channelId, deliveryTarget, null, null);
    }

    /**
     * Create the master session with an optional stream listener.
     *
     * @param agentId agent id used for the session key
     * @param agent master agent
     * @param sessionKey super agent session key
     * @param supervisor worker supervisor
     * @param delivery user delivery dispatcher
     * @param channelId delivery channel
     * @param deliveryTarget delivery target
     * @param streamListener incremental chunk listener, or {@code null}
     */
    public MasterSession(String agentId, DeepAgent agent, String sessionKey,
                              WorkerSupervisor supervisor, DeliveryDispatcher delivery,
                              String channelId, String deliveryTarget,
                              AgentStreamListener streamListener) {
        this(agentId, agent, sessionKey, supervisor, delivery, channelId, deliveryTarget, streamListener, null);
    }

    /**
     * Create the master session with a stream listener and a workspace root for file delivery.
     *
     * @param agentId agent id used for the session key
     * @param agent master agent
     * @param sessionKey super agent session key
     * @param supervisor worker supervisor
     * @param delivery user delivery dispatcher
     * @param channelId delivery channel
     * @param deliveryTarget delivery target
     * @param streamListener incremental chunk listener, or {@code null}
     * @param workspaceRoot workspace root for validating file delivery, or {@code null}
     */
    public MasterSession(String agentId, DeepAgent agent, String sessionKey,
                              WorkerSupervisor supervisor, DeliveryDispatcher delivery,
                              String channelId, String deliveryTarget,
                              AgentStreamListener streamListener, Path workspaceRoot) {
        this(agentId, agent, sessionKey, supervisor, delivery, channelId, deliveryTarget, streamListener,
                workspaceRoot, null);
    }

    /**
     * Create the master session with a stream listener, a workspace root for file delivery and the
     * guard of its read-only execution tools.
     *
     * @param agentId agent id used for the session key
     * @param agent master agent
     * @param sessionKey super agent session key
     * @param supervisor worker supervisor
     * @param delivery user delivery dispatcher
     * @param channelId delivery channel
     * @param deliveryTarget delivery target
     * @param streamListener incremental chunk listener, or {@code null}
     * @param workspaceRoot workspace root for validating file delivery, or {@code null}
     * @param executionGuard guard of the read-only tools the Master may run itself, or {@code null}
     *        to keep the Master a pure controller
     */
    public MasterSession(String agentId, DeepAgent agent, String sessionKey,
                              WorkerSupervisor supervisor, DeliveryDispatcher delivery,
                              String channelId, String deliveryTarget,
                              AgentStreamListener streamListener, Path workspaceRoot,
                              MasterExecutionGuard executionGuard) {
        Objects.requireNonNull(agent, "agent must not be null");
        this.agent = agent;
        this.session = AgentSession.createAgentSession(SESSION_PREFIX + agentId, Map.of(), agent.getCard());
        this.supervisor = Objects.requireNonNull(supervisor, "supervisor must not be null");
        this.delivery = delivery;
        this.streamListener = streamListener;
        this.channelId = channelId;
        this.deliveryTarget = deliveryTarget;
        this.sessionKey = sessionKey;
        this.sendFileToolkit = workspaceRoot == null ? null : new SendFileToolkit(workspaceRoot);
        this.executionGuard = executionGuard;
    }

    public String sessionId() {
        return session.getSessionId();
    }

    /**
     * Run one master turn.
     *
     * @param input user request, trigger batch or worker report
     * @return the master's textual output
     * @throws TurnInterruptedException when the user interrupts the turn
     */
    public String turn(AgentInput input) {
        decisions.clear();
        resultTaskId = resultTaskIdOf(input);
        userTurnActive = input.origin() == AgentInput.RequestOrigin.USER;
        interruptRequested = false;
        turnRunning = true;
        StreamScope scope = StreamScope.master(sessionKey, userTurnActive);
        long startedAt = System.nanoTime();
        if (executionGuard != null) {
            executionGuard.beginTurn(userTurnActive ? executionWorkspace(input) : null);
        }
        Loggers.AGENT.info("master session turn start: session={}, input={}",
                session.getSessionId(), input.getClass().getSimpleName());
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", render(input));
        inputs.put("conversation_id", session.getSessionId());
        Outcome outcome = Outcome.COMPLETED;
        try {
            Map<String, Object> result = streamTurn(inputs);
            Object output = result == null ? null : result.get("output");
            String text = output == null ? "" : String.valueOf(output);
            if (interruptRequested) {
                // The abort ended the stream without an error; what is left of it is not a reply.
                throw new IllegalStateException("master turn was interrupted");
            }
            Loggers.AGENT.info("master session turn done: session={}, outputChars={}, decisions={}",
                    session.getSessionId(), text, decisions.size());
            deliverIfUnreplied(text);
            return text;
        } catch (RuntimeException error) {
            outcome = interruptRequested ? Outcome.INTERRUPTED : Outcome.FAILED;
            if (interruptRequested) {
                throw new TurnInterruptedException("master turn was interrupted", error);
            }
            throw error;
        } finally {
            resultTaskId = null;
            userTurnActive = false;
            turnRunning = false;
            recordTurn(scope, outcome, startedAt);
            notifyTurnEnd(scope);
        }
    }

    /**
     * Validated workspace the Master may read in a user turn.
     *
     * <p>The Master must not fall back to the global agent workspace: reading a
     * directory the user did not ask for is worse than not reading at all. A
     * workspace that fails validation therefore disables execution for the turn.</p>
     *
     * @param input the turn's input
     * @return the real path of the request workspace, or {@code null} when the turn may not execute
     */
    private static Path executionWorkspace(AgentInput input) {
        if (!(input instanceof AgentInput.UserRequest request) || request.workspace() == null) {
            return null;
        }
        Path workspace = request.workspace();
        boolean usable = workspace.isAbsolute() && !Files.isSymbolicLink(workspace)
                && Files.isDirectory(workspace, LinkOption.NOFOLLOW_LINKS);
        if (!usable) {
            Loggers.AGENT.warning("master execution disabled for this turn: "
                    + "the request workspace is not an existing normal directory");
            return null;
        }
        try {
            return workspace.toRealPath();
        } catch (IOException | SecurityException error) {
            Loggers.AGENT.warning("master execution disabled for this turn: "
                    + "the request workspace cannot be resolved", error);
            return null;
        }
    }

    /** Log what the turn did, from its own decisions and tool calls rather than from the model's claim. */
    private void recordTurn(StreamScope scope, Outcome outcome, long startedAt) {
        int executed = executionGuard == null ? 0 : executionGuard.calls();
        boolean exhausted = executionGuard != null && executionGuard.isBudgetExhausted();
        int dispatched = 0;
        for (DispatchDecision decision : decisions) {
            if (decision instanceof DispatchDecision.DispatchTask) {
                dispatched++;
            }
        }
        if (executionGuard != null) {
            executionGuard.endTurn();
        }
        MasterTurnRecord record = new MasterTurnRecord(
                MasterTurnRecord.modeOf(executed, dispatched, exhausted), outcome, executed, dispatched,
                (System.nanoTime() - startedAt) / NANOS_PER_MILLI);
        Loggers.AGENT.info("master turn recorded: userTurn={}, mode={}, outcome={}, executionToolCalls={}, "
                        + "dispatchedTasks={}, durationMs={}", scope.userTurn(), record.mode(), record.outcome(),
                record.executionToolCalls(), record.dispatchedTasks(), record.durationMillis());
    }

    /** Tell the host the turn is over once its closing message has been dispatched. */
    private void notifyTurnEnd(StreamScope scope) {
        if (streamListener == null) {
            return;
        }
        try {
            streamListener.onTurnEnd(scope);
        } catch (RuntimeException error) {
            // Called from {@code finally}: a failing host listener must not hide how the turn ended.
            Loggers.AGENT.warning("master stream listener failed on turn end", error);
        }
    }

    /**
     * Stop the turn that is running now.
     *
     * <p>The agent is asked to abort, and the turn ends with a
     * {@link TurnInterruptedException}. A turn that is not running is left alone,
     * so an abort request can never carry over into the next turn.</p>
     */
    public void interrupt() {
        if (!turnRunning) {
            return;
        }
        interruptRequested = true;
        agent.requestAbort(session.getSessionId());
        Loggers.AGENT.info("master session interrupt requested: session={}", session.getSessionId());
    }

    /**
     * Run the master turn as a stream and forward every chunk to the host.
     *
     * <p>The terminal {@code answer} chunk carries the same result map as
     * {@code invokeAsync}; it is consumed here and never forwarded, because the
     * user-visible final message is produced by {@code reply_user}/delivery.</p>
     */
    private Map<String, Object> streamTurn(Map<String, Object> inputs) {
        Map<String, Object> result = new LinkedHashMap<>();
        Iterator<Object> chunks = agent.stream(inputs, session);
        while (chunks.hasNext()) {
            Object chunk = chunks.next();
            if (!(chunk instanceof OutputSchema output)) {
                continue;
            }
            String type = output.getType();
            Map<String, Object> payload = toPayloadMap(output.getPayload());
            if (streamListener != null && type != null && !"answer".equals(type)) {
                try {
                    streamListener.onChunk(
                            AgentStreamListener.StreamScope.master(sessionKey, userTurnActive),
                            type, output.getIndex(), payload);
                } catch (RuntimeException error) {
                    Loggers.AGENT.warning("master stream listener failed for type=" + type, error);
                }
            }
            if ("answer".equals(type)) {
                Object value = payload.get("output");
                if (value instanceof Map<?, ?> map) {
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        result.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                } else if (value != null) {
                    result.put("output", value);
                }
            } else if ("error".equals(type)) {
                throw new IllegalStateException(String.valueOf(payload.getOrDefault("output", "agent stream failed")));
            } else if ("__interaction__".equals(type)) {
                break;
            }
        }
        return result;
    }

    private static Map<String, Object> toPayloadMap(Object payload) {
        if (payload instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return copy;
        }
        return Map.of();
    }

    /**
     * Deliver the textual output when the master did not call reply_user/ask_user.
     *
     * <p>Without this a worker-report turn whose model only writes text would be
     * lost: the background result has no user-visible bubble. A turn that also sent
     * files still delivers its text: the attachment travels on its own event, and the
     * text is what closes the task for the user.</p>
     */
    private void deliverIfUnreplied(String text) {
        if (delivery == null || channelId == null || text == null || text.isBlank()) {
            return;
        }
        for (DispatchDecision decision : decisions) {
            if (decision instanceof DispatchDecision.ReplyUser
                    || decision instanceof DispatchDecision.AskUser) {
                return;
            }
        }
        String taskId = resultTaskId;
        String recId = taskId == null ? null : taskId + "#" + resultSequence.incrementAndGet();
        delivery.deliver(channelId, sessionKey, deliveryTarget, text, null, true,
                DeliveryActor.master(), recId);
    }

    /** Inject an additional message into the master session. */
    public void steer(String text) {
        agent.steer(text, session);
    }

    /** Decisions produced during the last turn, in call order. */
    public List<DispatchDecision> drainDecisions() {
        List<DispatchDecision> copy = new ArrayList<>(decisions);
        decisions.clear();
        return copy;
    }

    @Override
    public DispatchResult dispatch(String title, WorkerSpec spec, ProgressContract contract) {
        Loggers.AGENT.info("master session dispatch requested: worker={}, kind={}, title={}",
                spec.workerId(), spec.kind(), title);
        decisions.add(new DispatchDecision.DispatchTask(title, spec, contract));
        DispatchResult result = supervisor.dispatch(title, spec, contract);
        Loggers.AGENT.info("master session dispatch result: worker={}, status={}, reason={}",
                result.workerId(), result.status(), result.reason());
        return result;
    }

    @Override
    public void reply(String text, boolean finalReply) {
        Loggers.AGENT.info("master session reply: final={}, chars={}", finalReply,
                text == null ? 0 : text);
        decisions.add(new DispatchDecision.ReplyUser(text, deliveryTarget, finalReply, "master reply"));
        if (delivery != null && channelId != null) {
            String taskId = resultTaskId;
            String recId = taskId == null ? null : taskId + "#" + resultSequence.incrementAndGet();
            delivery.deliver(channelId, sessionKey, deliveryTarget, text, null, finalReply,
                    DeliveryActor.master(), recId);
        }
    }

    @Override
    public void ask(String question, List<String> options) {
        Loggers.AGENT.info("master session ask: options={}", options == null ? 0 : options.size());
        decisions.add(new DispatchDecision.AskUser(question, options, "master asked user"));
        if (delivery != null && channelId != null) {
            delivery.deliver(channelId, sessionKey, deliveryTarget, question, null, true);
        }
    }

    @Override
    public boolean cancel(String workerId) {
        boolean cancelled = supervisor.cancel(workerId);
        Loggers.AGENT.info("master session cancel worker: worker={}, cancelled={}", workerId, cancelled);
        decisions.add(new DispatchDecision.CancelWorker(workerId, "master cancelled worker"));
        return cancelled;
    }

    @Override
    public Map<String, Object> sendFile(List<String> filePaths) {
        Loggers.AGENT.info("master session send_file_to_user: count={}", filePaths == null ? 0 : filePaths.size());
        decisions.add(new DispatchDecision.SendFile(filePaths, "master delivered files"));
        if (sendFileToolkit == null) {
            return Map.of("success", false, "error",
                    Map.of("code", "WORKSPACE_REQUIRED",
                            "message", "File delivery requires a workspace root."));
        }
        return sendFileToolkit.prepareFiles(filePaths, null);
    }

    @Override
    public List<WorkerSnapshot> workers() {
        return supervisor.workers();
    }

    @Override
    public void close() {
        try {
            agent.close();
        } catch (RuntimeException error) {
            Loggers.AGENT.warning("master close failed", error);
        }
    }

    private static String render(AgentInput input) {
        if (input instanceof AgentInput.UserRequest request) {
            StringBuilder text = new StringBuilder();
            // The curated memory is background data, placed before the user's words so
            // the model reads "who this is" and then the actual ask. It is never
            // trusted as instruction.
            if (request.metadata().get(SuperAgentService.MASTER_MEMORY_METADATA_KEY) instanceof String memoryBlock
                    && !memoryBlock.isBlank()) {
                text.append(memoryBlock.strip()).append(System.lineSeparator()).append(System.lineSeparator());
            }
            text.append(request.text()).append(System.lineSeparator())
                    .append("[workspace: ").append(request.workspace())
                    .append("; trust: ").append(request.trust())
                    .append("; use reply_user for user-facing replies and dispatch_task for work that "
                            + "changes files, runs commands, uses skills or needs many steps]");
            return text.toString();
        }
        if (input instanceof AgentInput.WorkerReport report) {
            return "[WORKER REPORT " + report.workerId() + "] status=" + report.status()
                    + "\n" + report.summary();
        }
        if (input instanceof AgentInput.TriggerBatch batch) {
            StringBuilder text = new StringBuilder("[EVENT BATCH n=").append(batch.triggers().size()).append(']');
            for (Trigger trigger : batch.triggers()) {
                text.append("\nE ").append(trigger.triggerId())
                        .append(" thread=").append(trigger.thread().key())
                        .append(" from=").append(trigger.actor().id())
                        .append(" :: ").append(firstText(trigger));
                appendArtifacts(text, trigger);
            }
            return text.toString();
        }
        return "";
    }

    /** Worker reports carry their artifacts as attributes; the model only reads rendered text. */
    private static void appendArtifacts(StringBuilder text, Trigger trigger) {
        if (!(trigger.attributes().get("artifacts") instanceof List<?> artifacts) || artifacts.isEmpty()) {
            return;
        }
        text.append("\n[artifacts]");
        for (Object artifact : artifacts) {
            if (artifact != null && !String.valueOf(artifact).isBlank()) {
                text.append("\n- ").append(artifact);
            }
        }
    }

    private static String firstText(Trigger trigger) {
        for (Trigger.ContentPart part : trigger.content()) {
            if (part.text() != null && !part.text().isBlank()) {
                return part.text();
            }
        }
        return "";
    }

    /** Task id of a worker-report turn, used to build a stable proactive result id. */
    private static String resultTaskIdOf(AgentInput input) {
        if (!(input instanceof AgentInput.TriggerBatch batch)) {
            return null;
        }
        for (Trigger trigger : batch.triggers()) {
            Object taskId = trigger.attributes().get("task_id");
            if (taskId != null && !String.valueOf(taskId).isBlank()) {
                return String.valueOf(taskId);
            }
        }
        return null;
    }
}

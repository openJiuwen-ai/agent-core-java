/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.openjiuwen.harness.superagent.api.SuperAgentEvent;
import com.openjiuwen.harness.superagent.api.spi.AgentStreamListener;
import com.openjiuwen.harness.superagent.api.spi.UserDeliveryPort;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The demo host: everything the Super Agent runtime sends to its host is printed here.
 *
 * <p>The host is where a real application connects its own transport. It plays the three
 * roles the runtime offers:</p>
 * <ul>
 *   <li>{@link UserDeliveryPort}: user-facing replies from the Master;</li>
 *   <li>{@link AgentStreamListener}: the live stream of both tiers, used here to show each
 *       tool call as it happens;</li>
 *   <li>lifecycle listener: worker state changes and finished background commands.</li>
 * </ul>
 */
final class ConsoleHost implements UserDeliveryPort, AgentStreamListener, Consumer<SuperAgentEvent> {

    /** Channel id the demo delivers on. */
    static final String CHANNEL = "console";
    /** User id the demo submits requests for. */
    static final String USER = "demo-user";
    /** Session id the demo delivers to. */
    static final String SESSION = "superagent-demo";

    private static final int MAX_PAYLOAD_CHARS = 180;

    private final List<Ticket> tickets = new CopyOnWriteArrayList<>();
    /** Whether a Master turn has started and has not reported its end yet. */
    private volatile boolean isMasterTurnOpen;
    private volatile long lastMasterActivityNanos = System.nanoTime();

    /**
     * Start waiting for any final reply of the Master.
     *
     * @return the ticket to await
     */
    Ticket openTicket() {
        return openTicket(message -> true);
    }

    /**
     * Start waiting for a final reply that satisfies the given condition. A real
     * model may close a request early or answer a later request first, so every
     * scenario states what its reply must look like instead of assuming order.
     *
     * @param accept condition the final reply must satisfy
     * @return the ticket to await
     */
    Ticket openTicket(Predicate<DeliveryMessage> accept) {
        Ticket opened = new Ticket(accept);
        tickets.add(opened);
        return opened;
    }

    @Override
    public void deliver(DeliveryMessage message) {
        if (message.workerId() != null) {
            System.out.println("  [Worker " + message.workerId() + " -> user] " + message.text());
            return;
        }
        String kind = message.isFinalReply() ? "final" : "progress";
        System.out.println("  [Master -> user, " + kind + "] " + message.text());
        if (message.isFinalReply()) {
            lastMasterActivityNanos = System.nanoTime();
            for (Ticket ticket : tickets) {
                ticket.offer(message);
            }
        }
    }

    /**
     * Wait until the Master has ended the turn that produced the last final reply, and
     * nothing more arrives from it for the given quiet period.
     *
     * <p>A turn goes on after it has delivered its final reply: the model is asked once more
     * for the answer that closes the turn. The time since the last reply alone therefore does
     * not tell whether the Master is still busy; the end of the turn does.</p>
     *
     * @param quiet period without Master activity that counts as quiet
     * @param max longest time to wait
     * @throws InterruptedException when the waiting thread is interrupted
     */
    void awaitQuiescence(Duration quiet, Duration max) throws InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        while (!isQuiet(quiet) && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
        }
    }

    private boolean isQuiet(Duration quiet) {
        return !isMasterTurnOpen && System.nanoTime() - lastMasterActivityNanos >= quiet.toNanos();
    }

    @Override
    public void onChunk(StreamScope scope, String type, int index, Map<String, Object> payload) {
        if (AgentStreamListener.KIND_MASTER.equals(scope.kind())) {
            // The first chunk is the earliest sign that the Master is busy with a turn.
            isMasterTurnOpen = true;
            lastMasterActivityNanos = System.nanoTime();
        }
        // Only the tool traffic is printed: answers reach the user through the delivery port,
        // and the other chunk types repeat what the tool chunks already show.
        if (!"tool_call".equals(type) && !"tool_output".equals(type)) {
            return;
        }
        String tier = AgentStreamListener.KIND_WORKER.equals(scope.kind()) ? "Worker " + scope.workerId() : "Master";
        String toolName = String.valueOf(payload.get("tool_name"));
        if ("tool_call".equals(type)) {
            System.out.println("    [" + tier + "] calls " + toolName + " " + compact(payload.get("arguments")));
        } else {
            System.out.println("    [" + tier + "] " + toolName + " returned " + compact(payload.get("result")));
        }
    }

    @Override
    public void onTurnEnd(StreamScope scope) {
        if (AgentStreamListener.KIND_MASTER.equals(scope.kind())) {
            isMasterTurnOpen = false;
            lastMasterActivityNanos = System.nanoTime();
        }
    }

    @Override
    public void accept(SuperAgentEvent event) {
        if (event instanceof SuperAgentEvent.WorkerStateChanged change) {
            System.out.println("  [event] worker " + change.workerId() + " is " + change.state());
        } else if (event instanceof SuperAgentEvent.BackgroundResult result) {
            System.out.println("  [event] background command " + result.handleId() + " of worker "
                    + result.workerId() + " ended with " + result.status());
        } else if (event instanceof SuperAgentEvent.Failed failed) {
            System.out.println("  [event] runtime failed: " + failed.message());
        }
    }

    private static String compact(Object value) {
        String text = value == null ? "" : String.valueOf(value);
        return text.length() <= MAX_PAYLOAD_CHARS ? text : text.substring(0, MAX_PAYLOAD_CHARS) + "...";
    }

    /** Completes when a final reply that satisfies the ticket's condition arrives. */
    static final class Ticket {

        private final Predicate<DeliveryMessage> accept;
        private final CompletableFuture<DeliveryMessage> reply = new CompletableFuture<>();

        private Ticket(Predicate<DeliveryMessage> accept) {
            this.accept = accept;
        }

        void offer(DeliveryMessage message) {
            if (!reply.isDone() && message.isFinalReply() && accept.test(message)) {
                reply.complete(message);
            }
        }

        /**
         * Whether the reply has arrived.
         *
         * @return {@code true} when the ticket is completed
         */
        boolean isDone() {
            return reply.isDone();
        }

        /**
         * Wait for the report-triggered reply.
         *
         * @param timeout how long to wait
         * @return the reply, or {@code null} when none arrived in time
         * @throws InterruptedException when the waiting thread is interrupted
         */
        DeliveryMessage await(Duration timeout) throws InterruptedException {
            try {
                return reply.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeoutError) {
                return null;
            } catch (ExecutionException error) {
                throw new IllegalStateException("waiting for the master reply failed", error.getCause());
            }
        }
    }
}

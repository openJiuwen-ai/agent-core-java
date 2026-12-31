/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.drain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates graceful withdrawal of plugins by tracking in-flight invocations.
 *
 * <p>The JVM gives no equivalent of Python's reference counting: closing a class loader while a handler
 * is executing produces {@code NoClassDefFoundError} instead of a clean collection. Draining first and
 * closing after is therefore mandatory rather than an optimization.</p>
 *
 * <p>Usage around a plugin invocation is a try/finally pair of {@link #beginCall} and
 * {@link #endCall}. A plugin being withdrawn calls {@link #drain}, which blocks until the counter
 * reaches zero or the deadline passes.</p>
 *
 * @since 2026-12-17
 */
public final class DrainCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger(DrainCoordinator.class);

    private final Map<String, DrainGate> gates = new ConcurrentHashMap<>();

    /**
     * Registers the start of a plugin invocation.
     *
     * @param pluginId the plugin being invoked
     * @throws IllegalStateException when the plugin is already being withdrawn
     */
    public void beginCall(String pluginId) {
        Objects.requireNonNull(pluginId, "pluginId");
        DrainGate gate = gates.computeIfAbsent(pluginId, DrainGate::new);
        if (!gate.enter()) {
            throw new IllegalStateException("plugin " + pluginId + " is being withdrawn");
        }
    }

    /**
     * Registers the end of a plugin invocation. Safe to call without a matching
     * {@link #beginCall} when the gate was already removed.
     *
     * @param pluginId the plugin that was invoked
     */
    public void endCall(String pluginId) {
        if (pluginId == null) {
            return;
        }
        DrainGate gate = gates.get(pluginId);
        if (gate != null) {
            gate.exit();
        }
    }

    /**
     * Waits for a plugin's in-flight calls to finish.
     *
     * <p>The gate is closed first so no new call can slip in while waiting. On success the gate is
     * kept in its closed state so a call arriving between "drained" and the caller finishing its
     * teardown is still refused; the caller releases it with {@link #forget(String)} once teardown
     * is complete. On timeout the gate is likewise kept so a later retry can observe the stragglers.</p>
     *
     * @param pluginId the plugin to drain
     * @param timeout  maximum time to wait
     * @return the drain outcome
     */
    public DrainResult drain(String pluginId, Duration timeout) {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(timeout, "timeout");
        return awaitAndReport(pluginId, timeout, true);
    }

    /**
     * Waits for a plugin's in-flight calls to reach zero without closing the gate.
     *
     * <p>Used when retiring one generation during a hot update: the plugin stays in service, so
     * closing the gate would reject calls to the newly published generation. The gate is neither
     * closed nor removed.</p>
     *
     * @param pluginId the plugin to wait on
     * @param timeout  maximum time to wait
     * @return the drain outcome, {@code drained=true} when the count reached zero
     */
    public DrainResult awaitQuiescent(String pluginId, Duration timeout) {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(timeout, "timeout");
        return awaitAndReport(pluginId, timeout, false);
    }

    /**
     * Shared body for {@link #drain} and {@link #awaitQuiescent}.
     *
     * @param pluginId   the plugin to wait on
     * @param timeout    maximum time to wait
     * @param isCloseGate {@code true} to close the gate before waiting (drain), {@code false} to leave
     *                    it open (awaitQuiescent)
     * @return the drain outcome
     */
    private DrainResult awaitAndReport(String pluginId, Duration timeout, boolean isCloseGate) {
        DrainGate gate = gates.get(pluginId);
        if (gate == null) {
            return DrainResult.alreadyDrained(pluginId);
        }

        if (isCloseGate) {
            gate.close();
        }
        long startedAt = System.nanoTime();
        try {
            int remaining = gate.awaitIdle(timeout);
            Duration waited = Duration.ofNanos(System.nanoTime() - startedAt);
            if (remaining == 0) {
                return DrainResult.success(pluginId, 0, waited);
            }
            if (isCloseGate) {
                LOG.warn("drain of {} timed out with {} call(s) still running", pluginId, remaining);
            }
            return DrainResult.timeout(pluginId, remaining, waited);
        } catch (InterruptedException interrupted) {
            // do not self-interrupt (G.CON.10); the caller observes the timeout outcome
            Duration waited = Duration.ofNanos(System.nanoTime() - startedAt);
            return DrainResult.timeout(pluginId, gate.inflightCount(), waited);
        }
    }

    /**
     * Re-admits new calls for a plugin whose gate was left closed.
     *
     * <p>Does nothing when the plugin is untracked, since a fresh gate starts open.</p>
     *
     * @param pluginId the plugin to re-admit
     */
    public void reopen(String pluginId) {
        DrainGate gate = pluginId == null ? null : gates.get(pluginId);
        if (gate != null) {
            gate.reopen();
        }
    }

    /**
     * Current in-flight count for a plugin.
     *
     * @param pluginId the plugin to inspect
     * @return the number of running calls, {@code 0} when untracked
     */
    public int getInflightCount(String pluginId) {
        DrainGate gate = pluginId == null ? null : gates.get(pluginId);
        return gate == null ? 0 : gate.inflightCount();
    }

    /**
     * Whether a plugin is currently refusing new calls.
     *
     * @param pluginId the plugin to inspect
     * @return {@code true} when the plugin is being withdrawn
     */
    public boolean isDraining(String pluginId) {
        DrainGate gate = pluginId == null ? null : gates.get(pluginId);
        return gate != null && gate.isClosed();
    }

    /**
     * Forgets a plugin's gate without waiting. Only safe when the caller knows no calls are running.
     *
     * @param pluginId the plugin to forget
     */
    public void forget(String pluginId) {
        if (pluginId != null) {
            gates.remove(pluginId);
        }
    }

    /**
     * Plugins currently tracked by this coordinator.
     *
     * @return a snapshot of the tracked plugin ids
     */
    public Set<String> trackedPlugins() {
        return Set.copyOf(gates.keySet());
    }
}

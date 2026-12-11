/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import com.openjiuwen.harness.superagent.trigger.Trigger;
import com.openjiuwen.harness.superagent.trigger.TrustLevel;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Input accepted by the master.
 *
 * @since 0.1.17
 */
public sealed interface AgentInput {
    /**
     * Origin of the input, used to decide reply rules.
     *
     * @return origin of the input
     */
    RequestOrigin origin();

    /**
     * Normalized user request.
     *
     * @param requestId stable request identifier
     * @param tenantId tenant identifier, or {@code null} for the default tenant
     * @param userId user identifier
     * @param channelId channel the request arrived on
     * @param text request text
     * @param parts typed parts (text, image reference, ...)
     * @param workspace absolute workspace root
     * @param trust trust level derived from the channel and identity, not from the event system
     * @param metadata transport metadata carried without interpretation
     */
    record UserRequest(String requestId, String tenantId, String userId, String channelId,
                        String text, List<Trigger.ContentPart> parts, Path workspace,
                        TrustLevel trust, Map<String, Object> metadata) implements AgentInput {

        public UserRequest {
            parts = parts == null ? List.of() : List.copyOf(parts);
            trust = trust == null ? TrustLevel.TRUSTED_OWNER : trust;
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        /**
         * Create a text-only request from a trusted channel.
         *
         * @param requestId stable request identifier
         * @param userId user identifier
         * @param channelId channel the request arrived on
         * @param text request text
         * @param workspace absolute workspace root
         */
        public UserRequest(String requestId, String userId, String channelId, String text, Path workspace) {
            this(requestId, null, userId, channelId, text,
                    List.of(Trigger.ContentPart.text(text)), workspace, TrustLevel.TRUSTED_OWNER, Map.of());
        }

        @Override
        public RequestOrigin origin() {
            return RequestOrigin.USER;
        }
    }

    /** A batch of environment triggers merged into one master turn. */
    record TriggerBatch(List<Trigger> triggers, Instant mergedAt) implements AgentInput {
        public TriggerBatch {
            triggers = triggers == null ? List.of() : List.copyOf(triggers);
        }

        @Override
        public RequestOrigin origin() {
            return RequestOrigin.EVENT;
        }
    }

    /** A worker report delivered back to the master. */
    record WorkerReport(String workerId, String status, String summary, List<String> artifacts,
                        Instant reportedAt) implements AgentInput {
        public WorkerReport {
            artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
        }

        @Override
        public RequestOrigin origin() {
            return RequestOrigin.WORKER;
        }
    }

    /** Where an input came from. */
    enum RequestOrigin {
        USER,
        EVENT,
        WORKER
    }
}

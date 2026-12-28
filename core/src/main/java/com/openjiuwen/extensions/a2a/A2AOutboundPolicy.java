/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.a2a;

/**
 * Decides, before a call leaves the process, whether this process may call a remote A2A agent.
 *
 * <p>The extension carries no policy of its own. A host that restricts outbound A2A calls, an enterprise
 * allowlist or denylist for example, installs its decision here; the client refuses a call the policy does not
 * permit and the call never reaches the transport. The policy sees the operation and the agent card of the remote
 * agent, so a host can decide on the agent id, its URL or any other card field.</p>
 *
 * @since 0.1.19
 */
@FunctionalInterface
public interface A2AOutboundPolicy {
    /**
     * Operation of {@code A2AClient#sendMessage}: a blocking or a streaming message.
     */
    String OPERATION_SEND = "message/send";

    /**
     * Operation of {@code A2AClient#cancelTask}.
     */
    String OPERATION_CANCEL = "tasks/cancel";

    /**
     * The policy of a client whose host installed none: every call is permitted.
     */
    A2AOutboundPolicy ALLOW_ALL = (operation, card) -> true;

    /**
     * Decides one outbound call. The decision is made again for every call, so a policy may follow a configuration
     * that changes at runtime.
     *
     * @param operation {@link #OPERATION_SEND} or {@link #OPERATION_CANCEL}
     * @param card agent card of the remote agent, or {@code null} when the client has none
     * @return {@code true} when the call may proceed
     */
    boolean permits(String operation, Object card);
}
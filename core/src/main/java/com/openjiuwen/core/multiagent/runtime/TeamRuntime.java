/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.multiagent.runtime;

import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.AgentProvider;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.session.AgentGroupSession;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Local team runtime for Python-style multi-agent communication.
 * <p>
 * This runtime intentionally keeps the first Java parity layer local and
 * synchronous: point-to-point dispatch and publish/subscribe routing happen
 * inside the current process, while registered agent cards are still mirrored
 * into {@link Runner#resourceMgr()} for discovery compatibility.
 * </p>
 * 
 * @since 0.1.7
 */
public class TeamRuntime {
    private static final String CALL_DEPTH_KEY = "_team_runtime_call_depth";
    private static final String ROOT_SENDER_KEY = "_team_runtime_root_sender";
    private static final String ROOT_RECIPIENT_KEY = "_team_runtime_root_recipient";
    private static final int MAX_DISPATCH_DEPTH = 64;

    private final String teamId;

    /**
     * LinkedHashMap<>.
     * 
     * @since 0.1.7
     */
    private final Map<String, AgentCard> agentCards = new LinkedHashMap<>();

    /**
     * LinkedHashMap<>.
     * 
     * @since 0.1.7
     */
    private final Map<String, AgentProvider<? extends BaseAgent>> providers = new LinkedHashMap<>();

    /**
     * SubscriptionManager.
     * 
     * @since 0.1.7
     */
    private final SubscriptionManager subscriptionManager = new SubscriptionManager();

    /**
     * LinkedHashMap<>.
     * 
     * @since 0.1.7
     */
    private final Map<String, AgentGroupSession> teamSessions = new LinkedHashMap<>();

    /**
     * TeamRuntime.
     * 
     * @param teamId teamId
     * @since 0.1.7
     */
    public TeamRuntime(String teamId) {
        this.teamId = teamId != null && !teamId.isBlank() ? teamId : "default";
    }

    /**
     * TeamRuntime.
     * 
     * @since 0.1.7
     */
    public TeamRuntime() {
        this("default");
    }

    /**
     * registerAgent.
     * 
     * @param card card
     * @param provider provider
     * @since 0.1.7
     */
    public void registerAgent(AgentCard card, AgentProvider<? extends BaseAgent> provider) {
        validateRegistration(card, provider);
        String agentId = card.getId();
        agentCards.put(agentId, card);
        providers.put(agentId, provider);

        try {
            Object existing = Runner.resourceMgr().getAgent(agentId);
            if (existing == null) {
                Runner.resourceMgr().addAgent(card, provider::get, null);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Local runtime dispatch uses the provider map above. ResourceMgr mirroring
            // is best-effort for discovery compatibility and should not break reuse.
        }
    }

    /**
     * unregisterAgent.
     * 
     * @param agentId agentId
     * @return the result
     * @since 0.1.7
     */
    public AgentCard unregisterAgent(String agentId) {
        providers.remove(agentId);
        subscriptionManager.unsubscribeAll(agentId);
        return agentCards.remove(agentId);
    }

    /**
     * hasAgent.
     * 
     * @param agentId agentId
     * @return the result
     * @since 0.1.7
     */
    public boolean hasAgent(String agentId) {
        return agentCards.containsKey(agentId);
    }

    /**
     * getAgentCard.
     * 
     * @param agentId agentId
     * @return the result
     * @since 0.1.7
     */
    public AgentCard getAgentCard(String agentId) {
        return agentCards.get(agentId);
    }

    /**
     * listAgents.
     * 
     * @return the result
     * @since 0.1.7
     */
    public List<String> listAgents() {
        return List.copyOf(agentCards.keySet());
    }

    /**
     * getAgentCount.
     * 
     * @return the result
     * @since 0.1.7
     */
    public int getAgentCount() {
        return agentCards.size();
    }

    /**
     * Resolve a registered agent instance by ID.
     * <p>
     * Exposes the same resolution path used by {@link #send} so team
     * subclasses (e.g. {@link com.openjiuwen.core.multiagent.teams.handoff.HandoffTeam})
     * can perform pre-invoke setup such as injecting handoff tools into the
     * agent's {@code AbilityManager}.
     * </p>
     * 
     * @param agentId ID of the agent to resolve.
     * @return resolved agent instance.
     * @since 0.1.7
     */
    public BaseAgent getAgentInstance(String agentId) {
        return resolveAgent(agentId);
    }

    /**
     * bindTeamSession.
     * 
     * @param session session
     * @since 0.1.7
     */
    public void bindTeamSession(AgentGroupSession session) {
        if (session != null) {
            teamSessions.put(session.getSessionId(), session);
        }
    }

    /**
     * unbindTeamSession.
     * 
     * @param sessionId sessionId
     * @since 0.1.7
     */
    public void unbindTeamSession(String sessionId) {
        if (sessionId != null) {
            teamSessions.remove(sessionId);
        }
    }

    /**
     * getTeamSession.
     * 
     * @param sessionId sessionId
     * @return the result
     * @since 0.1.7
     */
    public AgentGroupSession getTeamSession(String sessionId) {
        return sessionId == null ? null : teamSessions.get(sessionId);
    }

    /**
     * Sends a message to one agent. For a ReAct recipient, a map containing only a string
     * {@code message} also supplies that text as the {@code query} expected by the agent.
     * 
     * @param message message
     * @param recipient recipient
     * @param sender sender
     * @param sessionId sessionId
     * @param session session
     * @return the result
     * @since 0.1.7
     */
    public Object send(Object message, String recipient, String sender, String sessionId,
            AgentGroupSession session) {
        if (sender == null || sender.isBlank()) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_EXECUTION_ERROR, "error_msg",
                    "sender is required for team runtime messages");
        }
        BaseAgent agent = resolveAgent(recipient);
        AgentGroupSession resolvedSession = resolveSession(sessionId, session);
        int depth = 0;
        String rootSender = sender;
        String rootRecipient = recipient;
        if (resolvedSession != null) {
            Object depthObj = resolvedSession.getState(CALL_DEPTH_KEY);
            if (depthObj instanceof Number n) {
                depth = n.intValue();
            }
            Object stateRootSender = resolvedSession.getState(ROOT_SENDER_KEY);
            Object stateRootRecipient = resolvedSession.getState(ROOT_RECIPIENT_KEY);
            if (stateRootSender instanceof String s && !s.isBlank()) {
                rootSender = s;
            }
            if (stateRootRecipient instanceof String s && !s.isBlank()) {
                rootRecipient = s;
            }
            if (depth == 0) {
                rootSender = sender;
                rootRecipient = recipient;
            }
            if (depth >= MAX_DISPATCH_DEPTH) {
                throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_EXECUTION_ERROR, "error_msg",
                        "Message from '" + rootSender + "' to '" + rootRecipient + "' timed out after Nones");
            }
            resolvedSession.updateState(
                    Map.of(CALL_DEPTH_KEY, depth + 1, ROOT_SENDER_KEY, rootSender, ROOT_RECIPIENT_KEY, rootRecipient));
        }
        try {
            if (resolvedSession != null) {
                resolvedSession.setCurrentAgentId(recipient);
            }
            Object agentInput = message;
            if (agent instanceof ReActAgent && message instanceof Map<?, ?> payload
                    && payload.size() == 1 && payload.get("message") instanceof String task) {
                agentInput = Map.of("message", task, "query", task);
            }
            MessageEnvelope envelope = MessageEnvelope.builder().messageId(UUID.randomUUID().toString())
                    .message(agentInput).sender(sender).recipient(recipient).sessionId(sessionId).build();
            return agent.invoke(envelope.getMessage(), resolvedSession);
        } finally {
            if (resolvedSession != null) {
                resolvedSession.setCurrentAgentId(null);
                int nextDepth = 0;
                Object currentDepth = resolvedSession.getState(CALL_DEPTH_KEY);
                if (currentDepth instanceof Number n) {
                    nextDepth = Math.max(0, n.intValue() - 1);
                }
                resolvedSession.updateState(Map.of(CALL_DEPTH_KEY, nextDepth));
            }
        }
    }

    /**
     * publish.
     * 
     * @param message message
     * @param topicId topicId
     * @param sender sender
     * @param sessionId sessionId
     * @param session session
     * @since 0.1.7
     */
    public void publish(Object message, String topicId, String sender, String sessionId, AgentGroupSession session) {
        if (topicId == null || topicId.isBlank()) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_EXECUTION_ERROR, "error_msg",
                    "topic_id is required for publish");
        }
        MessageEnvelope envelope = MessageEnvelope.builder().messageId(UUID.randomUUID().toString()).message(message)
                .sender(sender).topicId(topicId).sessionId(sessionId).build();
        AgentGroupSession resolvedSession = resolveSession(sessionId, session);
        for (String subscriber : subscriptionManager.getSubscribers(topicId)) {
            if (resolvedSession != null) {
                resolvedSession.setCurrentAgentId(subscriber);
            }
            resolveAgent(subscriber).invoke(envelope.getMessage(), resolvedSession);
            if (resolvedSession != null) {
                resolvedSession.setCurrentAgentId(null);
            }
        }
    }

    /**
     * subscribe.
     * 
     * @param agentId agentId
     * @param topic topic
     * @since 0.1.7
     */
    public void subscribe(String agentId, String topic) {
        if (!hasAgent(agentId)) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_EXECUTION_ERROR, "error_msg",
                    "Agent '" + agentId + "' is not registered in runtime");
        }
        subscriptionManager.subscribe(agentId, topic);
    }

    /**
     * unsubscribe.
     * 
     * @param agentId agentId
     * @param topic topic
     * @since 0.1.7
     */
    public void unsubscribe(String agentId, String topic) {
        subscriptionManager.unsubscribe(agentId, topic);
    }

    /**
     * listSubscriptions.
     * 
     * @param agentId agentId
     * @return the result
     * @since 0.1.7
     */
    public Map<String, Object> listSubscriptions(String agentId) {
        return subscriptionManager.listSubscriptions(agentId);
    }

    /**
     * getSubscriptionCount.
     * 
     * @return the result
     * @since 0.1.7
     */
    public int getSubscriptionCount() {
        return subscriptionManager.getSubscriptionCount();
    }

    /**
     * getTeamId.
     * 
     * @return the result
     * @since 0.1.7
     */
    public String getTeamId() {
        return teamId;
    }

    /**
     * resolveAgent.
     * 
     * @param agentId agentId
     * @return the result
     * @since 0.1.7
     */
    private BaseAgent resolveAgent(String agentId) {
        AgentProvider<? extends BaseAgent> provider = providers.get(agentId);
        if (provider == null) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_EXECUTION_ERROR, "error_msg",
                    "Recipient '" + agentId + "' not registered in runtime");
        }
        BaseAgent agent = provider.get();
        if (agent instanceof CommunicableAgent communicable) {
            communicable.bindRuntime(this, agentId);
        }
        return agent;
    }

    /**
     * resolveSession.
     * 
     * @param sessionId sessionId
     * @param session session
     * @return the result
     * @since 0.1.7
     */
    private AgentGroupSession resolveSession(String sessionId, AgentGroupSession session) {
        if (session != null) {
            bindTeamSession(session);
            return session;
        }
        AgentGroupSession existing = getTeamSession(sessionId);
        if (existing != null) {
            return existing;
        }
        AgentGroupSession created = new AgentGroupSession(sessionId);
        bindTeamSession(created);
        return created;
    }

    /**
     * validateRegistration.
     * 
     * @param card card
     * @param provider provider
     * @since 0.1.7
     */
    private static void validateRegistration(AgentCard card, AgentProvider<? extends BaseAgent> provider) {
        if (card == null) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_ADD_RUNTIME_ERROR, "error_msg",
                    "Agent card is required");
        }
        if (provider == null) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_ADD_RUNTIME_ERROR, "error_msg",
                    "Agent provider is required");
        }
        if (card.getId() == null || card.getId().isBlank()) {
            throw ErrorHelper.buildError(StatusCode.AGENT_GROUP_ADD_RUNTIME_ERROR, "error_msg",
                    "Agent card id is required");
        }
    }
}

# Trace a call across Java packages

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Begin with the example's imports and identify the overload. The [repository guide](../../../../AGENTS.md) identifies the current single-agent entry points and compatibility packages.

| Path | Trace |
| --- | --- |
| Single agent | [`Runner`](../../../../core/src/main/java/com/openjiuwen/core/runner/Runner.java) → [`AgentManager`](../../../../core/src/main/java/com/openjiuwen/core/runner/resourcemanager/AgentManager.java) when resolving an ID → [`ReActAgent`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java) → model or tool. |
| Harness | [`HarnessFactory`](../../../../core/src/main/java/com/openjiuwen/harness/factory/HarnessFactory.java) → [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java) → task rounds, hooks and inner agent. |
| Team through the Runner | [`TeamRuntimeManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManager.java) → [`TeamAgent`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java) → member spawn and [`TeamBackend`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java). |
| Knowledge base | [`SimpleKnowledgeBase`](../../../../retrieval/src/main/java/com/openjiuwen/retrieval/SimpleKnowledgeBase.java) → configured indexer or retriever → merged result. |

Write down each identity that crosses a thread or storage boundary. Follow the same identifiers back through cancellation and completion. Check that a new invocation cannot inherit a stale registration.

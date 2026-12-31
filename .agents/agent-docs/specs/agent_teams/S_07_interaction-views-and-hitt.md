---
title: "User routing, human participants and interrupts"
author: antonjli
id: S_07_interaction-views-and-hitt
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/interaction/Router.java
  - core/src/main/java/com/openjiuwen/agentteams/interaction/UserInbox.java
  - core/src/main/java/com/openjiuwen/agentteams/interaction/HumanAgentInbox.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/StreamController.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/CoordinationManagerCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/interaction/InteractionCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/StreamControllerCompatibilityTest.java
---

# User routing, human participants and interrupts

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/interaction/Router.java), GitCode, 2026 (code repository).

A user can address a member, broadcast or send ordinary text to the leader. A configured human participant also has a member identity. The sender determines which validation path applies.

## Input classification

- A leading mention with a body can identify a roster member. Inline `@` text is ordinary message content. The router recognizes `@all` and `@*` for broadcast.
- The handoff path sends a known mention to its member. An unresolved target or plain text falls back to the leader's input sink.
- `HumanAgentInbox` checks that human participation is enabled and that the selected sender is a valid human member. An unknown sender is an error.

## Interrupt boundary

A resume supplies IDs belonging to the current execution's pending interrupts. The submitted IDs must be a subset of that pending set. A mention routes a message, while a resume resolves an outstanding interaction. Test both when a user sends text during an in-flight round.

## Implementation and regression checks

[`Router`](../../../../core/src/main/java/com/openjiuwen/agentteams/interaction/Router.java) · [`UserInbox`](../../../../core/src/main/java/com/openjiuwen/agentteams/interaction/UserInbox.java) · [`HumanAgentInbox`](../../../../core/src/main/java/com/openjiuwen/agentteams/interaction/HumanAgentInbox.java) · [`CoordinationManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java) · [`StreamController`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/StreamController.java)

- [`CoordinationManagerCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/CoordinationManagerCompatibilityTest.java) · `handoffUserInputShouldFallbackToLeaderWhenMentionTargetMissing`
- [`InteractionCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/interaction/InteractionCompatibilityTest.java) · `humanAgentInboxShouldRespectEnabledStateAndSenderSelection`
- [`StreamControllerCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/StreamControllerCompatibilityTest.java) · `interruptResumeValidationShouldRequireSubsetOfPendingInterruptIds`

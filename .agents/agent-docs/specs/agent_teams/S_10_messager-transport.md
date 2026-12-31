---
title: "Transport readiness and endpoint ownership"
author: antonjli
id: S_10_messager-transport
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/messager/TeamTransportRuntime.java
  - core/src/main/java/com/openjiuwen/agentteams/messager/MessagerTransportConfig.java
  - core/src/main/java/com/openjiuwen/agentteams/messager/InProcessMessager.java
  - core/src/main/java/com/openjiuwen/agentteams/messager/PyZmqMessager.java
  - core/src/test/java/com/openjiuwen/agentteams/messager/TeamTransportRuntimeTest.java
---

# Transport readiness and endpoint ownership

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/messager/TeamTransportRuntime.java), GitCode, 2026 (code repository).

`TeamTransportRuntime` binds a member identity to a team transport. The runtime can use the in-process backend or a configured ZeroMQ transport. Peer metadata must survive the handoff to a spawned member.

## Startup and delivery

A connect endpoint requires a usable address and resolved port. Invalid settings fail before socket startup. Subscription readiness is a delivery boundary. A caller can publish the first application message after readiness succeeds. An unreachable proxy must fail readiness instead of returning success.

## Shared lifetime

| Event | Expected outcome |
| --- | --- |
| A second registration uses the same member identity | Reject it and preserve the first transport. |
| Another team uses identical names and topics | Keep delivery scoped to the owning team. |
| Leader closes while a peer remains | Keep the shared proxy available to the peer. |
| Last owner closes | Release the proxy and direct ports for subsequent binding. |

Exercise shutdown after partial initialization as well as normal completion. The member worker has a separate cleanup obligation under [Member submission, failure and streaming rounds](S_05_member-spawn-and-stream.md).

## Implementation and regression checks

[`TeamTransportRuntime`](../../../../core/src/main/java/com/openjiuwen/agentteams/messager/TeamTransportRuntime.java) · [`MessagerTransportConfig`](../../../../core/src/main/java/com/openjiuwen/agentteams/messager/MessagerTransportConfig.java) · [`InProcessMessager`](../../../../core/src/main/java/com/openjiuwen/agentteams/messager/InProcessMessager.java) · [`PyZmqMessager`](../../../../core/src/main/java/com/openjiuwen/agentteams/messager/PyZmqMessager.java)

- [`TeamTransportRuntimeTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/messager/TeamTransportRuntimeTest.java) · `firstPublishedApplicationMessageArrivesAfterSubscriptionReadiness`
- [`TeamTransportRuntimeTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/messager/TeamTransportRuntimeTest.java) · `closingLeaderKeepsProxyAliveUntilLastMemberCloses`
- [`TeamTransportRuntimeTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/messager/TeamTransportRuntimeTest.java) · `duplicateMemberIsRejectedWithoutReplacingItsTransport`

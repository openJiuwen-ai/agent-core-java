---
title: "Coordination, polling and event worker shutdown"
author: antonjli
id: S_03_coordination-protocol
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/coordination/EventBus.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/coordination/CoordinationKernel.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/coordination/EventBusLifecycleTest.java
---

# Coordination, polling and event worker shutdown

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java), GitCode, 2026 (code repository).

A coordination manager wires transport subscriptions to the team's runtime. The event bus dispatches coordination events and schedules polling. Handlers decide how an event affects the team.

## Lifecycle

- Start wires transport callbacks. A self-published event must not be processed a second time as a peer event.
- A pause can publish standby and unsubscribe transport listeners. The bus also distinguishes pausing polls from stopping its dispatch worker.
- A stop requested by a callback cannot join that same callback. A different thread stopping the bus releases the lifecycle monitor while waiting for cleanup.

## A delayed callback

Suppose a handler is still cleaning up when the stop wait expires. Retain ownership of that worker until cleanup finishes. Starting an overlapping worker would allow queued events from the first round to reach the next one. A successful restart must begin with the prior worker retired.

The transport has a separate close path. See [Transport readiness and endpoint ownership](S_10_messager-transport.md).

## Implementation and regression checks

[`CoordinationManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java) · [`EventBus`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/coordination/EventBus.java) · [`CoordinationKernel`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/coordination/CoordinationKernel.java)

- [`EventBusLifecycleTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/coordination/EventBusLifecycleTest.java) · `callbackCanRequestOwnStopWithoutWaitingForItself`
- [`EventBusLifecycleTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/coordination/EventBusLifecycleTest.java) · `stoppedWorkerDoesNotDispatchQueuedEventsIntoNextRound`
- [`EventBusLifecycleTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/coordination/EventBusLifecycleTest.java) · `timedOutStopRetainsWorkerOwnershipUntilCleanupFinishes`

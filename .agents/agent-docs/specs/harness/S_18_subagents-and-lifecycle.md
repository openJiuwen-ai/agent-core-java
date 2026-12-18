---
title: "SuperAgent lifecycle and delivery"
author: antonjli
id: S_18_subagents-and-lifecycle
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/superagent/api/SuperAgentRuntime.java
  - core/src/main/java/com/openjiuwen/harness/superagent/runtime/SuperAgentRuntimeImpl.java
  - core/src/main/java/com/openjiuwen/harness/superagent/delivery/DeliveryDispatcher.java
  - core/src/test/java/com/openjiuwen/harness/superagent/runtime/SuperAgentRuntimeImplTest.java
  - core/src/test/java/com/openjiuwen/harness/superagent/api/LifecycleContractTest.java
  - core/src/test/java/com/openjiuwen/harness/superagent/delivery/DeliveryDispatcherTest.java
---

# SuperAgent lifecycle and delivery

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/superagent/api/SuperAgentRuntime.java), GitCode, 2026 (code repository).

`SuperAgentRuntime` exposes start, stop, state and lifecycle listeners. This runtime owns an executor and publishes events independently of a [DeepAgent session admission and shutdown](S_02_deep-agent-architecture.md) task loop.

## Runtime owner

Start transitions the implementation to running. A repeated start is safe. Closing the runtime delegates to stop and gives try-with-resources callers a release path. A failing event listener must leave lifecycle handling available to the runtime.

## Delivery boundary

`DeliveryDispatcher` applies the host sanitizer before channel-specific shaping and hands the message to the delivery port. A port failure can produce `false`. Inspect that return value when testing user-visible delivery. A successful runtime start or a published lifecycle event cannot certify that a recipient got a message.

## Implementation and regression checks

[`SuperAgentRuntime`](../../../../core/src/main/java/com/openjiuwen/harness/superagent/api/SuperAgentRuntime.java) · [`SuperAgentRuntimeImpl`](../../../../core/src/main/java/com/openjiuwen/harness/superagent/runtime/SuperAgentRuntimeImpl.java) · [`DeliveryDispatcher`](../../../../core/src/main/java/com/openjiuwen/harness/superagent/delivery/DeliveryDispatcher.java)

- [`SuperAgentRuntimeImplTest`](../../../../core/src/test/java/com/openjiuwen/harness/superagent/runtime/SuperAgentRuntimeImplTest.java) · `startMovesRuntimeToRunningAndStopReleasesResources`
- [`SuperAgentRuntimeImplTest`](../../../../core/src/test/java/com/openjiuwen/harness/superagent/runtime/SuperAgentRuntimeImplTest.java) · `startIsIdempotent`
- [`SuperAgentRuntimeImplTest`](../../../../core/src/test/java/com/openjiuwen/harness/superagent/runtime/SuperAgentRuntimeImplTest.java) · `brokenListenerDoesNotBreakLifecycle`
- [`LifecycleContractTest`](../../../../core/src/test/java/com/openjiuwen/harness/superagent/api/LifecycleContractTest.java) · `closeDelegatesToStop`
- [`DeliveryDispatcherTest`](../../../../core/src/test/java/com/openjiuwen/harness/superagent/delivery/DeliveryDispatcherTest.java) · `hostSanitizerRunsBeforeDeliveryShaping`
- [`DeliveryDispatcherTest`](../../../../core/src/test/java/com/openjiuwen/harness/superagent/delivery/DeliveryDispatcherTest.java) · `portFailureIsReportedAsFalse`

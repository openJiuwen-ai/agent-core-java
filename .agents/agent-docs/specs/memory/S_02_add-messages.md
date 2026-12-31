---
title: "Message validation and memory output"
author: antonjli
id: S_02_add-messages
type: S
modules:
  - memory
files:
  - memory/src/main/java/com/openjiuwen/memory/LongTermMemory.java
  - memory/src/main/java/com/openjiuwen/memory/AddMemResult.java
  - memory/src/test/java/com/openjiuwen/memory/LongTermMemoryAddMessagesResultTest.java
---

# Message validation and memory output

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/memory/src/main/java/com/openjiuwen/memory/LongTermMemory.java), GitCode, 2026 (code repository).

The message ingestion path returns an `AddMemResult`. Distinguish a valid empty outcome from an invalid request when consuming the asynchronous result.

## Outcomes

| Request | Observation |
| --- | --- |
| Valid conversation with generation enabled | The caller can inspect the generated memory fields for this round. |
| Assistant-only input or a disabled generation flag | The tested paths return empty memory results. |
| Scope ID containing a slash | Validation raises an error. Treating it as an empty result would hide a caller error. |

Retain the first result while submitting a second round to check independence. Scope setup is described in [Memory scope configuration and store migration](S_01_scope-and-stores.md).

## Implementation and regression checks

[`LongTermMemory`](../../../../memory/src/main/java/com/openjiuwen/memory/LongTermMemory.java) · [`AddMemResult`](../../../../memory/src/main/java/com/openjiuwen/memory/AddMemResult.java)

- [`LongTermMemoryAddMessagesResultTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryAddMessagesResultTest.java) · `normalFlowReturnsAddMemResult`
- [`LongTermMemoryAddMessagesResultTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryAddMessagesResultTest.java) · `assistantOnlyReturnsEmpty`
- [`LongTermMemoryAddMessagesResultTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryAddMessagesResultTest.java) · `genMemFalseReturnsEmpty`
- [`LongTermMemoryAddMessagesResultTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryAddMessagesResultTest.java) · `scopeIdWithSlashRaisesError`
- [`LongTermMemoryAddMessagesResultTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryAddMessagesResultTest.java) · `multiRoundIndependentResults`

---
title: "CLI session persistence"
author: antonjli
id: S_15_cli-and-config
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/cli/storage/CliSessionStore.java
  - core/src/test/java/com/openjiuwen/harness/cli/storage/CliSessionStoreTest.java
---

# CLI session persistence

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/cli/storage/CliSessionStore.java), GitCode, 2026 (code repository).

The CLI session store tracks the active conversation and writes JSON in its store directory. This record describes the conversation visible to the CLI. Runtime recovery uses a separate [Step ownership, pause and recovery](../core_runtime/S_02_session-step-checkpoints.md) cursor.

## Store lifecycle

- Calling `addMessage` with no current session leaves the directory empty. There is no implicit conversation to resume.
- `newSession` establishes the session ID and model. After adding messages, inspect the saved metadata and ordered role/content pairs.
- `listSessions` returns persisted summaries. Create two sessions in one temporary directory and verify that both IDs are discoverable even though only one is current.

When diagnosing missing history, compare the active ID, selected store directory and saved file before changing the agent's checkpointer.

## Implementation and regression checks

[`CliSessionStore`](../../../../core/src/main/java/com/openjiuwen/harness/cli/storage/CliSessionStore.java)

- [`CliSessionStoreTest`](../../../../core/src/test/java/com/openjiuwen/harness/cli/storage/CliSessionStoreTest.java) · `newSessionCreatesCurrentRecord`
- [`CliSessionStoreTest`](../../../../core/src/test/java/com/openjiuwen/harness/cli/storage/CliSessionStoreTest.java) · `addMessageWithoutSessionDoesNotCreateFiles`
- [`CliSessionStoreTest`](../../../../core/src/test/java/com/openjiuwen/harness/cli/storage/CliSessionStoreTest.java) · `addMessagePersistsJsonSessionFile`
- [`CliSessionStoreTest`](../../../../core/src/test/java/com/openjiuwen/harness/cli/storage/CliSessionStoreTest.java) · `sessionJsonContainsMetadata`
- [`CliSessionStoreTest`](../../../../core/src/test/java/com/openjiuwen/harness/cli/storage/CliSessionStoreTest.java) · `listSessionsReturnsPersistedSummaries`

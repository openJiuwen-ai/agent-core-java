---
title: "Evolution log and projected skill content"
author: antonjli
id: S_02_evolution-store
type: S
modules:
  - agent-evolving
files:
  - core/src/main/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStore.java
  - core/src/test/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStoreTest.java
---

# Evolution log and projected skill content

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStore.java), GitCode, 2026 (code repository).

`EvolutionStore` maintains an evolution log and a materialized skill. A record can affect the skill text or create a script. A caller needs the log and the projected files to agree after a failed append.

## Failure checks

- Start with a known skill body, inject a failing write and compare the original bytes with the file after the future fails. Read the log again and check for a stray entry.
- For a script record, inspect the output directory and the record's payload. A failed append should leave the input available for retry.
- An invalid JSON readback after saving the log is an error. Waiting for completion is part of observing that failure.

These checks cover the tested exception paths within an append. They do not establish atomicity across a process crash or across every record in an approval request.

## Implementation and regression checks

[`EvolutionStore`](../../../../core/src/main/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStore.java)

- [`EvolutionStoreTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStoreTest.java) · `appendRecordRollsBackProjectionOnFailure`
- [`EvolutionStoreTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStoreTest.java) · `appendRecordRollsBackLogOnFailure`
- [`EvolutionStoreTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStoreTest.java) · `appendRecordRollsBackScriptFileAndKeepsPayloadOnFailure`
- [`EvolutionStoreTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/checkpointing/EvolutionStoreTest.java) · `saveEvolutionLogRaisesWhenReadbackIsInvalidJson`

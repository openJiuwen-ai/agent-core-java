---
title: "Memory scope configuration and store migration"
author: antonjli
id: S_01_scope-and-stores
type: S
modules:
  - memory
files:
  - memory/src/main/java/com/openjiuwen/memory/LongTermMemory.java
  - memory/src/test/java/com/openjiuwen/memory/LongTermMemoryTest.java
---

# Memory scope configuration and store migration

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/memory/src/main/java/com/openjiuwen/memory/LongTermMemory.java), GitCode, 2026 (code repository).

`LongTermMemory` separates the configuration read by the caller from its stored representation. Store registration also provides an entry point for schema migration.

## Scope round trip

`setScopeConfig` copies the input, calls `encodeApiKeys`, stores the copy under a tenant-resolved key and invalidates the scope embedding after the write. The read path calls `decodeApiKeys`. The active key length tests accept an empty setting or 32 bytes and reject other nonempty lengths. The original encryption round-trip fixture is disabled at this revision. Treat the encoding path as an implementation observation until that fixture is updated.

## Registration

The combined test registers key-value, vector and SQL stores. It inspects migrated content and schema versions across the stores, including the new column on the message table. Exercising only the key-value migration would miss interactions during registration. The test restores the shared migration registries during teardown.

## Implementation and regression checks

[`LongTermMemory`](../../../../memory/src/main/java/com/openjiuwen/memory/LongTermMemory.java)

- [`LongTermMemoryTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryTest.java) · `setConfigRejectsInvalidNonEmptyCryptoKeyLength`
- [`LongTermMemoryTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryTest.java) · `setConfigAcceptsEmptyAnd32ByteCryptoKeys`
- [`LongTermMemoryTest`](../../../../memory/src/test/java/com/openjiuwen/memory/LongTermMemoryTest.java) · `registerStoreRunsKvVectorAndSqlMigrationsTogether`

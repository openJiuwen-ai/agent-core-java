---
title: "Graph memory input and episode lookup"
author: antonjli
id: S_03_graph-episodes
type: S
modules:
  - memory
files:
  - memory/src/main/java/com/openjiuwen/memory/graph/graph_memory/GraphMemory.java
  - memory/src/main/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidator.java
  - memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidatorTest.java
  - memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryTest.java
---

# Graph memory input and episode lookup

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/memory/src/main/java/com/openjiuwen/memory/graph/graph_memory/GraphMemory.java), GitCode, 2026 (code repository).

Graph memory constructs episode state with a reference time and prompt language. The graph fixtures supply an embedding implementation and verify that an added episode can be found again.

## Search contract

Normalize a single user ID to a list. Preserve the requested IDs when the input is already a list. An empty query or a set of search flags containing non-boolean values raises a validation error with `MEMORY_STORE_VALIDATION_INVALID`.

## Regression boundary

Use a fixed reference time and embedding fixture. First assert the initialized language and timestamp, then check that adding memory creates the expected episode and that search returns it. Keep query validation tests independent from the storage path so a malformed request cannot be mistaken for an empty result.

## Implementation and regression checks

[`GraphMemory`](../../../../memory/src/main/java/com/openjiuwen/memory/graph/graph_memory/GraphMemory.java) · [`GraphMemoryInputValidator`](../../../../memory/src/main/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidator.java)

- [`GraphMemoryInputValidatorTest`](../../../../memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidatorTest.java) · `validQueryAndUserIdReturnsList`
- [`GraphMemoryInputValidatorTest`](../../../../memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidatorTest.java) · `userIdListReturnedAsIs`
- [`GraphMemoryInputValidatorTest`](../../../../memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidatorTest.java) · `emptyQueryRaises`
- [`GraphMemoryInputValidatorTest`](../../../../memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryInputValidatorTest.java) · `settingsNotAllBoolRaises`
- [`GraphMemoryTest`](../../../../memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryTest.java) · `initStateMirrorsConfiguredPromptLanguageAndReferenceTime`
- [`GraphMemoryTest`](../../../../memory/src/test/java/com/openjiuwen/memory/graph/graph_memory/GraphMemoryTest.java) · `addMemoryPersistsEpisodeAndSearchesIt`

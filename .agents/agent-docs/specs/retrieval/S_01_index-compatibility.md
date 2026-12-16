---
title: "Knowledge base and index compatibility"
author: antonjli
id: S_01_index-compatibility
type: S
modules:
  - retrieval
files:
  - retrieval/src/main/java/com/openjiuwen/retrieval/KnowledgeBase.java
  - retrieval/src/main/java/com/openjiuwen/retrieval/common/KnowledgeBaseConfig.java
  - retrieval/src/main/java/com/openjiuwen/retrieval/indexing/indexer/Indexer.java
  - retrieval/src/test/java/com/openjiuwen/retrieval/KnowledgeBaseConfigurationValidationTest.java
---

# Knowledge base and index compatibility

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/retrieval/src/main/java/com/openjiuwen/retrieval/KnowledgeBase.java), GitCode, 2026 (code repository).

`KnowledgeBase` can be assembled in stages. A missing vector store or index manager postpones the comparison. Whichever setter completes the pair becomes a validation point.

## Compatibility checks

Compare the available database and distance settings and the field names used for text, dense and sparse vectors, metadata and document IDs. A mismatch stops validation at the first conflicting attribute. Fixing that conflict can expose a second one.

## Reproduction

Build a compatible pair first. Change only the distance metric, then exercise both setter orders and inspect the error. A test that constructs the incomplete object alone cannot demonstrate compatibility. Follow the validated pair into [Document indexing and multi-base retrieval](S_02_document-and-query-flow.md).

## Implementation and regression checks

[`KnowledgeBase`](../../../../retrieval/src/main/java/com/openjiuwen/retrieval/KnowledgeBase.java) · [`KnowledgeBaseConfig`](../../../../retrieval/src/main/java/com/openjiuwen/retrieval/common/KnowledgeBaseConfig.java) · [`Indexer`](../../../../retrieval/src/main/java/com/openjiuwen/retrieval/indexing/indexer/Indexer.java)

- [`KnowledgeBaseConfigurationValidationTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/KnowledgeBaseConfigurationValidationTest.java) · `validationSkippedWhenVectorStoreIsNone`
- [`KnowledgeBaseConfigurationValidationTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/KnowledgeBaseConfigurationValidationTest.java) · `validationRunsWhenSettingVectorStoreAfterIndexManager`
- [`KnowledgeBaseConfigurationValidationTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/KnowledgeBaseConfigurationValidationTest.java) · `validationRunsWhenSettingIndexManagerAfterVectorStore`
- [`KnowledgeBaseConfigurationValidationTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/KnowledgeBaseConfigurationValidationTest.java) · `validationFailsOnMismatchDistanceMetric`
- [`KnowledgeBaseConfigurationValidationTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/KnowledgeBaseConfigurationValidationTest.java) · `validationFailsOnFirstMismatch`

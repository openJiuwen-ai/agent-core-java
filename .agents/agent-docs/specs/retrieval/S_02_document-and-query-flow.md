---
title: "Document indexing and multi-base retrieval"
author: antonjli
id: S_02_document-and-query-flow
type: S
modules:
  - retrieval
files:
  - retrieval/src/main/java/com/openjiuwen/retrieval/SimpleKnowledgeBase.java
  - retrieval/src/main/java/com/openjiuwen/retrieval/KnowledgeBase.java
  - retrieval/src/test/java/com/openjiuwen/retrieval/SimpleKnowledgeBaseTest.java
---

# Document indexing and multi-base retrieval

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/retrieval/src/main/java/com/openjiuwen/retrieval/SimpleKnowledgeBase.java), GitCode, 2026 (code repository).

`SimpleKnowledgeBase` coordinates indexing, retrieval and the shape of merged results. Each boundary has an observable input that a test double can capture.

## Write and read

The indexing fixture adds one document to `kb1`. It returns a document ID and builds the vector chunk index `kb_kb1_chunks` with image captioning enabled and the database name from the vector store. On the query path, the supplied retriever sees the resolved mode, limit and options. The sparse fixture passes a top count of three.

## Duplicate text across bases

The multi-base fixture produces two distinct texts. With source information enabled, the shared text carries both base IDs, the first entry's metadata and separate score fields. Check the merged object as well as text order. Returning a deduplicated string list can conceal lost attribution.

## Implementation and regression checks

[`SimpleKnowledgeBase`](../../../../retrieval/src/main/java/com/openjiuwen/retrieval/SimpleKnowledgeBase.java) · [`KnowledgeBase`](../../../../retrieval/src/main/java/com/openjiuwen/retrieval/KnowledgeBase.java)

- [`SimpleKnowledgeBaseTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/SimpleKnowledgeBaseTest.java) · `addDocumentsBuildsChunkIndexWithCaptionFlagAndVectorStoreDatabaseName`
- [`SimpleKnowledgeBaseTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/SimpleKnowledgeBaseTest.java) · `retrieveUsesProvidedRetrieverWithResolvedModeAndOptions`
- [`SimpleKnowledgeBaseTest`](../../../../retrieval/src/test/java/com/openjiuwen/retrieval/SimpleKnowledgeBaseTest.java) · `retrieveMultiKbUsesPythonLimitAndWithSourceMergeSemantics`

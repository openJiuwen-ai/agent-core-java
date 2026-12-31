---
title: "Enterprise memory local integration: retrieval, tenant scope and local debug"
author: gyx
id: D_20261228_memory-local-integration
type: D
modules:
  - memory
status: active
---

# Enterprise memory local integration

This design covers the local enterprise memory path: lite retrieval, tenant-scoped memory access, and local
agent-memory orchestration. The original planning stages S1–S3 are retained here only as a traceability map;
S4 (Kubernetes templates and production management-plane rollout) is deliberately outside this change.

## Scope and constraints

- Lite retrieval stays inside `memory/src/main/java/.../memory/lite`: replace substring-only retrieval with a
  deterministic
  BM25, vector and hybrid-score path; keep the public `MemorySettings` and `LongTermMemory` boundary.
- Tenant-scoped access keeps the common `MemoryStore` SPI independent of the server protocol. The server passes a
  checked
  `TenantMemoryOptions` through `ServeRequest.metadata`; the runtime adapter maps it to agent-memory five-dimension
  scope.
- Local integration adds the agent-memory process, environment propagation, readiness probe and smoke cases to the
  existing
  `deploy/jiuwenswarm-ee-lite` orchestrator. It does not add K8s resources.
- Upstream reference repositories remain read-only. This note records implementation decisions; behavior changes
  must be represented by code and tests in the owning repository.

## Decisions

### D1. Lite retrieval is an in-process retrieval backend

`MemoryIndexManager` chunks markdown into passages and applies the configured hybrid channels. Keyword ranking
uses a BM25-like term score and CJK tokenization; vector ranking uses the configured embedding provider; hybrid
fusion applies the configured weights without re-normalizing their sum. When no embedding provider is configured,
the Java path stays keyword-only rather than synthesizing vectors; the existing hashing provider is only an
explicit mock/test choice, not an implicit production semantic path. Search excludes the memory summary and
today/yesterday session files and bounds candidates by `candidateMultiplier` with the same 200-item ceiling as
Python. Status reports the actual backend and availability instead of hard-coded unavailable placeholders.

The default `MemorySettings.store.path` is now materialized as a persistent `memory.db` following the Core lite
SQLite schema: `meta`, `files`, `chunks`, `embedding_cache`, and an optional `chunks_fts` FTS5 schema. The Java
manager re-materializes the index when the Markdown file snapshot changes and keeps file-based keyword/vector
search available if SQLite initialization fails. Vector ranking remains a Java cosine fallback; `sqlite-vec`
virtual-table/search parity is not claimed.

### D2. Request identity travels as a checked value, not as a trusted business field

The server creates `TenantMemoryOptions` only from `E2ARequestContext.TenantIdentity` and the current Agent/session
context. `MemoryRequestContext` serializes that value into internal query metadata. The adapter accepts it only
through the same metadata path and keeps static `scope-org/scope-user` for personal or explicitly unbound requests.
No public request or tool parameter may supply or overwrite the identity.

### D3. Tenant stores are pooled by the stable tenant identity

The tenant pool key includes `org`, `space`, `user` and `agent`; `session` is request-scoped and is replaced for
each store call. A shared endpoint/API client does not mean shared provider selection: each entry gets its own
checked identity binding. The server only resolves an entry after its authentication boundary has produced the
tenant identity.

### D4. The lite memory service is a supervised local process

The orchestrator starts `agent-memory` on loopback beside mock LLM and core services, generates local service and
test selector credentials, passes endpoint/key through runtime to the Java launcher, and checks both `/healthz`
and an authenticated write/search/delete/isolation smoke before reporting readiness. This is the S3 local
validation loop; the production S4 deployment remains separate.

### D5. Task-memory model clients are instance-scoped

`TaskMemoryService` accepts the task-memory model, embedding model, credentials, and `api_base` for one
`task_memory_config` instance. It creates the LLM and embedding clients for that instance instead of writing
`API_BASE` into Core's process-wide `Config`. This keeps concurrent tenants and agents from overwriting each
other's endpoint selection. The task-memory rail is still distinct from the `agent-memory /v1` HTTP connection
configuration.

### D6. Extraction and graph parity are recorded at their real boundary

`MemoryAnalyzer`, `LongTermMemoryExtractor`, and `Generator` cover the Java side of the
`process.extract` path: analysis output, variable extraction, summary/fragment generation, and explicit-instruction
operations. Graph memory has separate entity/relation extraction, merge/dedupe, persistence boundaries, and
Python-parity tests. Neither graph memory nor the graph extraction pipeline is the lite Markdown index.

`agent-memory`'s enterprise `shadow.db` is a separate composite protocol (SQLite + FTS5 + `sqlite-vec`) and is not
the same artifact as Core lite's `memory.db`. This branch persists and reads Core lite's `memory.db` schema, but
does not claim enterprise `shadow.db` or full `sqlite-vec` parity. Extraction and graph tests are evidence for
the Java behavior that exists; they are not a claim that every Python high-level capability has been aligned.

## Verification evidence (2026-12-28)

- Lite retrieval: `mvn -pl memory -Dtest=MemoryIndexManagerTest,EmbeddingsTest test` passed 25 tests. Coverage includes
  Chinese/multi-term BM25 ranking, explicit mock vector behavior, weighted hybrid fusion without weight
  re-normalization, summary/recent-session exclusion, candidate bounds, keyword-only behavior when no embedding
  provider is configured, backend status, mock fallback and disabled-channel behavior. The combined rail/retrieval
  run passed 43 tests
  (18 rail parity + 12 embedding + 13 index-manager tests).
- Tenant-scoped access: runtime adapter tests passed tenant scope mapping, invalid identity rejection, stable
  tenant-store pooling,
  request-specific session replacement and server-checked identity header binding.
- Core task-memory client boundary: `TaskMemoryServiceRetrieveFlowTest` and `EmbeddingTest` pass 19 tests, covering
  instance-local `api_base`, no mutation of global `Config.API_BASE`, and OpenAI-compatible embeddings endpoint
  normalization.
- R1.4 extraction: after removing the stale disabled assertions and stubbing the current
  `Model.invoke(List, ModelInvokeOptions)` API, `GeneratorTest` and `MemoryAnalyzerTest` pass 5 active tests with
  0 skipped. They cover fragment-switch filtering, Python fragment-item shapes, prompt injection, and returned
  variable parsing.
- Graph and extraction evidence: `GraphMemoryBaseParityTest`, `GraphMemoryBaseTest`,
  `MemoryExtractCommonTest`, and `LongTermMemoryTest` have active coverage; the parity suite is run separately
  from the lite index tests. These tests establish graph/memory behavior; enterprise `shadow.db`/`sqlite-vec`
  parity remains an explicit limitation.
- The combined lite run passed 17 `MemoryIndexManagerTest` cases, including SQLite schema/restart recall,
  same-manager file refresh, FTS row materialization, and filesystem fallback when the DB path cannot be
  initialized. The latest full targeted memory run passed 147 tests with 4 pre-existing skips (18 rail parity,
  84 graph parity, 12 embedding, 17 lite index, 5 extraction, plus the other selected graph/long-term cases).
- Local integration: Python `py_compile` passed; `agent_memory_local.py` was exercised against the real
  `agent-memory` trusted entrypoint for authenticated write, search, cross-scope isolation and delete. The
  complete `./deploy.sh init` lite cold start passed in the current dev environment, including the trusted
  wrapper, six venvs, both web builds, seed, WS `chat.final`, and the E2E suite's 10 passing cases.

The design is accepted only as an implementation record; any behavior not represented in the tests above remains
open. Management-plane configuration delivery (original S2.4/S2.5) and K8s rollout (original S4) are explicitly
outside this change. S2.5
transport credential-boundary tests live in the runtime repository; S4 still owns production secret, child-env
and log/dump-sink audit. A Runtime build that consumes the new Core constructor must first install the matching
`com.openjiuwen:agent-core-java:0.1.19` artifact; use `mvn -pl core,memory -am -DskipTests install` in
`agent-core-java` before rebuilding Runtime.

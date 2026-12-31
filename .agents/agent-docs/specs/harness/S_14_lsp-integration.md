---
title: "Language server identity and document state"
author: antonjli
id: S_14_lsp-integration
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/lsp/core/LSPServerManager.java
  - core/src/test/java/com/openjiuwen/harness/lsp/core/LspServerManagerTest.java
---

# Language server identity and document state

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/lsp/core/LSPServerManager.java), GitCode, 2026 (code repository).

A language server instance is identified by server and root. The same server configuration can therefore serve two roots through distinct instances.

## Request routing

Check resolved path containment before routing a file to a root. A sibling with a similar path prefix belongs outside that root. For the selected key, `getOrStartServer` can return a healthy cached instance.

## Open and change

In the fake-server fixture, opening a file emits `textDocument/didOpen` with version zero and the full text. Changing it emits `textDocument/didChange` with version one and the complete new text. Compare the URI, method order and payload. The manager's open-file flag alone cannot tell whether the server received the change.

## Implementation and regression checks

[`LSPServerManager`](../../../../core/src/main/java/com/openjiuwen/harness/lsp/core/LSPServerManager.java)

- [`LspServerManagerTest`](../../../../core/src/test/java/com/openjiuwen/harness/lsp/core/LspServerManagerTest.java) · `serverInstanceKeyUsesServerAndRootIdentity`
- [`LspServerManagerTest`](../../../../core/src/test/java/com/openjiuwen/harness/lsp/core/LspServerManagerTest.java) · `pathBelongsToRootUsesResolvedPathContainment`
- [`LspServerManagerTest`](../../../../core/src/test/java/com/openjiuwen/harness/lsp/core/LspServerManagerTest.java) · `getOrStartServerReturnsHealthyCachedInstance`
- [`LspServerManagerTest`](../../../../core/src/test/java/com/openjiuwen/harness/lsp/core/LspServerManagerTest.java) · `openAndChangeFileSendFullDocumentNotifications`

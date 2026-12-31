---
title: "Tool registration and MCP server teardown"
author: antonjli
id: S_08_tool-registration
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/runner/resourcemanager/ToolManager.java
  - core/src/main/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClient.java
  - core/src/test/java/com/openjiuwen/core/runner/resourcemanager/ToolManagerTest.java
---

# Tool registration and MCP server teardown

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/runner/resourcemanager/ToolManager.java), GitCode, 2026 (code repository).

The tool manager tracks callable tool IDs, server IDs and the set of IDs associated with a server name. Server registration spans a client connection and publication of the tools discovered through that connection.

## Registration boundaries

- Concurrent registration of one local tool ID admits one owner. Distinct IDs can progress independently.
- Calls for the same MCP server ID serialize while registration is in progress. Servers sharing a display name still have separate IDs.
- A refresh failure after connection must disconnect the unregistered client. A failure during publication must roll back tools already added by that attempt and release the server-specific lock.

## Removal and re-registration

Removing a server disconnects its client and updates the name index. Other IDs for a shared name must remain addressable. A retry after partial registration is a useful check for leaked locks, retained clients and stale tool IDs.

For process-backed connections see [MCP stdio session and response reader lifetime](S_09_stdio-session.md).

## Implementation and regression checks

[`ToolManager`](../../../../core/src/main/java/com/openjiuwen/core/runner/resourcemanager/ToolManager.java) · [`StdioClient`](../../../../core/src/main/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClient.java)

- [`ToolManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/ToolManagerTest.java) · `addToolRejectsDuplicateIdAtomicallyUnderContention`
- [`ToolManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/ToolManagerTest.java) · `addToolServerRollsBackPartiallyRegisteredToolsWhenRegistrationFails`
- [`ToolManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/ToolManagerTest.java) · `removeToolServerDisconnectsClientAndRemovesNameIndex`

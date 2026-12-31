---
title: "MCP stdio session and response reader lifetime"
author: antonjli
id: S_09_stdio-session
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClient.java
  - core/src/test/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClientTest.java
---

# MCP stdio session and response reader lifetime

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClient.java), GitCode, 2026 (code repository).

`StdioClient` owns a connected session. Each `JsonRpcProcessSession` owns a child process, its streams, a response reader executor and a separate stderr drain. The response reader is reused across requests in that session.

## One exchange

1. Initialization completes the protocol handshake and sends the initialized notification. Tool and resource operations require a connected session.
2. A response read selects the numeric request ID. Notifications can arrive first. A server ping can require a reply before the expected result arrives.
3. A timed wait cancels the read future on timeout. Session cleanup terminates a process that would otherwise keep the read blocked.

## Shutdown

The stderr drain keeps a bounded tail for diagnostics. Closing the session shuts down the reader pool, and repeated disconnects are supported. Test both a silent child and a noisy child that writes without line breaks. Collecting all stderr into an unbounded string would defeat the tail limit.

See [Tool registration and MCP server teardown](S_08_tool-registration.md) for cleanup when a connected server fails tool discovery.

## Implementation and regression checks

[`StdioClient`](../../../../core/src/main/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClient.java)

- [`StdioClientTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClientTest.java) · `connectInitializesSessionAndDisconnectIsIdempotent`
- [`StdioClientTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClientTest.java) · `jsonRpcProcessSessionRespondsToServerPingWhileWaitingForResponse`
- [`StdioClientTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/tool/mcp/client/StdioClientTest.java) · `jsonRpcProcessSessionTimesOutWaitingForResponseAndCleansProcess`

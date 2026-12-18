---
title: Guarded tool results in context
author: antonjli
id: F_20261208_tool-result-guard
type: F
modules:
- core-runtime
commit: 0bc0279b4ba457b5c2d07db00e6810283d70bac6
files:
- core/src/main/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessor.java
- core/src/main/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHook.java
- core/src/main/java/com/openjiuwen/core/context/processor/guard/UntrustedContentSanitizer.java
- core/src/main/java/com/openjiuwen/core/context/processor/guard/UntrustedContentWrapper.java
---

# Guarded tool results in context

> Change · openJiuwen contributors, [0bc0279b4](https://gitcode.com/openJiuwen/agent-core-java/commit/0bc0279b4ba457b5c2d07db00e6810283d70bac6), GitCode, 2026-12-08 (code repository).

The context processor can apply a trust decision before sending a tool result to a model. It keeps the original message available to the application. The trust decision combines tool metadata with the host's selection.

## Caller-visible check

Feed one message through [`ToolResultGuardProcessor`](../../../../core/src/main/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessor.java) and inspect the original alongside the model-facing copy. Compare the call ID, content and metadata. Use a trusted card with and without host approval to test the decision separately from wrapping.

## Current contract and tests

[Tool results entering model context](../../specs/core_runtime/S_12_tool-result-guard.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)

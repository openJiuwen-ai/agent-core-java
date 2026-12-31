---
title: "Tool results entering model context"
author: antonjli
id: S_12_tool-result-guard
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessor.java
  - core/src/main/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHook.java
  - core/src/main/java/com/openjiuwen/core/context/processor/guard/UntrustedContentSanitizer.java
  - core/src/main/java/com/openjiuwen/core/context/processor/guard/UntrustedContentWrapper.java
  - core/src/test/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessorTest.java
  - core/src/test/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHookTest.java
  - core/src/test/java/com/openjiuwen/core/context/processor/guard/UntrustedContentSanitizerTest.java
  - core/src/test/java/com/openjiuwen/core/context/processor/guard/UntrustedContentWrapperTest.java
---

# Tool results entering model context

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessor.java), GitCode, 2026 (code repository).

A tool result can be visible to an application and also enter the model context. The guard acts at the context boundary. A caller can retain the original message while the model receives a guarded copy.

## Configuration and trust

An enabled processor without its required hook fails at construction. A disabled processor without a hook can pass messages through. In the trusted-card hook, explicit tool trust and host allowlisting are both required for the tested pass-through path. A host can withhold trust even when a card sets it.

## What to compare

Check both objects after processing. The guarded copy retains the tool name and call ID, adds guard metadata and wraps untrusted content. Its opening and closing markers share an ID. The original message keeps its content and metadata. Test ordinary text separately from marker-like input so a change to the sanitizer cannot silently corrupt unrelated output.

## Implementation and regression checks

[`ToolResultGuardProcessor`](../../../../core/src/main/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessor.java) · [`TrustedCardToolResultGuardHook`](../../../../core/src/main/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHook.java) · [`UntrustedContentSanitizer`](../../../../core/src/main/java/com/openjiuwen/core/context/processor/guard/UntrustedContentSanitizer.java) · [`UntrustedContentWrapper`](../../../../core/src/main/java/com/openjiuwen/core/context/processor/guard/UntrustedContentWrapper.java)

- [`ToolResultGuardProcessorTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessorTest.java) · `constructor_enabledWithoutHook_throwsFailFast`
- [`ToolResultGuardProcessorTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessorTest.java) · `triggerAddMessages_disabledWithoutHook_passesThrough`
- [`ToolResultGuardProcessorTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/ToolResultGuardProcessorTest.java) · `onAddMessages_guardedContentReplacesOriginalWithMetadataCopy`
- [`TrustedCardToolResultGuardHookTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHookTest.java) · `guard_cardTrueAndAllowlisted_passesThrough`
- [`TrustedCardToolResultGuardHookTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHookTest.java) · `guard_cardTrueNotAllowlisted_hostVetoesApplication`
- [`TrustedCardToolResultGuardHookTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/TrustedCardToolResultGuardHookTest.java) · `guard_cardUndeclared_allowlistHasNoPardonPower`
- [`UntrustedContentSanitizerTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/UntrustedContentSanitizerTest.java) · `sanitize_plainBusinessText_staysByteIdentical`
- [`UntrustedContentWrapperTest`](../../../../core/src/test/java/com/openjiuwen/core/context/processor/guard/UntrustedContentWrapperTest.java) · `wrap_startAndEndShareSameId`

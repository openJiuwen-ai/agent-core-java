---
title: Timeout layers in DeepAgent YAML
author: antonjli
id: F_20261130_model-timeouts
type: F
modules:
- harness
commit: 8bcec8c7ad1e60bff842369acbc3354d80906b01
files:
- core/src/main/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutResolver.java
- core/src/main/java/com/openjiuwen/core/foundation/llm/schema/ModelClientConfig.java
- core/src/main/java/com/openjiuwen/core/foundation/llm/classification/ModelCallRetryPolicy.java
- core/src/main/java/com/openjiuwen/harness/schema/config/ModelConfigMapper.java
- core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java
---

# Timeout layers in DeepAgent YAML

> Change · openJiuwen contributors, [8bcec8c7a](https://gitcode.com/openJiuwen/agent-core-java/commit/8bcec8c7ad1e60bff842369acbc3354d80906b01), GitCode, 2026-11-30 (code repository).

A YAML-backed agent can configure the connection and streaming idle limits separately. The mapping also has to preserve whether the legacy timeout was supplied explicitly.

## Caller-visible check

Load a config with distinct values through [`DeepAgentsFactory`](../../../../core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java). Confirm the effective fields after [`ModelConfigMapper`](../../../../core/src/main/java/com/openjiuwen/harness/schema/config/ModelConfigMapper.java) has converted the backend section. Load a second config with the fields omitted to exercise the JVM fallbacks. Keep call retries separate when interpreting elapsed time.

## Current contract and tests

[Model timeout precedence and retry settings](../../specs/core_runtime/S_11_model-timeouts.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)

---
title: "Optimization pipeline selection"
author: antonjli
id: S_01_pipeline-selection
type: S
modules:
  - auto-harness
files:
  - core/src/main/java/com/openjiuwen/auto_harness/orchestrator/AutoHarnessOrchestrator.java
  - core/src/main/java/com/openjiuwen/auto_harness/stages/SelectPipelineStage.java
  - core/src/main/java/com/openjiuwen/auto_harness/infra/PipelineSelector.java
  - core/src/test/java/com/openjiuwen/auto_harness/orchestrator/AutoHarnessOrchestratorTest.java
  - core/src/test/java/com/openjiuwen/unit_tests/auto_harness/stages/TestSelectPipeline.java
---

# Optimization pipeline selection

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/auto_harness/orchestrator/AutoHarnessOrchestrator.java), GitCode, 2026 (code repository).

`AutoHarnessOrchestrator` establishes workspace state, artifacts and a registry of pipelines. A selection stage can produce a selection artifact directly or build input for a streaming selector.

## Selection precedence

1. Normalize the configured preference and check it against the available names. A recognized explicit preference takes priority.
2. For automatic selection, inspect the task and goal signals. A signaled pipeline must also be available.
3. For the generic task in the no-model fixture the default is the meta pipeline. An explicit extended preference changes that result.

For the streaming path, capture the query sent to the supplied selection agent and consume the returned iterator. This tests request assembly without depending on an external model or an optimization run.

## Implementation and regression checks

[`AutoHarnessOrchestrator`](../../../../core/src/main/java/com/openjiuwen/auto_harness/orchestrator/AutoHarnessOrchestrator.java) · [`SelectPipelineStage`](../../../../core/src/main/java/com/openjiuwen/auto_harness/stages/SelectPipelineStage.java) · [`PipelineSelector`](../../../../core/src/main/java/com/openjiuwen/auto_harness/infra/PipelineSelector.java)

- [`AutoHarnessOrchestratorTest`](../../../../core/src/test/java/com/openjiuwen/auto_harness/orchestrator/AutoHarnessOrchestratorTest.java) · `constructorInitializesRuntimeArtifactsAndDefaultPipelines`
- [`TestSelectPipeline`](../../../../core/src/test/java/com/openjiuwen/unit_tests/auto_harness/stages/TestSelectPipeline.java) · `testExplicitTaskPipelineWins`
- [`TestSelectPipeline`](../../../../core/src/test/java/com/openjiuwen/unit_tests/auto_harness/stages/TestSelectPipeline.java) · `testNoModelDefaultsToMetaPipeline`
- [`TestSelectPipeline`](../../../../core/src/test/java/com/openjiuwen/unit_tests/auto_harness/stages/TestSelectPipeline.java) · `testRunSelectPipelineStreamBuildsQuery`

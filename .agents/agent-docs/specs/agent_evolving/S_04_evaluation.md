---
title: "Case ordering and model evaluation failures"
author: antonjli
id: S_04_evaluation
type: S
modules:
  - agent-evolving
files:
  - core/src/main/java/com/openjiuwen/agentevolving/evaluator/BaseEvaluator.java
  - core/src/main/java/com/openjiuwen/agentevolving/evaluator/DefaultEvaluator.java
  - core/src/main/java/com/openjiuwen/agentevolving/evaluator/MetricEvaluator.java
  - core/src/test/java/com/openjiuwen/agentevolving/evaluator/EvaluatorTest.java
---

# Case ordering and model evaluation failures

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentevolving/evaluator/BaseEvaluator.java), GitCode, 2026 (code repository).

An evaluation associates each case with a prediction, a score and supporting details. `BaseEvaluator` submits cases in input order and collects their futures in that order. A length mismatch is a validation failure before useful scores can be produced.

## Distinguish two zero scores

In the parse-retry fixture, the first response cannot be parsed. A second model response yields a score of zero with the reason `mismatch`. In the invocation failure fixture, zero carries a model error reason. Counting both as incorrect predictions would collapse two different outcomes.

When evaluating with multiple metrics, inspect the individual metric values as well as their aggregate. A scalar metric and a structured metric can both contribute to a single case.

## Implementation and regression checks

[`BaseEvaluator`](../../../../core/src/main/java/com/openjiuwen/agentevolving/evaluator/BaseEvaluator.java) · [`DefaultEvaluator`](../../../../core/src/main/java/com/openjiuwen/agentevolving/evaluator/DefaultEvaluator.java) · [`MetricEvaluator`](../../../../core/src/main/java/com/openjiuwen/agentevolving/evaluator/MetricEvaluator.java)

- [`EvaluatorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/evaluator/EvaluatorTest.java) · `batchEvaluateRejectsLengthMismatchWithPythonStatusCode`
- [`EvaluatorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/evaluator/EvaluatorTest.java) · `batchEvaluateProcessesAllCases`
- [`EvaluatorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/evaluator/EvaluatorTest.java) · `defaultEvaluatorRetriesWhenInitialResponseCannotBeParsed`
- [`EvaluatorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/evaluator/EvaluatorTest.java) · `defaultEvaluatorReturnsModelErrorReasonWhenInvokeFails`
- [`EvaluatorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/evaluator/EvaluatorTest.java) · `metricEvaluatorAggregatesScalarAndDictMetricOutputs`

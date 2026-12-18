---
title: "Permission checks and effective rules"
author: antonjli
id: S_08_security-engine
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/security/PermissionEngine.java
  - core/src/test/java/com/openjiuwen/harness/security/PermissionEngineTest.java
---

# Permission checks and effective rules

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/security/PermissionEngine.java), GitCode, 2026 (code repository).

The high-level check and direct policy evaluation answer different questions. The first considers whether the permission system is active in this context. The second can expose the effective rule after additional constraints.

## Decision boundaries

- A disabled system returns `ALLOW` with a disabled reason. An inactive context can also allow a request and gives a distinct reason.
- In the shell operator fixture, direct evaluation tightens a baseline allow to `ASK`. The matched rule retains the tool policy.
- In the file fixture, an external directory tightens the policy to `ASK`. The rule description includes the external directory constraint.

Assert the decision and its reason together. These tests cover policy evaluation. The operation's actual filesystem scope is configured separately during [DeepAgent construction and resource ownership](S_01_public-api-and-construction.md).

## Implementation and regression checks

[`PermissionEngine`](../../../../core/src/main/java/com/openjiuwen/harness/security/PermissionEngine.java)

- [`PermissionEngineTest`](../../../../core/src/test/java/com/openjiuwen/harness/security/PermissionEngineTest.java) · `disabledPermissionSystemAllowsTool`
- [`PermissionEngineTest`](../../../../core/src/test/java/com/openjiuwen/harness/security/PermissionEngineTest.java) · `inactivePermissionChecksShortCircuitToAllow`
- [`PermissionEngineTest`](../../../../core/src/test/java/com/openjiuwen/harness/security/PermissionEngineTest.java) · `shellOperatorsEscalateAllowDecisionDuringDirectEvaluation`
- [`PermissionEngineTest`](../../../../core/src/test/java/com/openjiuwen/harness/security/PermissionEngineTest.java) · `externalDirectoryConstraintTightensBaselinePermission`

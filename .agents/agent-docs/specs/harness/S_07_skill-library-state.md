---
title: "Skill discovery and refresh"
author: antonjli
id: S_07_skill-library-state
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/rails/skills/SkillUseRail.java
  - core/src/test/java/com/openjiuwen/harness/rails/SkillUseRailHotReloadTest.java
---

# Skill discovery and refresh

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/rails/skills/SkillUseRail.java), GitCode, 2026 (code repository).

`SkillUseRail` maintains skill metadata over configured directories. A long-lived agent can see the library change between invocations.

## Refresh decisions

| Condition | What to check |
| --- | --- |
| Cache enabled and the signature is unchanged | The rail can skip a full refresh. |
| A new skill appears or an old one is removed | The next refresh changes the visible set without restarting the agent. |
| A malformed skill sits next to a valid skill | The valid entry stays available. |
| Cache disabled | A refresh reads the library again even if the previous signature matches. |

Exercise transitions in the same temporary directory on one rail instance. Reconstructing the rail before every assertion loses the cached state that makes deletion and unchanged-input cases interesting.

## Implementation and regression checks

[`SkillUseRail`](../../../../core/src/main/java/com/openjiuwen/harness/rails/skills/SkillUseRail.java)

- [`SkillUseRailHotReloadTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/SkillUseRailHotReloadTest.java) · `testSignatureSkipsRefreshWhenUnchanged`
- [`SkillUseRailHotReloadTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/SkillUseRailHotReloadTest.java) · `testNewSkillDetectedWithoutRestart`
- [`SkillUseRailHotReloadTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/SkillUseRailHotReloadTest.java) · `testDeletedSkillRemovedWithoutRestart`
- [`SkillUseRailHotReloadTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/SkillUseRailHotReloadTest.java) · `testCorruptSkillFileDoesNotAffectOthers`
- [`SkillUseRailHotReloadTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/SkillUseRailHotReloadTest.java) · `testEnableCacheFalseForcesFullRefresh`

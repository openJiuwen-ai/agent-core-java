---
title: "Builder registration and generated skill paths"
author: antonjli
id: S_01_builder-and-skill-output
type: S
modules:
  - dev-tools
files:
  - core/src/main/java/com/openjiuwen/dev_tools/agent_builder/builders/AgentBuilderFactory.java
  - core/src/main/java/com/openjiuwen/dev_tools/skill_creator/SkillCreator.java
  - core/src/test/java/com/openjiuwen/dev_tools/agent_builder/builders/AgentBuilderFactoryTest.java
  - core/src/test/java/com/openjiuwen/dev_tools/skill_creator/SkillCreatorSecurityTest.java
---

# Builder registration and generated skill paths

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/dev_tools/agent_builder/builders/AgentBuilderFactory.java), GitCode, 2026 (code repository).

Developer tools expose two independent extension points. An application can substitute an agent builder. A skill author can choose where generated files go within an allowed root.

## Builder dispatch

`AgentBuilderFactory.create` installs default builders lazily and selects a class by agent type. In the language model builder fixture the supplied model and history manager reach the returned instance. Registering a replacement for a type changes subsequent dispatch. Restore the registry after exercising an override.

## Skill output

`SkillCreator.resolveSafeOutputDirectory` creates and resolves a child such as `generated/skill` under the allowed root. Test a traversal path and a symbolic link leading outside the root. Both must fail. A purely textual prefix comparison would accept some paths that resolve elsewhere.

## Implementation and regression checks

[`AgentBuilderFactory`](../../../../core/src/main/java/com/openjiuwen/dev_tools/agent_builder/builders/AgentBuilderFactory.java) · [`SkillCreator`](../../../../core/src/main/java/com/openjiuwen/dev_tools/skill_creator/SkillCreator.java)

- [`AgentBuilderFactoryTest`](../../../../core/src/test/java/com/openjiuwen/dev_tools/agent_builder/builders/AgentBuilderFactoryTest.java) · `createLazilyRegistersDefaultBuildersAndInstantiatesByAgentType`
- [`AgentBuilderFactoryTest`](../../../../core/src/test/java/com/openjiuwen/dev_tools/agent_builder/builders/AgentBuilderFactoryTest.java) · `registerOverwritesExistingBuilderClass`
- [`SkillCreatorSecurityTest`](../../../../core/src/test/java/com/openjiuwen/dev_tools/skill_creator/SkillCreatorSecurityTest.java) · `resolvesOutputOnlyWithinAllowedRoot`
- [`SkillCreatorSecurityTest`](../../../../core/src/test/java/com/openjiuwen/dev_tools/skill_creator/SkillCreatorSecurityTest.java) · `rejectsOutputThroughSymbolicLink`

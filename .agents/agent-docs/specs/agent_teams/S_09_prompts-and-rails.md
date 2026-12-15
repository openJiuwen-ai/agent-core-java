---
title: "Role-aware team prompts"
author: antonjli
id: S_09_prompts-and-rails
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/agent/TeamRail.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/TeamRailCompatibilityTest.java
---

# Role-aware team prompts

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/agent/TeamRail.java), GitCode, 2026 (code repository).

A team rail supplies role-dependent prompt sections to the model. The agent's configured role and the live backend roster are separate inputs to prompt assembly.

## Section ownership

The role, persona and any extra static sections form the teammate's static set. A leader can receive additional workflow and lifecycle guidance. Human-participant instructions depend on the role and the configured participation mode.

The current member is excluded when listing peers. Team information can expose the workspace independently of the roster. A prompt rendered at startup cannot be used as the authoritative list of members after a spawn or recovery.

## Review example

Compare the same team from a leader and a teammate account. Check the actual section set, the visible human participants and the absence of the reader from its peer list. Then add a member and inspect the next model request. This catches stale dynamic sections even when the static wording is correct.

## Implementation and regression checks

[`TeamRail`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamRail.java) · [`TeamAgent`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java) · [`TeamBackend`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java)

- [`TeamRailCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/TeamRailCompatibilityTest.java) · `teammateShouldOnlyReceiveRolePersonaAndExtraStaticSections`
- [`TeamRailCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/TeamRailCompatibilityTest.java) · `teamBackendListMembersShouldExcludeCurrentMemberLikePythonTeamBackend`
- [`TeamRailCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/TeamRailCompatibilityTest.java) · `hittSectionShouldFollowPythonRoleSpecificHumanAgentPromptShape`

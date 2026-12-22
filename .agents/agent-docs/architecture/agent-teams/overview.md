# Leader and teammate runtime

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Start with the [minimal Java team](../../../../examples/agent_teams/minimal_team_demo/src/main/java/examples/agent_teams/minimal_team_demo/MinimalTeamDemo.java) or the [team guide](../../../../.claude/skills/agent-team-guide/SKILL.md). The public declaration, the live runtime and the stored roster answer different questions.

| Layer | Java entry | Question |
| --- | --- | --- |
| Declaration | [`LeaderTeammateAgentTeam`](../../../../core/src/main/java/com/openjiuwen/agentteams/LeaderTeammateAgentTeam.java) and [`TeamAgentSpec`](../../../../core/src/main/java/com/openjiuwen/agentteams/schema/blueprint/TeamAgentSpec.java) | Which members, models and transport settings are requested? |
| Assembly | [`TeamFactory`](../../../../core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java) and [`TeamAgent`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java) | Which agent instance carries the leader or teammate role? |
| Coordination | [`CoordinationManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java) and [`TeamBackend`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java) | Who receives messages and where are tasks and members recorded? |
| Runner | [`TeamRuntimeManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManager.java) | Which session currently holds the team name? |

A roster entry can exist before the teammate starts. Use the [member and execution states](../../specs/agent_teams/S_12_schema-data-models.md) to tell availability from progress. Inspect the [monitor and trace](../../specs/agent_teams/S_14_monitor-and-observability.md) when the two views appear inconsistent.

Continue to the [activation diagram](architecture.md), [worker lifecycle](../../specs/agent_teams/S_05_member-spawn-and-stream.md) or [transport ownership](../../specs/agent_teams/S_10_messager-transport.md).

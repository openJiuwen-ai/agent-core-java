# AgentTeams 使用指南

AgentTeams 是一个多智能体协作框架，通过 Leader（负责人）和 Teammates（队友）的协同工作完成复杂任务。

## 核心概念

### Leader（负责人）
- 负责任务分解、分配和协调
- 管理团队成员的生命周期
- 处理用户输入并分配给合适的队友

### Teammate（队友）
- 执行特定领域的任务
- 通过消息系统与 Leader 通信
- 可以独立运行在单独的进程中

### 架构组件
- **Transport（传输层）**: 负责智能体间消息传递（支持 `inprocess`/本地线程、`pyzmq`/跨进程通信）
- **Storage（存储层）**: 持久化团队状态、任务列表和消息（支持 `sqlite`、`postgresql`、`mysql`、`memory`）
- **TeamMonitor（监控）**: 查询团队的成员状态、任务和消息

## 快速开始

下面的代码摘自示例类 `MinimalTeamDemo`，该类位于 Maven 工程 `examples/agent_teams/minimal_team_demo/` 中，工程依赖的是 Maven 中央仓库上的 `com.openjiuwen:agent-core-java:0.1.18`。团队由 `team_leader` 和 `researcher` 两个成员组成，全部在当前进程内运行：第一轮把问题分派给 `researcher`，`researcher` 的回答通过 `send_message` 写入团队存储；等 `team_leader` 空闲后，第二轮让它转述这条回答。运行示例需要 JDK 17 或更高版本、Maven 3.9+，以及一个可以访问的 OpenAI 兼容大模型服务。

```java
import com.openjiuwen.agentteams.LeaderTeammateAgentTeam;
import com.openjiuwen.agentteams.monitor.MemberInfo;
import com.openjiuwen.agentteams.monitor.MessageInfo;
import com.openjiuwen.agentteams.monitor.TeamMonitor;
import com.openjiuwen.agentteams.schema.blueprint.TeamAgentSpec;
import com.openjiuwen.agentteams.schema.team.ModelPoolEntry;
import com.openjiuwen.agentteams.schema.team.TeamMemberSpec;
import com.openjiuwen.agentteams.schema.team.TeamRole;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.stream.OutputSchema;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
```

`TeamAgentSpec` 描述一个团队：成员、模型池和运行方式。成员用 `TeamMemberSpec` 描述，`role` 为 `LEADER` 的成员是 Leader，`description` 写进成员的提示词，用来约定成员的职责；Leader 和 Teammate 共用 `modelPool` 里的大模型配置，`apiBaseUrl` 是 OpenAI 兼容接口的地址，以 `/v1` 结尾。

```java
private static TeamAgentSpec createTeamSpec() {
    return TeamAgentSpec.builder()
            .name("demo_team")
            .description("最小团队示例：由 team_leader 分派问题，researcher 调研后汇报")
            .lifecycle("persistent")
            .teamMode("predefined")
            .spawnMode("inprocess")
            .storage("memory")
            .language("cn")
            .members(List.of(
                    TeamMemberSpec.builder().name(LEADER).role(TeamRole.LEADER)
                            .description("项目管理专家，负责拆解任务、分派给队友并汇总结果").build(),
                    TeamMemberSpec.builder().name(RESEARCHER).role(TeamRole.MEMBER)
                            .description("调研员，负责解答概念性问题。不需要读写文件或执行命令，"
                                    + "收到问题后直接用 send_message 把答案发给 team_leader").build()))
            .modelPool(List.of(ModelPoolEntry.builder()
                    .provider("openai")
                    .modelName(requireEnv("OPENJIUWEN_MODEL_NAME"))
                    .apiKey(requireEnv("OPENJIUWEN_API_KEY"))
                    .apiBaseUrl(requireEnv("OPENJIUWEN_API_BASE"))
                    .build()))
            .build();
}
```

> **说明**
> `teamMode("predefined")` 表示只用 `members` 里列出的成员，Leader 不再动态创建成员；`spawnMode("inprocess")` 让成员运行在当前进程内；`storage("memory")` 让团队状态只保存在内存里。

```java
public static void main(String[] args) throws InterruptedException {
    LeaderTeammateAgentTeam team = LeaderTeammateAgentTeam.fromSpec(createTeamSpec());
    Runner.start();
    try {
        // 第一轮只分派：流在 team_leader 本轮结束时关闭，这时 researcher 通常还没回复
        printStream(team.stream(Map.of("query", "请让 researcher 用两句话说明什么是多智能体协作，"
                + "并让它把回答用 send_message 汇报给你。把任务分派出去即可，不用等它回复。"), SESSION));

        // researcher 的回复只进团队存储，用 TeamMonitor 轮询（团队存储在第一次 stream() 时才创建）
        TeamMonitor monitor = TeamMonitor.createMonitor(team.agent());
        List<MessageInfo> replies = waitForReply(monitor);
        if (replies.isEmpty()) {
            System.out.println("等待 " + WAIT_SECONDS + " 秒仍未收到 " + RESEARCHER + " 的回复，退出。");
            return;
        }
        System.out.println("[" + RESEARCHER + "] " + replies.get(replies.size() - 1).getContent());

        // team_leader 收到回复后会自己处理一轮（输出不进任何流），等它空闲再发起下一轮
        waitUntilIdle(monitor);
        printStream(team.stream(Map.of("query",
                RESEARCHER + " 刚才发给你的回答是什么？请把它那两句话原样转述给我。"), SESSION));
    } finally {
        team.destroyTeam(true);
        Runner.stop();
    }
}
```

> **说明**
> 一次 `stream(...)` 只覆盖 `team_leader` 当前这一轮，流在它本轮结束时关闭，`researcher` 的输出不进这个流，它的回答要过一会儿才通过 `send_message` 写入团队存储。所以第一轮只分派问题，流结束后用 `TeamMonitor` 轮询团队存储读取回复；团队存储在第一次 `stream(...)` 时才创建，`TeamMonitor.createMonitor(...)` 要放在它之后。`team_leader` 收到回复后会自己再处理一轮，这一轮的输出不进任何流，示例等它的状态变回 `ready` 后再发起第二轮。`lifecycle("persistent")` 让 `team_leader` 本轮结束后不关闭成员，`temporary` 时它会在本轮结束时关闭全部成员并解散团队。

```java
private static void printStream(Iterator<Object> stream) {
    StringBuilder answer = new StringBuilder();
    while (stream.hasNext()) {
        OutputSchema chunk = (OutputSchema) stream.next();
        if (!(chunk.getPayload() instanceof Map<?, ?> payload)) {
            continue;
        }
        if ("tool_call".equals(String.valueOf(chunk.getType()))) {
            System.out.println("[" + LEADER + "] 调用工具 " + payload.get("tool_name")
                    + "，参数：" + truncate(String.valueOf(payload.get("arguments"))));
        } else if ("llm_output".equals(String.valueOf(chunk.getType())) && payload.get("content") != null) {
            answer.append(payload.get("content"));
        }
    }
    System.out.println("[" + LEADER + "] 最终回答：" + answer);
}
```

> **说明**
> `stream(...)` 返回 `Iterator<Object>`，每个元素是一个 `OutputSchema`，`getType()` 是片段类型，取值见[流式执行（推荐）](#流式执行推荐)。`payload` 不都是 `Map`（`controller_output` 片段的 `payload` 是框架内部对象），取字段前先判断类型。

```java
private static List<MessageInfo> waitForReply(TeamMonitor monitor) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000;
    while (System.currentTimeMillis() < deadline) {
        List<MessageInfo> replies = monitor.getMessages(LEADER, RESEARCHER);
        if (!replies.isEmpty()) {
            return replies;
        }
        Thread.sleep(1000);
    }
    return List.of();
}

/**
 * 等 team_leader 连续两次轮询都处于 ready 状态。
 *
 * @param monitor 团队监控
 * @throws InterruptedException 等待过程中被中断
 */
private static void waitUntilIdle(TeamMonitor monitor) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 60_000;
    int idleCount = 0;
    while (idleCount < 2 && System.currentTimeMillis() < deadline) {
        MemberInfo leader = monitor.getMember(LEADER);
        idleCount = leader != null && "ready".equals(leader.getStatus()) ? idleCount + 1 : 0;
        Thread.sleep(1000);
    }
}
```

运行示例前需要设置以下环境变量：

| 环境变量 | 含义 |
|------|------|
| `OPENJIUWEN_API_BASE` | OpenAI 兼容接口的地址，以 `/v1` 结尾，不要拼上 `/chat/completions` |
| `OPENJIUWEN_API_KEY` | 访问模型服务的 API Key |
| `OPENJIUWEN_MODEL_NAME` | 模型名称 |

> **说明**
> Linux、macOS 下执行`export OPENJIUWEN_API_BASE=...`设置环境变量，Windows CMD 下执行`set OPENJIUWEN_API_BASE=...`；在 IDE 中运行时，将这三个变量添加到运行配置中。变量未设置时，`requireEnv()`抛出`IllegalStateException`并提示缺少的变量名。

设置环境变量后，在该目录下执行`mvn -q compile exec:java`运行示例（首次运行需要联网下载依赖），完整跑完约 2 分钟；也可以在IDE中直接运行`MinimalTeamDemo`的`main`方法。

在自己的工程中用命令行运行时，需在 `pom.xml` 中配置 exec-maven-plugin 的 `mainClass`，或执行`mvn -q compile exec:java -Dexec.mainClass=<主类全名>`；JDK 17 下还需将 `project.build.sourceEncoding` 设为 `UTF-8`。

最终输出结果为：

```
[team_leader] 调用工具 list_members，参数：{}
[team_leader] 调用工具 create_task，参数：{"tasks":[{"title": "用两句话说明什么是多智能体协作", "content": "请用两句话（严格两句话，不要更多）说明什么是多智能体协作。\n\n要求：\n1. 语言简洁准确，面向不熟悉该领域的读者。\n2. 回答完成…
[team_leader] 调用工具 send_message，参数：{"to":"researcher","content":"你好，有一个新任务已分派给你（task_id: cad20bc0-9768-4991-be54-461513d808c8）：\n\n「用两句话说明什么是多智能体协作」\n\n要点：…
[team_leader] 最终回答：我先看一下当前是否已有团队。团队里已有 `researcher` 成员，我直接给它分派任务。任务已分派完毕，未等待回复。

**执行情况：**
- 团队已存在，成员 `researcher`（状态 unstarted）
- 已创建任务 `cad20bc0-9768-4991-be54-461513d808c8`，标题「用两句话说明什么是多智能体协作」，assignee 指定为 `researcher`
- 已通过 `send_message` 通知 researcher，说明任务要点：严格两句话、完成后用 `send_message` 把原文汇报给 leader

按你的要求，这里就停在“分派出去”这一步，没有阻塞等待它的回复。它后续的汇报会进入团队消息流；需要我之后帮你查看或汇总的话，告诉我即可。
[researcher] 多智能体协作是指由多个具有独立目标和能力的智能体，通过相互通信、任务分工与信息共享，共同完成单个智能体难以完成的复杂任务的过程。它借助协商、协调与合作机制，让各智能体在动态环境中优势互补、并行行动，从而提升整体效率与可靠性。
[team_leader] 最终回答：researcher 在 2026-12-01 12:20:59 发来的消息原文如下（原样转述，未作改动）：

> 多智能体协作是指由多个具有独立目标和能力的智能体，通过相互通信、任务分工与信息共享，共同完成单个智能体难以完成的复杂任务的过程。它借助协商、协调与合作机制，让各智能体在动态环境中优势互补、并行行动，从而提升整体效率与可靠性。

消息标识：`message_id=c147021e-bf9d-4d75-9a7f-d2286a0e837c`，来自 researcher。以上即为完整内容，无其他文字。
```

> **说明**
> 运行时输出的`SLF4J(W)`信息为日志提示，不影响结果。前 3 行是 `team_leader` 第一轮调用的工具，第 4 行起是它第一轮的最终回答，`[researcher]` 开头的行是 `researcher` 的回复，最后是 `team_leader` 第二轮的转述。回答内容随模型而不同，任务 ID、消息 ID 每次运行都不一样；工具参数超过 120 个字符时截断显示，Teammate 调用的工具不打印。

### 存储配置（SQLite / PostgreSQL）

```java
// SQLite（本地文件）
TeamAgentSpec sqlite = TeamAgentSpec.builder().name("demo_team")
        .storage("sqlite").connectionString("./team_data/team.db").build();

// PostgreSQL（推荐分布式部署）
TeamAgentSpec postgresql = TeamAgentSpec.builder().name("demo_team")
        .storage("postgresql").connectionString("postgresql://user:password@host:5432/agent_team").build();
```

说明：
- `storage(...)` 可取 `sqlite`、`postgresql`、`mysql`、`memory`，连接串都用 `connectionString(...)` 指定，快速开始的示例用的是 `memory`；
- `sqlite` 的 `connectionString` 是文件路径，不指定时用内存数据库；`postgresql`、`mysql` 的 `connectionString` 不能为空；
- 运行前需确保 PostgreSQL 服务已启动且可访问；
- MySQL 的 JDBC 驱动不在 `agent-core-java` 的依赖里，使用 `mysql` 时需在自己的工程中添加。

## 配置详解

`TeamAgentSpec` 的主要配置项说明：

| 配置项 | 说明 | 缺省值 |
|--------|------|--------|
| `name` | 团队名称，必填 | 无 |
| `description` | 团队描述 | `""` |
| `members` | 成员列表，元素为 `TeamMemberSpec`；没有 `LEADER` 角色的成员时自动补一个名为 `team_leader` 的 Leader | 空列表 |
| `modelPool` | 模型池，元素为 `ModelPoolEntry`（`provider`、`modelName`、`apiKey`、`apiBaseUrl`） | 空列表 |
| `modelPoolStrategy` | 成员从模型池选取模型的策略 | `"round_robin"` |
| `lifecycle` | `temporary`（临时）或 `persistent`（持久），区别见快速开始的说明 | `"temporary"` |
| `teammateMode` | `build_mode`（成员领取任务后直接执行并完成）或 `plan_mode`（成员先提交计划，Leader 审批后才能执行） | `"build_mode"` |
| `teamMode` | `default`（Leader 运行时用 `spawn_member` 创建成员）、`predefined`（只用 `members` 里的成员）或 `hybrid`（两者结合） | `"default"` |
| `spawnMode` | `inprocess`/本地线程（同进程）或 `process`（子进程） | `"process"` |
| `transport` | 传输层，取值 `inprocess`、`pyzmq`；不指定时取 `transportConfig` 的后端，`spawnMode` 为 `inprocess` 时为 `inprocess` | `null` |
| `storage` | 存储层，取值 `sqlite`、`postgresql`、`mysql`、`memory` | `"sqlite"` |
| `connectionString` | `sqlite`、`postgresql`、`mysql` 的连接串 | `null` |
| `language` | 提示词语言，`cn` 或 `en` | 运行时按 `cn` 处理 |

`TeamMemberSpec` 的配置项：`name`（成员名，团队内唯一；Teammate 不能取 `team_leader`、`human_agent`、`user`）、`role`（`LEADER`、`MEMBER` 或 `HUMAN_AGENT`，缺省 `MEMBER`）、`description`（成员职责，写进成员的提示词）。

`LeaderTeammateAgentTeam.builder()` 是另一种装配方式：`lifecycle`、`teammateMode`、`teamMode`、`spawnMode`、`storage` 等方法与上表同名，团队名用 `teamName` 设置，Leader 用 `leaderMemberName`、`leaderDisplayName`、`leaderPersona` 设置，Teammate 用 `addPredefinedMember` 添加，`build()` 返回团队对象。其余配置（`transportConfig`、HUMAN 成员等）详见 [AgentTeams 团队装配与运行](../多智能体/AgentTeams.md)。

## 执行模式

### 流式执行（推荐）

`stream(inputs, session)` 返回 `Iterator<Object>`，每个元素是一个 `OutputSchema`，`getType()` 是片段类型：

| 类型 | 说明 |
|------|------|
| `llm_reasoning` | Leader 的推理过程，`payload.content` 是文本片段 |
| `llm_output` | Leader 的输出，`payload.content` 是文本片段，`payload.tool_calls` 是模型发起的工具调用 |
| `tool_call` | Leader 开始调用工具，`payload` 含 `tool_call_id`、`tool_name`、`arguments` |
| `tool_output` | 工具返回，`payload` 含 `tool_call_id`、`tool_name`、`status`、`result` |
| `answer` | 本轮的最终结果，`payload.output` 是回答 |
| `llm_usage` | token 用量 |
| `controller_output` | 控制器的内部状态 |

> **说明**
> 流里只有 Leader 的片段，Teammate 的输出不进这个流；流在 Leader 本轮结束时关闭。

### 交互模式

```java
// 发送后续输入：Leader 运行中则插入当前轮次，否则作为下一轮的输入；不返回输出
team.interact("补充指令");

// 消息以 @成员名 开头时直接投递给该队友；返回投递结果，route 为 direct 或 leader
Map<String, Object> result = team.dispatchTask("@researcher 请专注处理数据分析部分");

// 广播给全部成员，返回消息 ID
String messageId = team.broadcast("请大家检查自己负责的任务状态");
```

`@member_name message` 语法会将消息直接路由到目标队友，绕过 leader 的 agent 逻辑。发送者在消息表中记录为 `"user"`。`interact(...)`、`dispatchTask(...)`、`broadcast(...)` 都只投递消息，需要处理输出时调用 `stream(...)`。

## 恢复与持久化

持久团队（`lifecycle` 为 `persistent`）的状态由 session checkpoint 与团队存储共同承载。经 `Runner` 运行的团队按团队名注册在 `Runner` 里，之后的轮次只需传入团队名和 session，`Runner` 按下表处理：

| 场景 | Runner 的处理 |
|---|---|
| 团队未注册 | `create`：由传入的 `TeamAgentSpec` 或 `TeamAgent` 创建团队 |
| 已注册，上一轮已结束，session 相同 | `resume_from_pause`：复用原来的 Leader 和 Teammate |
| 已注册，上一轮已结束，session 不同 | `rebuild_for_session`：停掉原来的运行时，按传入的 `TeamAgentSpec` 或团队对象重建 |
| 上一轮的流还没结束 | 抛出 `IllegalStateException`（`Agent team is already running`） |

```java
// 第一轮：传入 TeamAgentSpec，Runner 按团队名注册团队
Iterator<Object> first = Runner.runAgentTeamStreaming(spec, Map.of("query", "第一个任务"), "demo_session");

// 之后的轮次：传入团队名和 session
Iterator<Object> continued = Runner.runAgentTeamStreaming(
        "demo_team", Map.of("query", "下一个任务"), "demo_session");

// 不再使用时销毁团队
Runner.destroyAgentTeam("demo_team", true);
```

> **说明**
> 一轮结束后，持久团队被暂停并保留在 `Runner` 里，临时团队被停止并注销，下一轮要重新传入 `TeamAgentSpec`。团队暂停期间 Leader 不运行，这段时间队友发来的消息，Leader 在下一轮开始时读不到。需要 Leader 处理队友回复时，按快速开始的写法直接调用 `LeaderTeammateAgentTeam.stream(...)`，不经 `Runner` 注册。

绕过 `Runner` 直接操作团队实例时，可以使用下面的方法：

```java
import com.openjiuwen.agentteams.agent.TeamAgent;
import com.openjiuwen.agentteams.factory.TeamFactory;

// 切换到新的 session，Teammate 在新 session 上重启
team.resumeForNewSession("new_session");

// 重新接上已有的 session，恢复此前在运行的 Teammate
team.recoverForExistingSession("existing_session");

// 重新拉起团队存储里记录的、除 Leader 以外的成员，返回重启成功的成员名
List<String> restarted = team.recoverTeam();

// 导出快照，再用快照恢复出 TeamAgent
Map<String, Object> snapshot = team.snapshot();
TeamAgent restored = TeamFactory.recoverAgentTeam(snapshot);
```

## 健康检查与自动恢复

AgentTeams 内置健康检查机制：

1. Leader 每隔 50 秒检查一次已启动队友的运行状态
2. 检测到队友不健康时自动重启
   - 最多重试 3 次，采用指数退避策略（重试间隔为 2、4 秒）
3. 重启成功后发布 `member_restarted` 事件（`TeamEvent.MEMBER_RESTARTED`），成员状态置为 `RESTARTING`
4. 重启失败后标记队友为 ERROR 状态

## 注意事项

1. **Runner 生命周期**: 直接调用 `LeaderTeammateAgentTeam.stream(...)` 不需要 `Runner.start()`，快速开始的示例没有调用它；经 `Runner.runAgentTeamStreaming(...)` 运行的团队在 `Runner.start()` 和 `Runner.stop()` 之间运行

2. **工作目录与工作空间**: 框架在 `~/.openjiuwen/.agent_teams/<团队名>/` 下创建团队工作空间；Teammate 自带的 Bash、文件读写工具在 JVM 的当前工作目录下执行，应从固定目录运行，并在成员的 `description` 里写明它的职责

3. **日志记录**: 框架日志经 SLF4J 输出，示例工程没有引入日志实现，只有 `SLF4J(W)` 提示；在自己的工程里加入 logback 等日志实现后可以看到团队的运行日志，日志按线程名 `react-agent-stream-<团队名>.<成员名>` 区分成员

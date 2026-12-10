# superagent-demo

Standalone Maven project for the end-to-end Super Agent demo. Depends on
`agent-core-java` from the local Maven repo:

```bash
cd /path/to/agent-core-java
mvn install -DskipTests
```

The Super Agent runtime (`com.openjiuwen.harness.superagent`) is newer than the
last released `agent-core-java`. Point `<agent-core-java.version>` in `pom.xml`
at a build that contains it; while developing against a local core build,
override the version on the command line, for example
`-Dagent-core-java.version=0.1.19-sha.<sha>` (the SHA-qualified version a
local core build installs).

## What it shows

A long-lived Master receives the user's requests and environment triggers and
dispatches every piece of work to a Worker (`dispatch_task`). The Worker
executes the task with its tools and reports back; the Master relays the
result to the user (`reply_user`). Seven scenarios run in turn, each named
after the runtime package it exercises:

| # | Scenario | What it exercises |
|---|---|---|
| 1 | 双层架构 | dispatch → Worker tool execution (`list_workspace_files`) → worker report → Master final reply |
| 2 | 异步工具：后台执行并查询进度 | `exec` with `wait=false` → `task_status` polling → background result delivered to the running Worker → final reply |
| 3 | 异步工具：取消后台任务 | `exec` with `wait=false` (60 s job) → `task_stop` → cancellation reported back |
| 4 | trigger：环境触发驱动 Master | a scheduled-tick `Trigger` from a demo `TriggerSource` passes the deterministic fast path and is routed to the Master |
| 5 | security：Master 只读工具守卫 | the Master runs its own whitelisted `read_file`: DLP redaction of secret-looking text, and the sensitive-path refusal (`SENSITIVE_PATH_BLOCKED`) before any file is opened |
| 6 | sentinel：循环检测与确定性干预 | a looping worker trips the loop-fingerprint detector; the sentinel steers it once (cooldown blocks the repeats) and the worker stops and reports |
| 7 | store：持久化与重启恢复 | the persisted store files are listed, a RUNNING worker record reproduces a post-crash store, and the restarted service reconciles it to STALLED and reports it to the Master |

The background commands run the generated `SlowJob.java` with the JVM that
runs the demo, so the demo needs no shell and behaves the same on every
platform.

## Demo run flow

One process, one run: scenarios 1-6 share a single `SuperAgentService` (one
Master session, one worker pool, one store); scenario 7 closes it, seeds the
store and starts a restarted instance on the same state directory.

```mermaid
flowchart TD
    A["main(args)：scripted 或真实模型"] --> B["DemoWorkspace.create()：<br/>notes 文件 + SlowJob.java + config.txt + secrets/.env"]
    B --> C["Runner.start() + InMemoryCheckpointer + 临时状态目录"]
    C --> D["buildService：sources=DemoTriggerSource，sentinel=快节奏配置"]
    D --> E["service.start()（service A）"]
    E --> S1["场景 1-3：submitUserRequest<br/>双层架构 / 后台执行并查询 / 取消"]
    S1 --> S2["场景 4：先等 Master 空闲（上一回合已结束）<br/>triggerSource.emit(SCHEDULED_TICK)：快路径 ROUTE → Master 直接回复"]
    S2 --> S3["场景 5：Master 自用 read_file<br/>DLP 脱敏 + SENSITIVE_PATH_BLOCKED"]
    S3 --> S4["场景 6：宿主 tickSentinel() 驱动<br/>循环 worker 被 Steer 后停止"]
    S4 --> F["awaitQuiescence：等最后一条回复所在的回合结束<br/>service A.close()：全部 worker 落盘为终态"]
    F --> G["seedCrashedWorker()：经公开 store API 播入 RUNNING 快照复现崩溃落盘"]
    G --> H["buildService + start()（service B，同一状态目录）"]
    H --> I["StateRecovery：RUNNING → STALLED → 报告 → Master 请示重试"]
    I --> J["场景 7 通过；同样等回合结束后 close B；全部场景完成 exit 0，任一失败非零退出"]
```

## Package coverage

Direct: `api` (config, events, SPIs), `runtime` (service lifecycle, master
turns, worker supervision, steering), `tools` (`exec`/`task_status`/
`task_stop`/`worker_report`), `master` (control tools, turn records, execution
guard), `worker` (report channel, outbox, event sink and telemetry carry real
data and the contract is signed on every dispatch; the write-intent registry
only runs its conflict check because demo workers declare no write intent),
`delivery` (dispatcher, channel policy), `prompts` (the shared
Master/Worker prompt sections composed by `DemoPrompts`).

Implicit: `store` (file store written under `dataDir/superagent`, reconciled in
scenario 7), `rails` (`WorkerObservationRail` on every worker), `sentinel`
(configured fast in the demo and driven through `tickSentinel()`), `trigger`
(fast path, dedup, rate limit around the demo trigger), and `thread`
(`ThreadRegistry.isSubscribed` is queried when a trigger is filtered and
`EventFanout` binds and unbinds on worker start and stop; the fan-out that
delivers a trigger straight to a subscribed worker is never run, because
neither the runtime nor the demo creates a subscription).

Not covered: `PolicyEngine`/`ActionPolicy`/`CredentialBroker`/`Taint` have no
runtime consumer yet (the wired security path is the guard's DLP scanner and
sensitive-path check shown in scenario 5). `realtime` is not exercised at all:
the demo has no modality bridge scenario.

## Composition points

The runtime owns the control flow; the demo only fills in the seams a real
application would fill:

| Demo class | Role |
|---|---|
| `SuperAgentDemo` | workspace + runtime setup, builds `SuperAgentService`, drives the seven scenarios |
| `SuperAgentFactoryPort` | the `AgentFactoryPort`: builds both tiers as `DeepAgent`s — the Master is a pure controller plus the guarded `read_file` tool, each Worker gets the demo tool; shows both ways to attach a model (config maps or a model object) |
| `ConsoleHost` | the host transport: `UserDeliveryPort` (user replies), `AgentStreamListener` (live tool-call stream of both tiers) and lifecycle `SuperAgentEvent`s (worker state changes, finished background commands) |
| `DemoTriggerSource` | a `TriggerSource` the scenario fires by hand, showing the sink contract and the trigger record shape |
| `DemoMasterTools` | the whitelisted Master `read_file` tool, deliberately plain so the guard's behaviour stands out |
| `DemoPrompts` | host-owned prompt composition over the shared `SuperAgentPromptTemplates` (`com.openjiuwen.harness.superagent.prompts`): the Master prompt is built at start so it only names the execution tools that really exist, and the demo appends only its guarded `read_file` note and the Worker listing tool |
| `ScriptedModel` | deterministic model so the demo runs offline and reproducibly |
| `DemoWorkspace` | throw-away workspace: note files, `SlowJob.java`, and the security scenario's `config.txt` + `secrets/.env` |
| `WorkspaceTools` | a custom read-only Worker tool built as a `LocalFunction` and registered per worker (unique resource id per registration) |
| `DemoConfigLoader` | `apiconfig.json` loading, same convention as the other examples |

## How the demo plugs into the runtime

Every demo class sits on a real runtime seam; nothing on the host side
re-implements control flow.

```mermaid
flowchart LR
    subgraph DEMO["examples.superagent（宿主侧）"]
        HOST["SuperAgentDemo<br/>驱动 7 个场景"]
        FACT["SuperAgentFactoryPort<br/>两层 DeepAgent + 守卫 read_file<br/>（提示词组合 SuperAgentPromptTemplates）"]
        CH["ConsoleHost<br/>UserDeliveryPort + AgentStreamListener + onLifecycle"]
        TRG["DemoTriggerSource<br/>持有 sink，emit(Trigger)"]
        SM["ScriptedModel / DemoConfigLoader<br/>确定性模型 或 apiconfig 真实模型"]
        TOOLS["DemoMasterTools + WorkspaceTools<br/>白名单只读工具 / Worker 自定义工具"]
    end

    subgraph RUNTIME["com.openjiuwen.harness.superagent"]
        SVC["SuperAgentService<br/>Builder：delivery / channel / streamListener / onLifecycle / workspaceRoot / sources / sentinel"]
        INGRESS["TriggerIngress<br/>确定性快路径"]
        WTOOLS["ScopedTool(exec / task_status / task_stop / worker_report)<br/>逐 Worker 隔离注册"]
        GUARD["MasterExecutionGuard + DlpScanner<br/>白名单 + 预算 + 敏感路径"]
    end

    HOST -- "构造 + 场景驱动" --> SVC
    FACT -- "createMasterAgent / createWorkerAgent / createMasterExecutionTools" --> SVC
    SM -- "master()/worker() 挂模型" --> FACT
    CH -- "满足场景条件的 final 回复完成 ticket" --> HOST
    TRG -- "start(sink) / emit" --> INGRESS
    SVC -- "回调" --> CH
    SVC -- "注册（守卫包装）" --> GUARD
    GUARD -- "包装" --> TOOLS
    SVC -- "注册" --> WTOOLS
```

Tools the runtime registers itself: the Master gets the control tools
(`dispatch_task`, `reply_user`, `ask_user`, `list_workers`, `cancel_worker`,
`send_file_to_user`) plus the guarded execution tools; Workers get `exec` /
`task_status` / `task_stop` / `worker_report`, each scoped per worker.

## Run

```bash
# scripted model: no endpoint, no API key, deterministic
mvn -q -DskipTests compile exec:java -Dexec.args=scripted

# real model from src/main/resources/apiconfig.json
mvn -q -DskipTests compile exec:java

# shaded uber-jar
mvn clean package -DskipTests
java -Dfile.encoding=UTF-8 -jar target/superagent-demo-0.1.0.jar scripted
```

On Windows keep `-Dfile.encoding=UTF-8` so the Chinese narrative is not
garbled. Each scenario prints the request, the tool traffic of both tiers, the
worker lifecycle events and the Master's reply, and the process exits non-zero
if a scenario does not get a reply that satisfies its own condition in time
(90 s scripted, 3 min real model).

API endpoint / key come from `src/main/resources/apiconfig.json` (`API_BASE`,
`API_KEY`, `MODEL_PROVIDER`, `MODEL_NAME`, `LLM_SSL_VERIFY`); override the file
with `-Dopenjiuwen.example.config=/abs/path.json` or
`OPENJIUWEN_API_CONFIG=/abs/path.json`. Scripted mode never reads this file.

Framework logs stay at WARN (`logback.xml`) so the narrative stays readable;
raise the `com.openjiuwen.harness.superagent` logger to INFO to follow the
runtime in detail.

## Scripted dispatch logic

`ScriptedModel` 分发的依据只有对话内容本身（Master 看最后一条 user 消息的标记，
Worker 看首条任务文本的标记），因此同一脚本在 scripted 模式下可重复、在真实
模型模式下由 `DemoPrompts` 引导到相同行为。分支顺序即代码中的判断顺序，内容
标记一律先于事件帧检查，且每个分支带终止模式（已调用 `reply_user` 即结束回合）。

```mermaid
flowchart TD
    subgraph MASTER["ScriptedModel.masterTurn（按最后一条 user 消息内容分发）"]
        MI{"输入内容"}
        MI -- "含 Task was interrupted by a restart" --> MR1["reply_user(final=true)：重启恢复检查，转述原始报告"]
        MI -- "含 定时提醒" --> MR2["reply_user(final=true)：收到定时提醒，不派发"]
        MI -- "[EVENT BATCH 前缀]" --> MR4["reply_user(final=true)：转述 Worker 结果"]
        MI -- "本轮已调用 reply_user" --> MR5["finalText(done)：结束回合（终止模式）"]
        MI -- "本轮已调用 dispatch_task" --> MR6["reply_user(final=false)：已派发，告知用户"]
        MI -- "含 敏感信息检查" --> MR7["read_file config.txt → read_file secrets/.env → 汇总两个结果"]
        MI -- "无标记" --> MR8["dispatch_task(worker-N)：worker_id/task_id 按 Master 会话内累计次数递增"]
    end

    subgraph WORKER["ScriptedModel.workerTurn（按首条任务文本分发）"]
        WI{"任务文本"}
        WI -- "含 task_stop" --> WR1["exec(60s, wait=false) → task_stop → 汇报取消结果"]
        WI -- "含 task_status" --> WR2["exec(3s, wait=false) → 轮询 task_status → 收到 [BACKGROUND RESULT] 后汇报输出"]
        WI -- "含 循环探测" --> WR3["重复 list_workspace_files(notes) → 收到 stalled steering 后停止并汇报提示"]
        WI -- "无标记" --> WR4["list_workspace_files(notes) → 汇报文件清单"]
    end
```

## Notes

- The background result of an async `exec` arrives in the Worker conversation
  as a steering message (`[STEERING] [BACKGROUND RESULT <handle>] ...`),
  injected at the next ReAct loop boundary, so tool-call/ToolMessage pairing is
  preserved; the Worker prompt describes it accordingly.
- Trigger batches reach the Master in the same event-batch framing as worker
  reports; the demo's scripted Master distinguishes them by content.
- Scenario 7 seeds a RUNNING worker record through the public
  `FileSuperAgentStore` API to reproduce what a process crash leaves behind;
  the reconciliation, the STALLED marking and the report to the Master are the
  runtime's own behaviour.
- Before a service is closed, the demo waits until the Master has ended the turn behind the last reply. A turn goes on after it has delivered its final reply, because the model is asked once more for the answer that closes the turn; the time since the last reply alone does not show whether the Master is still busy. `ConsoleHost` therefore counts the Master as idle only when the runtime has reported the end of that turn (`AgentStreamListener.onTurnEnd`) and nothing more has arrived for two seconds.
- `SuperAgentService.stop()` gives a turn that is still running up to its shutdown grace (`shutdownGrace`, 5 s by default) to finish, and only then asks the turn to abort. Before that, closing the service during a running turn ended in `master turn failed` with a `stream output next stream chunk timeout` stack trace: the thread interrupt was reported as a timeout of 600 s.
- Like the other DeepAgent examples, the demo uses an in-memory checkpointer
  and a temporary state directory, so nothing persists between runs.
- Every scenario waits for a reply that satisfies its own condition rather than for the next final reply. The dispatch scenarios (1, 2, 3 and 6) wait for the reply that relays a Worker report, which carries a `proactiveRecId`; the acknowledgement a real model sends right after `dispatch_task` carries none, so it cannot end a scenario early. Scenario 7 accepts either a relay of the recovery report or the Master asking the user how to handle the interrupted task.
- Scenario 4 is the exception: its reply carries nothing that marks it as the answer to a trigger, and a real model answers the reminder without repeating the words of the trigger. The scenario therefore waits until the Master is idle, sends the trigger, and takes the next final reply as the answer. The Master runs one turn at a time, so once it is idle that reply can only come from the turn the trigger starts.
- With a real model the narrative is not step-by-step: the Master may answer several pending reports in one reply, and a Worker report can be relayed while a later scenario is already running. The conditions above keep each scenario tied to its own outcome; the scripted model additionally asserts that the sentinel applied at least one steer.
- A scenario that gets no satisfying reply in time cancels the Workers it left running before the next scenario starts, and waits for the Master to report that cancellation. Such a Worker kept calling the model during the scenarios after it, and its report started a Master turn in the middle of one. Because that report may dispatch a replacement, the pass repeats within the same time limit until no Worker is left.

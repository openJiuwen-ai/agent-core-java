# subagent_runtime 详细技术设计（agent-core-java）

> 状态：设计完成，待评审（本阶段不产出实现代码）
> 需求来源：`D:/yaodh/main/yoskills/docs/agent-core-java/subagent/agent-core-subagent-java-evolution-plan.md`（8 组件 / P0–P3 / 验收标准）
> 参考实现：`D:/jiuwen/fork/agent-core/openjiuwen/harness/subagent_runtime/`、`harness/tools/subagent/`、`harness/subagent_type.py`、`harness/subagent_compose.py`、`harness/rails/subagent/subagent_rail.py`
> 目标代码库：`D:/jiuwen/fork/agent-core-java`（分支 `develop_subagent`，JDK 17，Maven 模块 `core`）
> 位置说明：`documents/` 下只有面向用户的 `documents/zh/`（USER 手册 + `SUMMARY.md`）。按 team-lead 指示放在 `documents/zh/subagent_runtime_design.md`；该文件不进 `SUMMARY.md`，不参与站点导航。配套图另存 `documents/zh/subagent_runtime_class_diagram.mermaid`、`documents/zh/subagent_runtime_sequence_diagram.mermaid`。

**目录**

| 章节 | 内容 |
|---|---|
| §0 | 现状核查（缺口 / 回归红线 / Python→Java 语义差异） |
| §1 | 实现方案（难点与解法 D1–D10、选型、线程模型总览） |
| §2 | 包结构与文件清单（新增 53 主代码 / 12 测试 / 修改 10） |
| §3 | 数据结构与接口（8 组件签名 + 类图） |
| §4 | 6 条链路时序图（spawn / turn / wait / close / resume / 动态注册） |
| §5 | 与现有代码的集成改动点（精确到行） |
| §6 | 线程模型与并发安全 |
| §7 | 约束与规范（C1–C14）+ 新增错误码 |
| §8 | 测试策略（单测要点 / 失败注入 / 回归保护） |
| §9 | 风险（R1–R10）与待确认（Q1–Q11） |
| §10 | 任务分解（T01–T05，依赖图，验收要点） |

---

## 0. 现状核查（事实基线，所有判断均标注文件/行号）

### 0.1 缺口

| 结论 | 证据 |
|---|---|
| `com.openjiuwen.harness.subagent_runtime` 包不存在 | `core/src/main/java/com/openjiuwen/harness/` 下仅有 `cli deep_agent factory harness_config kvcache lsp prompts rails schema security subagents superagent task_loop tools workspace` |
| 6 个运行时工具（spawn/wait/list/send_input/close/resume）在 Java 主代码中不存在 | 全仓 `grep subagent_spawn\|subagent_wait\|subagent_list` 在 `core/src/main` 无命中 |
| `TaskTool.createTaskTool` 与 `SessionTools.buildSessionTools` 在主代码中没有调用点 | `grep createTaskTool` 只在 `harness/tools/subagent/TaskTool.java:141/145` 定义处与测试；`SessionTools.buildSessionTools` (`harness/tools/subagent/SessionTools.java:33`) 同 |
| `SubagentRail` 只“记名字 + 注入提示”，从不注册工具实例 | `harness/rails/subagent/SubagentRail.java:51-70`（`registeredToolNames.add(...)`）、`:82-95`（`beforeModelCall` 只有 `ctx.put`） |
| `.subagent.json` / 扩展事件在 Java 侧无对应物；`RuntimeExtensionLoader` 属于 `auto_harness` 另一体系 | `grep "subagent.json"` 无命中；`auto_harness/infra/RuntimeExtensionLoader.java:28` |
| `StatusCode` 无 `*_SUBAGENT_*` 码；120000–120004 已占 | `core/common/exception/StatusCode.java:131-135` |

### 0.2 必须保住的既有行为（回归红线）

| 约束 | 证据 |
|---|---|
| `SubagentRail` 同步模式 `getRegisteredToolNames() == ["task_tool"]`；异步模式 `== ["sessions_list","sessions_spawn","sessions_cancel"]`；`beforeModelCall` 的 `ctx("subagent_tool_names")` 与之一致 | `core/src/test/java/com/openjiuwen/harness/rails/subagent/SubagentRailPythonParityTest.java:93, 183, 204-206, 240` |
| `SessionRail` 是 `SubagentRail` 子类，`super(true)`，告警文案精确为 `"SessionRail is deprecated; use SubagentRail(enable_async_subagent=True)."` | `harness/rails/subagent/SessionRail.java:16-26` |
| `enableAsyncSubagent(true)` 时默认 rail 是 `SessionRail` 而非 `SubagentRail` | `harness/factory/HarnessFactory.java:351-357`；`harness/deep_agent/DeepAgent.java:3644-3653`；`HarnessCompatibilityTest` |
| `TaskTool` 卡片声明 `properties.resilience.timeout_s == 720.0`；`AgentModeRail.PlanModeTaskTool` 卡片（`task_tool`，空 schema 壳 + 同 timeout）必须与正式 `TaskTool` 声明全等 | `harness/tools/subagent/TaskTool.java:45, 77-89`；`harness/rails/AgentModeRail.java:339-365` |
| `TaskTool` 语义：`PendingTaskKey(parentSessionId, subagentType, taskDescription)` 去重；`inputs.containsKey("query")` 走 resume；`supportsOwnStreaming` 反射判定；interrupt→`awaitResume`；`KVCacheSubagentLifecycle.prepareSubagent/finishSubagent`（`.join()`）时序；错误返回 `ToolOutput.failure` | `TaskTool.java:154-175, 177-190, 192-220, 222-244, 255-305, 328-370, 371-385, 404-472, 498-533, 534-554, 659-675, 698-728` |
| `DeepAgent.matchesSubagentName` 现为 `equalsIgnoreCase` + 6 个硬编码别名（code/explore/plan/research/verification/browser） | `DeepAgent.java:2209-2225` |
| `createSubagent` 先 `trim().toLowerCase(Locale.ROOT)` 再 `findSubagentSpec` | `DeepAgent.java:2144-2161` |
| `findSubagentSpec` 三分支：`SubAgentConfig`(agentCard.name) / legacy `DeepAgentConfig.SubAgentConfig`(getName) / `DeepAgent`(card.name) | `DeepAgent.java:2182-2207` |
| `getSubagents()` 返回 `Map<name, spec>`（空名回退 `subagent-{i}`） | `DeepAgent.java:3809-3830` |
| 工具注册走全局资源表：`Runner.resourceMgr().addTool(tool, card.getId(), ownerToken)`，同 id 声明冲突 fail-fast | `DeepAgent.java:1283-1293`、`:1307-1317` |
| 工具超时由 `card.properties.resilience.timeout_s` 解析，硬上限 3600s | `core/singleagent/AbilityManager.java:85-86, 1121-1132, 1370-1397` |
| `ToolLifecycleOutputFactory` 产出的 chunk：`tool_call`（`arguments` 为**字符串**）、**`tool_output`**（不是 Python 的 `tool_result`） | `core/singleagent/agents/ToolLifecycleOutputFactory.java:34-60`；写出点 `ReActAgent.java:2955, 2995` |
| `llm_output` / `llm_reasoning` / `answer` / `error` 载荷结构 | `ReActAgent.java:3723-3733, 3755-3758`；`DeepAgent.java:1957-1971, 3030-3039` |
| 会话 state：`updateState→inner.state().updateGlobal`；`getState(key)→getGlobal(key)` | `core/session/AgentSession.java:169-180`；`DeepAgentSession.java:116-124` 委托 facade |
| `preRun` 触发 `checkpointer.preAgentExecute`；`commit()` 触发 `postAgentExecute` | `AgentSession.java:251-267, 313-317` |
| `CheckpointerFactory.getCheckpointer().sessionExists(sessionId)` 可用 | `core/session/checkpointer/Checkpointer.java:774`；`CheckpointerFactory` |
| 线程池统一走 `OpenJiuwenExecutors`（禁用 `Executors.newCachedThreadPool/newFixedThreadPool`）；JDK21+ `newBoundedModulePool` 返回虚拟线程执行器 | `core/common/concurrent/OpenJiuwenExecutors.java:147-235`；`AGENTS.md` |
| ThreadLocal 上下文：`SessionContextHolder` / `TenantContextHolder` / `Config.WORKFLOW_SESSION_VARS` | `core/session/SessionContextHolder.java:16-45`；`core/multitenant/TenantContextHolder.java:14-56`；`core/session/config/Config.java:22` |
| 状态码 120000–129999 在 `RANGE_BOUNDS` 中映射 `AgentError`；解析顺序 `MANUAL_OVERRIDES → matchKeyword(name) → matchRange(code) → ExecutionError` | `core/common/exception/StatusMapping.java:18-26`（KEYWORD_RULES）、`:34-56`（RANGE_BOUNDS/NAMES）、`:119-131`（resolveExceptionFactory）、`:145-163`（matchKeyword/matchRange） |
| EventBus：`publish(Object)` 返回 `void`（无返回值，无 trigger 语义）；进程级单例 `EventBusHolder.getInstance()` | `core/common/eventbus/EventBus.java`、`DefaultEventBus.java:48-76`、`EventBusHolder.java:12-37` |
| 测试栈：JUnit Jupiter 6.0.3 / Mockito 5.14.2 / AssertJ 3.27.7，测试根 `core/src/test/java/com/openjiuwen/` | `core/pom.xml:54-57`（版本属性）、`:337-375`（依赖声明） |

### 0.3 Python → Java 的语义差异（必须适配，不可照抄）

| # | Python | Java 事实 | 设计对策 |
|---|---|---|---|
| 1 | asyncio 单循环天然串行 | 多线程，父会话 `writeStream` 可能被多 worker 并发调用 | 每 `SubagentControl` 一个单线程 `SubagentEventDispatcher` 串行写父流（§6） |
| 2 | 工具结果 chunk 名 `tool_result` | Java 实际发 `tool_output`，另有 CLI rail 发 `tool_result` | 投影器把 `tool_output` **与** `tool_result` 都视为 tool_result 里程碑 |
| 3 | `tool_call.arguments` 可能是 dict | Java `arguments` 是 JSON 字符串（`stringify`） | 摘要生成先尝试 JSON 解析为 Map，否则直出字符串 |
| 4 | `bus.trigger(event) -> Output` | `EventBus.publish` 为 `void` | 事件对象内嵌可变结果收集器（§3.8） |
| 5 | `prepare/cleanup_subagent_task_resources`、`execution_subject_scope`、可观测性根 span 别名 | 无对应 API | 不造空壳；在 §9 记为待确认项 |
| 6 | `SubagentWaitTool.get_call_timeout(inputs, default)` | Java 只能静态声明 `resilience.timeout_s` | wait 卡声明 `timeout_s = WAIT_TIMEOUT_MS_MAX/1000 + 10 = 3610`（>3600 硬上限，实际被 `AbilityManager` 夹到 3600）→ 见 §9 |
| 7 | `Session.pre_run()` 无参 | Java `AgentSessionApi.preRun(Map<String,Object>)` | 传 `Map.of("inputs", turnInputs)`（`AgentSession.java:258-261` 读 `kwargs.get("inputs")`） |
| 8 | `Session.close_stream()` | Java `AgentSessionApi.closeStream()` 无返回；`streamIterator(RuntimeException)` 会顺带关流 | turn 收尾 `closeStream()`（quiet，异常仅 debug） |

---

## 1. 实现方案

### 1.1 技术难点与解法

| 难点 | 解法 |
|---|---|
| **D1 串行 worker 的 Java 化** | 每实例 `LinkedBlockingQueue<SubagentOp>` + **按需驱动的串行循环**（队列空即退出线程），执行体跑共享有界池 `subagent-worker`。`enqueue` 用 `AtomicBoolean workerScheduled` CAS 调度，避免每实例常驻一条 `take()` 阻塞线程（默认上限 10 个实例时浪费可控，但可显著降低空闲线程数） |
| **D2 turn 超时 / 取消** | turn 提交到 `subagent-turn` 池得 `Future`；`future.get(turnTimeoutMs)` 超时 → 状态 `ERRORED("turn timeout", code="TIMEOUT")` → `ReActAgent.requestCancel(turnSession)`（`ReActAgent.java:3193`）协作取消 → `future.cancel(true)` 硬中断 → `finalizeTurn` |
| **D3 状态发布订阅** | `StatusChannel`：`ReentrantLock + Condition` 维护 `status / version / closed`；`StatusReceiver` 自己记 `seen`，`waitForFinal` 循环读 `current()`（新 turn 重新 armed，语义同 Python） |
| **D4 父流并发写** | `SubagentEventDispatcher`：单线程 + 有界队列（capacity 1024）。状态/transcript 走 `linkedBlockingQueue`（不丢弃），activity 走“满则丢最旧 + `dropped` 计数”；连续 3 次 `writeStream` 抛异常则禁用该通道；`awaitEventsIdle(timeout)` 用于测试收尾 |
| **D5 两阶段配额** | `SubagentRegistry.reserveSlot()` 产 `SpawnReservation implements AutoCloseable`（未 commit 即 rollback，幂等）；`_acquireSlot` 满额时若 `enableLruEviction` 则按 `lastUsedAt` 升序遍历 `isEvictable()` 的实例 `close(sid, "evicted")` 再 reserve |
| **D6 bucket 读改写** | `SubagentControl` 内部 `ReentrantLock` 保护 `closedRecords/turns/activities`；`SubagentPersistence` 浅合并（`records/turns/activities` 按 key `putAll`，`revision` 覆盖）；`mergedRecordsMarker = (System.identityHashCode(session), revision)` 去重 |
| **D7 `TaskTool` 不回归** | 新开关 `enableSubagentRuntime`（`DeepAgentConfig.isSubagentRuntimeEnabled`，默认 `false`）。默认分支代码路径不变；开关为真时 `TaskTool.invokeInternal` 走 `control.spawn + waitFor` 委托（§5.4） |
| **D8 `SubagentRail` 断言不破** | 新增构造器重载 `SubagentRail(boolean enableAsyncSubagent, boolean enableSubagentRuntime)`；旧构造器语义不变；仅 runtime 模式才注册 6 个工具与 `subagent_tools_section` |
| **D9 工具卡全局冲突** | 6 个新工具卡的 schema 由 `ToolMetadataRegistry` 提供（新增 6 个 provider）；**不触碰 `task_tool` 的注册项**，避免与 `PlanModeTaskTool` 空壳卡的重复定义冲突 |
| **D10 类型解析替换** | 新增 `SubagentTypeResolver`；`DeepAgent.findSubagentSpec` 改为调用它（保留 legacy 别名层）；`TaskTool` / `SubagentControl.spawn` 入口统一走 `resolveSubagentTypeName` |

### 1.2 选型与架构

- **零新增第三方依赖**：JDK 17 并发原语（`Semaphore`、`BlockingQueue`、`CompletableFuture`、`ReentrantLock/Condition`、`AtomicBoolean`）+ 仓库既有 `OpenJiuwenExecutors` / `EventBus` / `Checkpointer` / `CheckpointerFactory` / `AgentSession` / `ToolOutput` / `StatusMapping` / `JsonUtils`。
- **架构模式**：分层（模型 / 状态 / 执行 / 编排 / 投影 / 事件 / 工具 / 扩展）+ 每会话门面 `SubagentControl` + 发布订阅（状态通道、扩展总线）+ 旁路投影器（Projector，不阻塞执行）+ 两阶段提交（Reservation）+ 策略字段开关。
- **设计原则**：不改 `DeepAgent.java` 的大块逻辑（4727 行），改动集中在 4 个最小接入点（§5）；不动 Python 对齐逻辑；可回退（全部新行为都由 `isSubagentRuntimeEnabled` 一个开关门控）。

### 1.3 线程模型（总览）

| 执行器 | 线程数 | 归属 | 干什么 |
|---|---|---|---|
| 父代理调用线程（外部） | — | 调用方 | 工具调用 / 编排 API：只做入队与带 deadline 的等待 |
| `subagent-worker` | `maxSubagents`（默认 10，有界队列 64） | 每 `SubagentControl` 共享池 | 每实例的串行 op 循环（含等并发槽、提交 turn） |
| `subagent-turn` | `maxConcurrentRunning`（默认 5，有界队列 16） | 每 `SubagentControl` 共享池 | 真正执行 `DeepAgent.stream(inputs, session)` 与 chunk 消费 |
| `subagent-events-<sid8>` | 1 | 每 `SubagentControl` 一个 | 串行写父会话流（`subagent_updated/activity/message`） |

- 全部走 `OpenJiuwenExecutors.newBoundedModulePool(prefix, max, queue, /*daemon*/ true)` / `newSingleThreadExecutor(prefix, true)`，纳入统一回收；`SubagentControl.close()` 里 `shutdown` 并等终止（有界超时）。
- 父线程**永不**在子代理 turn 执行期间阻塞：`spawn/sendInput/close/resume` 均立即返回；只有 `waitFor` 按 `timeoutMs` 阻塞，且阻塞点是 `Condition.awaitNanos`。
- 跨线程 ThreadLocal 处理见 §6.3。

---

## 2. 包结构与文件清单

### 2.1 包结构

```
core/src/main/java/com/openjiuwen/harness/subagent_runtime/
├── SubagentTypeResolver.java          ① 类型解析（Unicode 规范化 + 规范键）
├── SubagentRuntimeConfig.java          配置 + wait 超时常量
├── SubagentIds.java                    id 生成
├── SubagentErrors.java                 错误工厂
├── SubagentExecutors.java              线程池工厂
├── ChunkViews.java                     chunk 视图适配
├── SubagentRegistry.java               ④ 配额账本
├── SpawnReservation.java               ④ 两阶段占位
├── SubagentInstance.java               ③ 单实例 worker + 状态机
├── SubagentInstanceParams.java         ③ 构造参数
├── SubagentSessionManager.java         实例索引 + 装配
├── SubagentSessions.java               子会话构建（KVC 亲和复用）
├── SubagentControl.java                ⑤ 编排门面
├── SubagentControlRegistry.java        ⑤ 按会话缓存 control
├── SubagentPersistence.java            ⑥ 父会话 bucket
├── SubagentTurnOutputStore.java        回答落盘
├── model/
│   ├── SubagentOp.java
│   ├── UserInputOp.java
│   ├── ShutdownOp.java
│   ├── SubagentMetadata.java
│   ├── SubagentMetadataBuildParams.java
│   ├── SubagentPresentation.java
│   ├── SpawnResult.java
│   ├── WaitResult.java
│   ├── ResumeResult.java
│   ├── SubagentRecord.java
│   ├── SubagentTurn.java
│   ├── SubagentActivity.java
│   ├── SubagentMessage.java
│   └── SubagentSnapshot.java
├── status/
│   ├── SubagentStatusKind.java         ② 状态枚举（7 值）
│   ├── SubagentStatus.java             ② 不可变状态
│   ├── StatusChannel.java              ② 状态通道
│   └── StatusReceiver.java             ② 订阅端
├── project/
│   ├── TurnOutputAggregator.java       chunk 聚合
│   ├── ActivityProjector.java          ⑦ 里程碑投影
│   └── TranscriptProjector.java        ⑦ 全保真记录
├── events/
│   ├── SubagentStatusEvents.java       状态外化视图 + 发射
│   ├── SubagentEventDispatcher.java    单线程串行写父流
│   ├── ActivityEmitter.java
│   └── TranscriptEmitter.java
├── tools/
│   ├── SubagentTools.java              6 工具装配
│   ├── SubagentSpawnTool.java
│   ├── SubagentWaitTool.java
│   ├── SubagentListTool.java
│   ├── SubagentSendInputTool.java
│   ├── SubagentCloseTool.java
│   └── SubagentResumeTool.java
└── compose/
    ├── SubagentRegisterEvent.java      ⑧
    ├── SubagentDisposeEvent.java       ⑧
    └── SubagentComposer.java           ⑧
```

### 2.2 新增文件明细（主代码）

| 相对路径（`core/src/main/java/` 下） | 职责 | 关键点 |
|---|---|---|
| `com/openjiuwen/harness/subagent_runtime/SubagentRuntimeConfig.java` | 运行时配置 + 常量 | `maxSubagents=10, maxConcurrentRunning=5, turnTimeoutMs=2_400_000, enableLruEviction=true, enableActivityStream=true, activityQueueSize=256, activityTextMaxLen=2000, activityThrottleMs=500, enableTranscriptStream=true`；`WAIT_TIMEOUT_MS_DEFAULT=2_400_000 / MIN=10_000 / MAX=3_600_000`；`clampWaitTimeoutMs(Long)` |
| `.../SubagentTypeResolver.java` | ① 类型解析 | `normalizeSubagentType / canonicalSubagentKey / registeredSubagentName / legacyMatches / findCandidate / resolveSubagentTypeName`（含 `Candidate` record） |
| `.../SubagentIds.java` | id 生成 | `newTaskId()=UUID.randomUUID().toString().replace("-","")`；`buildSubagentId(parent, type, sticky)` → `{parent}_sub_{type}` 或 `_{uuid8}`（对齐 `ids.py` 与 `TaskTool.buildSubSessionId`） |
| `.../SubagentErrors.java` | 错误工厂 | `notFound(sid)` → `DEEPAGENT_SUBAGENT_NOT_FOUND`；`capacityExceeded(used,limit)` → `...CAPACITY_INVALID`；`runtimeError(reason, cause)` → `...RUNTIME_ERROR` |
| `.../SubagentExecutors.java` | 线程池工厂 | `workerPool(maxSize)` / `turnPool(maxSize)` / `eventPool(sessionId)`；全部 `daemon=true`，前缀 `subagent-worker` / `subagent-turn` / `subagent-events-<sid8>` |
| `.../ChunkViews.java` | chunk 适配 | `typeOf(Object)`（`OutputSchema.getType()` / `Map.get("type")`）、`payloadOf(Object)`（`Map` 化，非 Map 返回空）、`pickStr`、`truncate` |
| `.../status/SubagentStatusKind.java` | 枚举 7 值 | `PENDING_INIT("pending_init") ... NOT_FOUND("not_found")`；`wireName()` |
| `.../status/SubagentStatus.java` | 不可变状态 record | 工厂 + `isFinal()` = `kind ∉ {PENDING_INIT, RUNNING, INTERRUPTED}` |
| `.../model/SubagentOp.java` | `sealed interface` | `permits UserInputOp, ShutdownOp` |
| `.../model/UserInputOp.java` | record(query, taskId) | — |
| `.../model/ShutdownOp.java` | record(reason) | 默认 `"manual"` |
| `.../model/SubagentMetadata.java` | 存活实例元数据 | 可变字段：`createdAtNanos/lastUsedAtNanos/createdAtMs/updatedAtMs/closedAtMs/currentTaskId/taskDescription` |
| `.../model/SubagentMetadataBuildParams.java` | 元数据构造参数 | `toMetadata(parentSessionId)`（一次取 `System.nanoTime()` 与 `System.currentTimeMillis()`） |
| `.../model/SubagentPresentation.java` | 展示名/角色归一化 | `resolve(displayName, role, subagentType, agentCard)`：显示名取 `displayName` → `card.name` → `subagentType`；角色取 `role` → `card.description` 截断 200 |
| `.../model/SpawnResult.java` / `WaitResult.java` / `ResumeResult.java` | 返回 DTO | `SpawnResult(sid,taskId,status)`；`WaitResult(statuses,results,outputFiles,timedOut)`；`ResumeResult(status,restored,message)` |
| `.../model/SubagentRecord.java` / `SubagentTurn.java` / `SubagentActivity.java` / `SubagentMessage.java` / `SubagentSnapshot.java` | 持久化/快照模型 | 各含 `toMap()` / `static fromMap(Map)`（数值容错、可选字段省略）；`SubagentActivity` 含 `isPersistable()` |
| `.../status/StatusChannel.java` | ② 通道 | 见 §3.2 |
| `.../status/StatusReceiver.java` | ② 订阅端 | 见 §3.2 |
| `.../SubagentRegistry.java` / `SpawnReservation.java` | ④ 配额 | 见 §3.4 |
| `.../SubagentInstance.java` / `SubagentInstanceParams.java` | ③ 实例 | 见 §3.3 |
| `.../SubagentSessions.java` | 子会话构建 | `buildTurnSession(parentSession, subSessionId, card, envs)`：`KVCacheChildSession.buildChildSessionKwargs(parent).isPresent()` → `KVCacheSubagentLifecycle.createSubagentSession(parent, sid, parentCacheId, card)`；否则 `AgentSession.createAgentSession(sid, mergedEnvs, card)` + `withTenantContext(parent.getTenantContext())`（对齐 `TaskTool.java:659-675`） |
| `.../SubagentSessionManager.java` | 实例索引 + 装配 | `create(params)→instance`、`find/get/remove(reason)/listIds/restore`；每实例建 `ActivityProjector`/`TranscriptProjector` 并挂 `Hooks` |
| `.../SubagentControl.java` | ⑤ 门面 | 见 §3.5 |
| `.../SubagentControlRegistry.java` | control 复用 | `getControl(DeepAgent, AgentSessionApi)`：以 `(identityHashCode(agent), sessionId)` 为 key 缓存；命中则 `setParentSession(session)` + `mergePersistedRecords()`；未命中新建 + `hydrate()`；`releaseForSession / releaseAll(reason)` |
| `.../SubagentPersistence.java` | ⑥ bucket | `SUBAGENTS_KEY="subagents"`、`DEFAULT_SNAPSHOT_PAGE_SIZE=20`、`MAX_TURNS_PER_INSTANCE=50`、`MAX_ACTIVITIES_PER_INSTANCE=50`；`emptyBucket/readBucket/mergeBucket/maxPersistedRecords(10)=40/trimBucket` |
| `.../SubagentTurnOutputStore.java` | 回答落盘 | `writeTurnOutput(workspaceRoot, sid, taskId, content)` → `<ws>/sub_agents/<sid>/outputs/<taskId>.md`；解析后必须位于 `sub_agents/<sid>/outputs` 下否则抛 `IllegalArgumentException` |
| `.../project/TurnOutputAggregator.java` | chunk 聚合 | `llm_output→parts`、`llm_reasoning→reasoningParts`、`answer→resultType`（`output` 为 String 直接作 answer，否则 `content` 入 parts）；`output()` 优先 answer；`isError()` = `"error".equals(resultType)` |
| `.../project/ActivityProjector.java` | ⑦ 里程碑 | 见 §3.7 |
| `.../project/TranscriptProjector.java` | ⑦ 全保真 | 见 §3.7 |
| `.../events/SubagentStatusEvents.java` | 状态外化 | `SUBAGENT_UPDATED_EVENT_TYPE="subagent_updated"`；`resolveTurnOutcome/mapStatusToView/isTurnFinished/isInstanceClosed/buildUpdatedPayload/emitUpdated`（payload 逐字段对齐 `status_events.py`） |
| `.../events/SubagentEventDispatcher.java` | 串行写父流 | 见 §6.2 |
| `.../events/ActivityEmitter.java` / `TranscriptEmitter.java` | 发射薄封装 | payload 构造 + 委托 dispatcher；`SUBAGENT_ACTIVITY_EVENT_TYPE="subagent_activity"`、`SUBAGENT_MESSAGE_EVENT_TYPE="subagent_message"` |
| `.../tools/SubagentTools.java` | 6 工具装配 | `buildSubagentTools(...)`：`ToolMetadataRegistry.buildToolCard(name, id, language, formatArgs, agentId)` → 6 工具实例 → `listTool.bindDispatchTools(all)` → 返回 `List<Tool>` |
| `.../tools/SubagentSpawnTool.java` … `SubagentResumeTool.java` | 6 个 LLM 工具 | `extends AbstractHarnessTool`；`invokeInternal(inputs, kwargs)` 从 `kwargs.get("session")` 取 `AgentSessionApi` → `SubagentControlRegistry.getControl(parentAgent, session)` → 调 control；`ToolOutput.success(data)`；参数校验失败抛 `runtimeError`（对齐 Python `build_error(TOOL_SESSION_TOOL_INVOKED)`，见 §9 待确认） |
| `.../compose/SubagentRegisterEvent.java` / `SubagentDisposeEvent.java` | ⑧ 事件 | 见 §3.8 |
| `.../compose/SubagentComposer.java` | ⑧ 组合器 | `composeSubagentSpecs(List<Object> specs, EventBus bus, String language, Collection<String> reservedNames)`；`sameSubagentDeclaration(a,b)`；`loadManifest(Path dir, String language)`（`.subagent.json`，Jackson 单例） |

### 2.3 新增文件明细（测试）

根 `core/src/test/java/com/openjiuwen/harness/subagent_runtime/`：

| 文件 | 覆盖要点 |
|---|---|
| `SubagentTypeResolverTest.java` | 8 类 Unicode 破折号/软连字符/不换行空格；`code-agent`/`Code Agent`/`code_agent` 变体路由；legacy 别名（`code→code_agent` 等 6 条）仍生效；allowed 唯一匹配；**registry 已解析时不重映射到同规范键的兄弟**；返回规范化原名（不发明别名） |
| `StatusChannelTest.java` | 初始 `PENDING_INIT`/version=0；`set` 版本递增并唤醒；`waitForFinal` 到 `COMPLETED`；`close()` 唤醒等待者且不推进 version；`INTERRUPTED` 非终态；`NOT_FOUND` 终态；“终态后 `set(PENDING_INIT)` → 第二次 `waitForFinal` 重新阻塞” |
| `SubagentRegistryTest.java` | 配额 10；并发 reserve 不计超额（pending 计入 count）；`commit`/`rollback` 幂等；`close()` 未提交即回滚；`lruCandidates` 按 lastUsed 升序；`touch` 影响顺序；`listLive` 按 createdAt 升序 |
| `SubagentInstanceTest.java` | 单 turn 完成（`COMPLETED` + `lastOutput`）；`llm_output` 分片累加；`answer.output` 覆盖；`result_type=error` → `ERRORED`；超时 → `ERRORED(code=TIMEOUT)` 且 session 被 `requestCancel`；`interrupt()` → `INTERRUPTED` 且不重抛；`shutdown(reason)` → `CLOSED(reason)` 且 `isClosed()`；队列顺序（2 个 op 串行）；`isEvictable/hasPendingWork/hasActiveTurn` 组合矩阵；并发槽（`maxConcurrentRunning`）下实例排队不误判空闲 |
| `SubagentControlTest.java` | `spawn` 返回 `sid/taskId/status` 且不阻塞；同名存活重复 spawn 抛错；`waitFor` 超时 `timedOut=true` 且 `statuses` 为当前状态；`waitFor` 对未知 sid 返回 `NOT_FOUND`；`sendInput` 后状态回 `PENDING_INIT`；`close` RUNNING 抛错；LRU 满额淘汰最久未用；`resume` 恢复（`sessionExists=true`）与不存在（抛 `notFound`）；`cancelAll` 关闭全部；`describeList` 字段形状；`snapshot` 游标分页；bucket `revision` 递增与 `_closedRecords` FIFO trim |
| `SubagentProjectorTest.java` | Activity：`llm_reasoning` 累积 + 节流（`activityThrottleMs`）+ 达 `activityTextMaxLen` 立即发；`tool_call`/`tool_output`（别名 `tool_result`）先 flush thinking；`todo_write` → `todo_snapshot`；`ok` 推导（`success`/`is_error`/`status`）；`activityQueueSize` 触发 `truncated` + `dropped`；`phaseId` 跨 turn 不重置；Transcript：`begin_turn`(role=user,event_type="")；`chat.tool_call/chat.tool_result/chat.final/chat.error`；reasoning 归并到相位；`tool_result` content 兜底 JSON |
| `SubagentEventDispatcherTest.java` | 单线程串行（多线程 offer 保序）；activity 满丢最旧 + `dropped` 累计；连续 3 次 `writeStream` 抛异常后该通道禁用；`awaitEventsIdle` |
| `SubagentToolsTest.java` | 6 工具 data 形状（spawn:`subagent_id/sub_session_id/task_id/status`；wait:`statuses/results/output_files/timed_out`；list:`capacity/live_subagents/closed_subagents/summary/available_types`；send_input:`subagent_id/task_id/status`；close:`subagent_id/previous_status`；resume:`subagent_id/status/turn_outcome/restored[/message]`）；`subagent_ids` 必填；`timeout_ms` 非整数报错；`allowed_subagent_types` 越权报错；spawn 必填四字段 |
| `SubagentComposerTest.java` | `bus==null` 原样返回；无订阅者原样返回；`origin=preset` 标注；dispose 只删预置；register 重名跳过；订阅者抛异常时该事件无贡献、另一事件仍生效；`reserved_names` 占位 |
| `SubagentRuntimeIntegrationTest.java` | 开关打开：`spawn → wait → sendInput → wait → close → resume → sendInput → wait` 全链路（Fake streaming subagent 发 `llm_output/answer`）；父会话流收到 `subagent_updated*`、`subagent_activity*`、`subagent_message*` |
| `SubagentRailRuntimeModeTest.java` | `new SubagentRail(false, true)` 注册 6 工具 + `subagent_tools_section` + `subagent_tool_names`；`uninit` 反注册；旧构造器断言逐条不变 |
| `TaskToolRuntimeDelegateTest.java` | 开关开 → `invokeInternal` 走 control（`spawn`+`waitFor`）并保留 `{output, agent_id}` 形状；开关关 → 旧路径（`PendingTask` 语义、interrupt→resume、`ToolOutput.failure`）不变 |

### 2.4 修改文件清单（最小接入）

| 相对路径（`core/src/main/java/` 下） | 改动 | 规模 |
|---|---|---|
| `com/openjiuwen/core/common/exception/StatusCode.java` | 新增 `DEEPAGENT_SUBAGENT_NOT_FOUND(123029, ...)` / `DEEPAGENT_SUBAGENT_CAPACITY_INVALID(123030, ...)` / `DEEPAGENT_SUBAGENT_RUNTIME_ERROR(123031, ...)`（与 Python `codes.py:233-235` 同号同名；模板含 `{error_msg}`；见 §7.2） | 3 行 |
| `com/openjiuwen/core/common/exception/StatusMapping.java` | **可选（默认不改）**：仅当评审要求三码统一为 `AgentError` 时，在 `MANUAL_OVERRIDES` 静态块追加 3 行 `putIfExists`。默认不加 override → 与 Python 隐式结果一致（`AgentError`/`ValidationError`/`ExecutionError`，见 §7.2） | 0 行（可选 3 行） |
| `com/openjiuwen/harness/schema/config/DeepAgentConfig.java` | 新增 `@Builder.Default private boolean isSubagentRuntimeEnabled = false;` + builder 便捷方法 `enableSubagentRuntime(boolean)`（对齐 `enableAsyncSubagent` 写法，`:231-232`） | ~8 行 |
| `com/openjiuwen/harness/deep_agent/DeepAgent.java` | ① `findSubagentSpec`（:2182-2207）内部改用 `SubagentTypeResolver.findCandidate`；`matchesSubagentName`（:2209-2225）保留为 legacy 判据（委托 `SubagentTypeResolver.legacyMatches`）；② `destroy()`（:3292-3302）新增一步 `runDestructiveStep("subagentControls", this::releaseSubagentControls)`；③ `finishStreamSession`（:1973-1981）末尾通知 control `mergePersistedRecords()`（幂等）；④ `rail 默认组装`（:3644-3653）新增 runtime 分支 | ~35 行 |
| `com/openjiuwen/harness/factory/HarnessFactory.java` | ① `enrichConfig`（:212-230）在 `injectGeneralPurposeSubagent` 之前插入 `subagents = SubagentComposer.composeSubagentSpecs(subagents, EventBusHolder.getInstance(), language, List.of(DeepAgentConfig.GENERAL_PURPOSE_AGENT_NAME))`；② `populateDefaultRails`（:339-359）新增 `isSubagentRuntimeEnabled` 分支；③ `buildEffectiveConfig`（:284-324）传递 `isSubagentRuntimeEnabled` | ~15 行 |
| `com/openjiuwen/harness/rails/subagent/SubagentRail.java` | 新增 `enableSubagentRuntime` 字段 + 两参构造器；`init` 增加 runtime 分支（构建 6 工具并 `agent.registerTool(...)`、`registeredToolNames` 记录 6 名）；`uninit` 反注册并 `releaseAllSubagentControls`；`beforeModelCall` 增加 runtime 分支注入 `subagent_tools_section` | ~45 行 |
| `com/openjiuwen/harness/tools/subagent/TaskTool.java` | ① `invokeInternal`（:154-175）入口统一 `subagentType = SubagentTypeResolver.resolveSubagentTypeName(parentAgent, subagentType, null)`；② 新增 `runtimeDelegate(...)` 分支（`parentAgent.deepConfig().isSubagentRuntimeEnabled()` 为真时走 `control.spawn + waitFor`，否则原逻辑） | ~30 行 |
| `com/openjiuwen/harness/prompts/sections/SectionName.java` | 新增 `public static final String SUBAGENT_TOOLS = "subagent_tools";` | 1 行 |
| `com/openjiuwen/harness/prompts/sections/SubagentToolsSection.java`（新增） | `buildSubagentToolsSection(String language)` → `PromptSection(SectionName.SUBAGENT_TOOLS, Map.of(lang, text), 85)`（对齐 `TaskToolSection.buildTaskSection` :82-87 的写法） | 新文件 |
| `com/openjiuwen/harness/prompts/tools/ToolMetadataRegistry.java` | 注册 6 个 provider（`SubagentToolsPromptToolProviders.*`）。**不注册 `task_tool`**（见 §7 约束 C2） | ~8 行 |
| `com/openjiuwen/harness/prompts/tools/SubagentToolsPromptToolProviders.java`（新增） | 6 个工具的 cn/en 描述 + `inputParams`（从 Python `prompts/tools/subagent_tools.py:1-300` 移植） | 新文件 |
| `com/openjiuwen/harness/subagents/SubAgentConfig.java` | 新增 `private String origin;`（composer 来源标记） | 1 行 |

---

## 3. 数据结构与接口（类图 + 签名）

> Mermaid `classDiagram` 全图见 `documents/zh/subagent_runtime_class_diagram.mermaid`（内容同 §3.9，纯 ASCII 标识符）。

### 3.1 ① `SubagentTypeResolver`

```java
public final class SubagentTypeResolver {
    private SubagentTypeResolver() {}

    /** Unicode 归一化：8 类破折号 → '-'，U+00AD → ""，U+00A0 → ' '，再 strip。 */
    public static String normalizeSubagentType(Object value);

    /** 去 [\s_\-]+ 后转小写（对应 Python casefold）。 */
    public static String canonicalSubagentKey(Object value);

    /** 已注册名：SubAgentConfig.agentCard.name / legacy SubAgentConfig.getName() / DeepAgent.card.name；非 String 一律 ""。 */
    public static String registeredSubagentName(Object spec);

    /** 现有 Java 行为（保回归）：equalsIgnoreCase + 6 个硬编码别名。 */
    public static boolean legacyMatches(String registeredName, String requested);

    /** 3 层候选匹配：legacyMatches → 规范化精确 → 唯一规范键；命中 1 个才返回，歧义返回 null。 */
    public static Candidate findCandidate(List<Candidate> candidates, Object requested);

    /** 解析 requested → 已注册名；失败返回规范化后的原名（保留调用方错误路径）。 */
    public static String resolveSubagentTypeName(DeepAgent parentAgent, Object requested,
                                                 Collection<String> allowedSubagentTypes);

    public record Candidate(Object spec, String registeredName) {}
}
```

**`resolveSubagentTypeName` 解析顺序**（逐条对齐 `openjiuwen/harness/subagent_type.py:78-115`）：

1. `normalized = normalizeSubagentType(requested)`；
2. 用 `parentAgent.getSubagents()`（`DeepAgent.java:3809-3830`）构造 `List<Candidate>`；`findCandidate` 命中 → `resolved = candidate.registeredName()`，`registryResolved = true`；
3. `allowed == null || allowed.contains(resolved)` → 返回 `resolved`；
4. `registryResolved == true` → **直接返回 `resolved`，绝不重映射到同规范键的其它 allowed 名**（不扩权）；
5. 否则在 `allowed` 里按 `canonicalSubagentKey` 相等查找，**恰好 1 个**才返回；
6. 否则返回 `resolved`。

**`DeepAgent.findSubagentSpec` 改造后匹配顺序**（对齐 `deep_agent.py:2599-2616`）：
`legacyMatches`（原 `equalsIgnoreCase` + 别名）→ `name.equals(normalized)`（当 `normalized` 与入参不同）→ `canonicalSubagentKey` 唯一匹配 → `null`。

**证明不回归**：`legacyMatches` 覆盖 `equalsIgnoreCase` 与 6 条别名（`DeepAgent.java:2215-2224`），因此所有既有调用（`createSubagent` 已小写化的入参、`TaskTool` 直接传入的 `subagent_type`）命中结果不变。

### 3.2 ② `SubagentStatusKind` / `SubagentStatus` / `StatusChannel` / `StatusReceiver`

```java
public enum SubagentStatusKind {
    PENDING_INIT("pending_init"), RUNNING("running"), COMPLETED("completed"),
    INTERRUPTED("interrupted"), ERRORED("errored"), CLOSED("closed"), NOT_FOUND("not_found");
    public String wireName();
}

public record SubagentStatus(SubagentStatusKind kind, String message, String errorCode, String closeReason) {
    public static SubagentStatus pendingInit()  { return new SubagentStatus(PENDING_INIT, null, null, null); }
    public static SubagentStatus running()      { return new SubagentStatus(RUNNING, null, null, null); }
    public static SubagentStatus completed(String message) { ... }
    public static SubagentStatus interrupted()  { ... }
    public static SubagentStatus errored(String message, String code) { ... }
    public static SubagentStatus closed(String reason) { ... }
    public static SubagentStatus notFound()     { ... }
    /** is_final = kind ∉ {PENDING_INIT, RUNNING, INTERRUPTED}（NOT_FOUND 为终态）。 */
    public boolean isFinal();
}

public final class StatusChannel {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private volatile SubagentStatus status = SubagentStatus.pendingInit();
    private volatile int version;
    private volatile boolean closed;

    public SubagentStatus current();
    public int version();
    public boolean isClosed();
    public StatusReceiver newReceiver();                // 记录 seen=version
    public void set(SubagentStatus next);               // lock: status=next; version++; changed.signalAll()
    public void close();                                // lock: closed=true; changed.signalAll()（不推进 version）
    boolean awaitChange(int seen, long timeoutMillis);  // 返回 true=版本推进, false=超时或已关闭
}

public final class StatusReceiver {
    private final StatusChannel channel;
    private int seen;
    public SubagentStatus current();
    public boolean awaitChange(long timeoutMillis);
    public SubagentStatus waitForFinal(long timeoutMillis);  // timeoutMillis<=0 → 立即返回 current()
}
```

**语义要点**（必须与 `status.py` 逐行一致）：

- `waitForFinal` 每次循环重新读 `current()`：`COMPLETED` 后 `sendInput` 将状态置回 `PENDING_INIT` 时，下一次 `waitFor` 会正确阻塞（**不复用一次性 future**）。
- `close()` 只唤醒等待者、不推进 `version`；`awaitChange` 在 `closed && version==seen` 返回 `false`。
- `waitFor` 的短路条件必须是 `current.isFinal() && !instance.hasPendingWork()`，避免“终态但队列仍有新 turn”。

### 3.3 ③ `SubagentInstance`

```java
public final class SubagentInstance {
    public SubagentInstance(SubagentInstanceParams params, Hooks hooks);

    public String subagentId();  public String subagentType();
    public String displayName(); public String role(); public String parentSessionId();

    public SubagentStatus agentStatus();
    public int revision();                         // = status.version()
    public StatusReceiver subscribeStatus();

    public void startWorker();                     // 幂等：确保 worker 可被调度
    public void enqueue(SubagentOp op);            // offer + scheduleWorker()
    public boolean interrupt();                    // 仅取消当前 turn；返回是否真的取消了运行中的 turn
    public void shutdown(String reason);           // 幂等：interrupt → enqueue(ShutdownOp) → 等 worker 退出

    public boolean isEvictable();
    public boolean isClosed();
    public boolean hasPendingWork();
    public boolean hasActiveTurn();

    public String lastOutput(); public String lastTaskId(); public String currentTaskId();

    public interface Hooks {
        default void onChunk(Object chunk) {}
        default void onTurnStart(AgentSessionApi turnSession) {}
        default void onTurnFinished(AgentSessionApi turnSession, boolean succeeded) {}
        default void onStatusChanged(SubagentStatus status) {}
        default void onTurnStreamStart(UserInputOp op) {}
        default void onTurnStreamEnd(UserInputOp op, TurnOutputAggregator aggregator) {}
    }
}

public final class SubagentInstanceParams {   // Builder
    String subagentId, subagentType, displayName, role, parentSessionId;
    AgentSessionApi parentSession;
    DeepAgent agent;
    Supplier<AgentSessionApi> sessionFactory;
    Semaphore runningSemaphore;
    ExecutorService workerPool, turnPool;
    long turnTimeoutMillis;      // <=0 → 不设超时
    boolean includeParentSessionId;
}
```

**状态机（逐分支对齐 `instance.py:180-235, 340-363`）**：

| 事件 | 迁移 |
|---|---|
| worker 取到 `UserInputOp` | `turnClaimed=true` → `runningSemaphore.acquire()` → `interruptRequested=false` → 状态 `RUNNING` → 提交 turn |
| turn 正常结束，`!aggregator.isError()` | `lastOutput=output; lastTaskId=taskId` → `COMPLETED(output)` |
| turn 正常结束，`aggregator.isError()` | `ERRORED(output 或 "subagent stream reported error", code=null)` |
| `future.get` 超时 | `ERRORED("turn timeout", code="TIMEOUT")` |
| turn 内 `BaseError` | `ERRORED(msg, code=status.name())`，再上抛 |
| turn 内其它 `RuntimeException` | `ERRORED(msg)`，再上抛 |
| 取消且 `interruptRequested==true` | `INTERRUPTED()`，不重抛 |
| worker 取到 `ShutdownOp(reason)` | `CLOSED(reason)` → `status.close()` → `closed=true` |
| 任一 `setStatus(s)` | `status.set(s)` **先**，`hooks.onStatusChanged(s)` **后**（与 Python `_set_status` 顺序一致） |

**turn 执行（对齐 `_run_one_turn`）**：

```
session = sessionFactory.get()
aggregator = new TurnOutputAggregator()
succeeded = false
try {
    inputs = buildStreamInputs(op)             // {query, conversationId: subagentId [, parentSessionId]}
    session.preRun(Map.of("inputs", inputs))   // AgentSession.preRun → checkpointer.preAgentExecute（恢复）
    hooks.onTurnStart(session)                 // KVC prepareSubagent（亲和开启时）
    hooks.onTurnStreamStart(op)                // Transcript beginTurn
    for (Iterator<Object> it = agent.stream(inputs, session); it.hasNext(); ) {   // DeepAgent.stream(Map, AgentSessionApi):4291
        Object chunk = it.next();
        aggregator.consume(chunk);
        hooks.onChunk(chunk);                  // Activity / Transcript 投影（旁路，不抛）
    }
    hooks.onTurnStreamEnd(op, aggregator)      // Activity flushPending + Transcript endTurn
    settleTurn(op, aggregator);                // 写 lastOutput/lastTaskId + 置终态
    succeeded = !aggregator.isError() && status.current().kind() == COMPLETED;
} catch (BaseError e) {
    setStatus(errored(e.getMessage(), e.getStatus().name())); throw e;
} catch (RuntimeException e) {
    setStatus(errored(e.getMessage())); throw e;
} finally {
    finalizeTurn(session, succeeded);
}
```

`settleTurn`：`output = aggregator.output()`；`isError()` → `ERRORED(output 或 "subagent stream reported error")`；否则 `lastOutput = output; lastTaskId = op.taskId(); COMPLETED(output)`。

`finalizeTurn`：`session.closeStream()`（quiet：异常只 debug 日志）→ `hooks.onTurnFinished(session, succeeded)`（KVC `finishSubagent`）。  
> 说明：Python 顺序为 `cleanup_subagent_task_resources → close_session_quietly → on_turn_finished`。Java 无 `cleanup_subagent_task_resources` 对应 API（§9 待确认），因此先关流再卸 KVC 会话，保证“KVC 卸挂前流已关闭”。

**关键并发细节**：

- `turnClaimed` 在 `acquire()` **之前**置位（解决“op 已出队、`currentRun` 未建立”的空闲误判，Python 同）。
- 按需驱动的串行循环：`enqueue` → `ops.offer(op)` → `scheduleWorker()`（`AtomicBoolean workerScheduled.compareAndSet(false,true)` 成功后 `workerPool.execute(this::drainLoop)`）；`drainLoop` 循环 `ops.poll()`；`null` 时 CAS 复位并**复查队列**非空则重新 CAS 继续（避免复位与并发 enqueue 的竞态丢唤醒）。
- `interrupt()`：`Future f = currentTurn; AgentSessionApi s = currentTurnSession; if (f != null && !f.isDone()) { interruptRequested = true; ReActAgent.requestCancel(s); f.cancel(true); return true; } return false;`
- 取值口径（对齐 Python 属性）：
  - `isEvictable() = !closed && kind != RUNNING && !(currentTurn 存活 && kind ∈ {RUNNING, PENDING_INIT}) && ops.isEmpty()`
  - `hasPendingWork() = !closed && (!ops.isEmpty() || currentTurn 存活 || kind ∈ {PENDING_INIT, RUNNING})`
  - `hasActiveTurn() = turnClaimed || !ops.isEmpty() || currentTurn 存活`
- `shutdown(reason)`：`synchronized`；if `closed` return；`interrupt()`；`ops.offer(new ShutdownOp(reason))` + `scheduleWorker()`；`workerDone` 条件等待（上限 30s，超时仅告警）；`closed=true`（由 `_handleShutdown` 置）。

### 3.4 ④ `SubagentRegistry` / `SpawnReservation`

```java
public final class SubagentRegistry {
    public SubagentRegistry(SubagentRuntimeConfig config);
    public synchronized int count();                        // table.size() + pending
    public synchronized SpawnReservation reserveSlot();      // count >= maxSubagents → capacityExceeded
    public synchronized void register(SubagentMetadata metadata);
    public synchronized void release(String subagentId);
    public synchronized void touch(String subagentId);       // lastUsedAtNanos = System.nanoTime()
    public synchronized SubagentMetadata findMetadata(String subagentId);
    public synchronized List<SubagentMetadata> listLive();   // createdAtNanos 升序
    public synchronized List<String> lruCandidates();        // lastUsedAtNanos 升序
    synchronized void releasePending();
}

public final class SpawnReservation implements AutoCloseable {
    public void commit(SubagentMetadata metadata);  // 幂等：active? → register + releasePending + active=false
    public void rollback();                          // 幂等：active? → releasePending + active=false
    @Override public void close();                   // 未 commit 则 rollback（try-with-resources 安全）
}
```

**配额语义**：`count()` 含 `pending`（reserve 后未 commit），因此并发 reserve 不会超额；默认上限 `maxSubagents=10`；`lruCandidates()` 仅按 `lastUsedAt` 排序，可淘汰判定留给 `instance.isEvictable()`。

### 3.5 ⑤ `SubagentControl`

```java
public final class SubagentControl implements AutoCloseable {
    public SubagentControl(DeepAgent parentAgent, String parentSessionId,
                           SubagentRuntimeConfig config, AgentSessionApi parentSession);

    // 编排（除 waitFor 外都不阻塞调用线程）
    public SpawnResult spawn(String subagentType, String query,
                             String subagentId, String displayName, String role);
    public WaitResult waitFor(List<String> subagentIds, Long timeoutMs);
    public String sendInput(String subagentId, String query, boolean interrupt);
    public SubagentStatus close(String subagentId, String reason);
    public ResumeResult resume(String subagentId);
    public List<String> cancelAll(String reason);

    // 查询 / 外化
    public SubagentStatus getStatus(String subagentId);
    public StatusReceiver subscribeStatus(String subagentId);
    public List<SubagentMetadata> listLive();
    public Map<String, Integer> capacity();                   // {used, max}
    public Map<String, Object> describeOne(String subagentId);
    public List<Map<String, Object>> describeLive();
    public List<Map<String, Object>> describeClosed();
    public Map<String, Object> describeList();
    public void emitStatusUpdate(String subagentId, AgentSessionApi session);

    // 持久化
    public void setParentSession(AgentSessionApi session);
    public void mergePersistedRecords();
    public void hydrate();
    public void flush();
    public void persist();                                     // flush + parentSession.commit()
    public SubagentSnapshot snapshot(String cursor, int pageSize);

    // 收尾
    public void awaitEventsIdle(long timeoutMillis);
    @Override public void close();                             // cancelAll("parent_ended") + persist + 关事件线程/池
}
```

**`spawn` 流程**（对齐 `control.py:148-216`）：

1. `sticky = KVCacheSubagentLifecycle.isStickySubagentType(subagentType)`（`KVCacheSubagentLifecycle.java:102/119`）；
2. `sid = subagentId != null ? subagentId : SubagentIds.buildSubagentId(parentSessionId, subagentType, sticky)`；
3. 若 `manager.find(sid)` 存在且 `!isClosed()` → `SubagentErrors.runtimeError("subagent already live: " + sid + "; use subagent_wait to collect its result")`；
4. `taskId = newTaskId()`；`presentation = SubagentPresentation.resolve(displayName, role, subagentType, specCard)`；`taskDescription = truncate(query, 2000)`；
5. `reservation = acquireSlot()`（满额且 `enableLruEviction` → 按 `lruCandidates()` 逐个 `isEvictable()` → `close(sid, "evicted")` → 重试 `reserveSlot()`；否则抛 `capacityExceeded`）；
6. `instance = manager.create(...)`；异常 → `reservation.rollback()` + 上抛；
7. `reservation.commit(params.toMetadata(parentSessionId))`；
8. `instance.enqueue(new UserInputOp(query, taskId))`；异常 → `manager.remove(sid, "spawn_failed")` + `registry.release(sid)` + 上抛；
9. `registry.touch(sid)`；`prepareTurnActivityGate(sid, taskId)`；`emitRunningForTurn(sid, taskId)`；
10. 返回 `SpawnResult(sid, taskId, instance.agentStatus())`。

**`waitFor` 流程**：

1. `timeoutMs = SubagentRuntimeConfig.clampWaitTimeoutMs(timeoutMs)`（缺省 `2_400_000`，钳制 `[10_000, 3_600_000]`）；
2. 去重保序；`deadline = System.nanoTime() + timeoutMs * 1_000_000L`；对每个 sid：
   - `instance == null` → `statuses.put(sid, notFound())`；
   - `registry.touch(sid)`；`receiver = instance.subscribeStatus()`；
   - `current.isFinal() && !instance.hasPendingWork()` → 直接取 `current`；
   - 否则 `statuses.put(sid, receiver.waitForFinal(remainingMillis(deadline)))`；
3. `timedOut = statuses.values().stream().anyMatch(s -> !s.isFinal())`；
4. `results` 仅 `COMPLETED` 且 `lastOutput` 非空；`outputFiles` 仅 `COMPLETED` 且 `latestAnsweredTurn(sid).outputFile != null`；
5. 返回 `WaitResult`。

> **简化说明**：Python 用 `asyncio.wait(FIRST_COMPLETED)` + 任务集合；Java 改为“同一 deadline 顺序等待”。等价性依据：每个实例状态由各自 worker/turn 线程推进，等待 A 不会阻塞 B 的推进；`timedOut` 与 `statuses` 的判定口径不变。这是有意简化，避免为一次 `wait` 调用引入线程池和取消竞态。

**`sendInput`**：`instance == null || isClosed()` → `runtimeError("subagent closed or not found: " + sid + "; call subagent_resume first")`；`interrupt==true` → `instance.interrupt()`；`taskId = newTaskId()`；`enqueue(new UserInputOp(query, taskId))`；`instance.status().set(pendingInit())`；`registry.touch`；更新 metadata（`currentTaskId/taskDescription/updatedAtMs`）；`prepareTurnActivityGate`；`emitRunningForTurn`；返回 `taskId`。

**`resume`**：live 且未关 → `finalizeResumeIdle(sid, existing)` 返回 `{restored=false, message="Instance is already live; use subagent_send_input directly."}`；否则 `record = closedRecords.get(sid)`（miss 时 `mergePersistedRecords()` 再查，仍 miss → `notFound`）；`CheckpointerFactory.getCheckpointer().sessionExists(sid)` 为假 → `notFound`；`reservation = acquireSlot()`；`manager.restore(...)`；`reservation.commit(buildMetadataFromRecord(record, taskId=null))`；`closedRecords.remove(sid)`；`finalizeResumeIdle` → `{restored=true}`。

**`close(sid, reason)`**：`instance == null` → `notFound`；`previous = agentStatus()`；`previous.kind == RUNNING` → `runtimeError("cannot close running subagent: " + sid)`；`evictFromMemory(sid, reason, persist=true)`（写 `closedAtMs` → `manager.remove` → `storeClosedRecord` + `trimClosedRecords` → `registry.release` → `persist()`）；返回 `previous`。

**`cancelAll(reason)`**：遍历 `manager.listIds()`，逐个 `evictFromMemory(sid, reason, persist=false)`；失败仅告警 + `registry.release(sid)`；结束 `persist()`；返回已关列表。

**`describeList()`**：`mergePersistedRecords()` → `{capacity, subagents(live 别名), live_subagents, closed_subagents, summary:{live_count, closed_count}}`。

**`snapshot(cursor, pageSize)`**：`subagents = describeLive() + closedRecords 中不重复项`；`turns/activities` 扁平化后按 `(subagentId, seq, kind, atMs)` 合并排序；`cursor` 格式 `"{sid}:{seq}:{kind}"`；`pageSize` 默认 20；`nextCursor` 仅当还有后续页。

**`evictFromMemory(sid, reason, persist)`**：`metadata.closedAtMs = now`（若 null）→ `manager.remove(sid, reason)` → `storeClosedRecord(metadata, reason)` + `trimClosedRecords(limit = max(maxSubagents*2, 1) = 20)` → `registry.release(sid)` → `persist ? persist() : flush()`。

**持久化钩子**：
- `prepareTurnActivityGate(sid, taskId)`：从 `activityReady` 移除该 sid 的旧 key，清 `pendingActivities` 中该 sid 的旧条目。
- `emitRunningForTurn(sid, taskId)`：若无 taskId 直接返回；若 `(sid, taskId)` 已在 `activityReady` 返回；否则 `emitStatusUpdate(sid)` → `describeOne(sid)` 的 `status == "running"` 时 `markActivityReady`（重放待发 activity）。
- `handleInstanceStatusChanged(sid, status)`（作为 `Hooks.onStatusChanged`）：`PENDING_INIT/RUNNING` → `emitRunningForTurn(sid, null)`；非 `isTurnFinished(status)` → return；否则 `touchMetadataTimestamps` → `appendTurn(...)` → `emitStatusUpdate(sid)` → `flush()`。
- `appendTurn(...)`：`taskId` 取 `instance.lastTaskId()` 或 `metadata.currentTaskId`；同 taskId 已存在则跳过；`answer` 仅 `COMPLETED` 取 `instance.lastOutput()`；`answer && taskId` 时 `SubagentTurnOutputStore.writeTurnOutput(...)`（失败仅 warn）；`seq = turnSeq[sid] + 1`；`createdAtMs = now`；`closedReason = resolveTurnOutcome(status)`。
- `handleActivity(activity)`：`taskId` 为空则 `resolveTaskId(sid)`；`(sid, taskId)` 未 ready → 进 `pendingActivities`；否则 `dispatchActivity(activity)` → `activityEmitter.offer(activity)` + 若 `isPersistable()` 入 `activities[sid]`（`ArrayDeque` 上限 50）。
- `handleTranscriptMessage(message)`：`transcriptEmitter.emit(message)`。

### 3.6 ⑥ `SubagentPersistence`

```java
public final class SubagentPersistence {
    public static final String SUBAGENTS_KEY = "subagents";
    public static final int DEFAULT_SNAPSHOT_PAGE_SIZE = 20;
    public static final int MAX_TURNS_PER_INSTANCE = 50;
    public static final int MAX_ACTIVITIES_PER_INSTANCE = 50;

    public static Map<String, Object> emptyBucket();                        // {records:{}, turns:{}, activities:{}, revision:0}
    public static Map<String, Object> readBucket(AgentSessionApi session);   // session.getState(SUBAGENTS_KEY)，非 Map 返空桶
    public static void mergeBucket(AgentSessionApi session, Map<String, Object> partial);  // records/turns/activities 按 key putAll；其余覆盖
    public static int maxPersistedRecords(int maxSubagents);                 // max(maxSubagents * 4, 40)
    public static Trimmed trimBucket(Map<String,Object> records, Map<String,Object> turns,
                                     int maxRecords, Map<String,Object> activities);      // 每实例 turns/activities 保留尾部 N；records 按 sortKey 升序删到上限
    public record Trimmed(Map<String,Object> records, Map<String,Object> turns, Map<String,Object> activities) {}
}
```

- `sortKey(raw)`: `closed_at_ms` → `updated_at_ms` → `created_at_ms` → 0（对齐 `persistence.py:98-111`）。
- `readBucket` 的 `revision` 非整数时按 0（Java 侧 Map 来源于 `getState` 的原始对象，需容错 `Number`）。
- `flush()`：`readBucket` → 合并 `closedRecords`（全量）与 `listLive()` 的 `metadataToRecord` → 合并 `turns`（按 `seq` 取并集）与 `activities`（按 `seq` 取并集）→ `trimBucket(records, turns, maxPersistedRecords(maxSubagents), activities)` → `revision = old + 1` → `mergeBucket`。
- 异常一律 `LOGGER.warning` 吞掉（对齐 `control.py:627-631`）。

### 3.7 ⑦ `ActivityProjector` / `TranscriptProjector`（+ `TurnOutputAggregator`）

```java
public final class TurnOutputAggregator {
    public void consume(Object chunk);
    public String output();          // answer 优先，否则 parts 拼接
    public String reasoningText();   // llm_reasoning 拼接
    public boolean isError();        // "error".equals(resultType)
}

public final class ActivityProjector {
    public ActivityProjector(String subagentId, SubagentRuntimeConfig config);
    public void resetForTurn(String taskId);                  // 不清 phaseId（跨 turn 唯一）
    public int phaseId();
    public List<SubagentActivity> project(Object chunk, String taskId);
    public List<SubagentActivity> flushPending(String taskId);
}

public final class TranscriptProjector {
    public TranscriptProjector(String subagentId, String parentSessionId);
    public void resetForTurn(String taskId);
    public int phaseId();
    public SubagentMessage beginTurn(String taskId, String userQuery);           // role=user, event_type=""
    public Optional<SubagentMessage> project(Object chunk, String taskId);
    public SubagentMessage endTurn(String taskId, TurnOutputAggregator aggregator);  // chat.final | chat.error
}
```

**ActivityProjector 规则**（对齐 `activity.py`）：

- `project`：`taskId` 变化 → `resetForTurn(taskId)`；`type == "llm_reasoning"` → `_projectReasoning`；`type ∈ {tool_call, tool_result, tool_output, error}` → `_projectBoundary`；其它 → 空列表。
- `_projectReasoning`：`truncated` 时返回空；`content` 非 String/空 → 空；`_enterTruncated` 命中则仅发 `truncated`；首次进入相位则 `phaseId++`、`phaseOpen=true`；累积 buffer；`buffer.length() >= activityTextMaxLen` **或** `now - lastEmitMs >= activityThrottleMs` → 发 `thinking` 并清空 buffer。
- `_projectBoundary`：先 flush thinking（若有）→ `phaseOpen=false` → `_enterTruncated` 命中则只发 `truncated` 并返回；否则 `tool_call` → `_projectToolCall`、`tool_result`/`tool_output` → `_projectToolResult`、`error` → `_projectError`。
- `_enterTruncated`：`turnCount < activityQueueSize(256)` → null；否则 `truncated=true` 且发 `truncated`（`dropped = turnCount - 256 + 1`）。
- `_projectToolCall`：`info = payload.tool_call ?? payload.tool_result ?? payload`；`toolName = pickStr(info,"tool_name","name") ?? "tool"`；`toolCallId = pickStr(info,"tool_call_id","toolCallId")`；`arguments = info.arguments | args | input`；**Map → `k=v, ...`；String → 尝试 `JsonUtils.safeJsonLoads` 得到 Map 则同上，否则直出字符串**；摘要 `name(argText)` 或 `name`。
- `_projectToolResult`：`ok` 推导顺序 `success` → `is_error` 取反 → `status ∈ {error, failed, failure}` 取反；`summary` 取 `summary` → `rendered_result` → `result` → toolName；`toolName == "todo_write"` 时解析 `rendered_result`（或 `result`）为 `{todos:[...]}` 取 `todo_snapshot`。
- `_projectError`：`summary = pickStr(payload,"error","message") ?? "subagent error"`。
- `_make`：`summary` 截断到 `activityTextMaxLen`（`maxLen<=3` 直截，否则保留 `maxLen-3` 加 `"..."`）；`atMs = System.currentTimeMillis()`；`phaseId` 当前值。
- `flushPending(taskId)`：`phaseOpen=false` 并 flush thinking 尾部。

**TranscriptProjector 规则**（对齐 `transcript.py`）：

- `project`：`tool_call` → `chat.tool_call`（`content = name(args)`，`reasoning_content = takePhaseReasoning()`，`extra = {tool_call: info}`）；`tool_result`/`tool_output` → `chat.tool_result`（`success` 同上推导；`content` 取 `summary|rendered_result|result`，都无则 `JsonUtils.safeJsonDumps(info)` 或 toolName；`extra = {tool_result: info}`）；`llm_reasoning` → 仅累积（`phaseOpen` 首次 `phaseId++`）并返回 `Optional.empty()`；`error` → `chat.error`；其它 → `Optional.empty()`。
- `endTurn`：`reasoning = takePhaseReasoning()`，若 `null && !sawReasoning` 则回退 `aggregator.reasoningText().trim()`；`aggregator.isError()` → `chat.error`（`content = output 或 "subagent error"`）；否则 `chat.final`（`content = output`）。
- `seq` 单调递增，跨 turn 延续（对齐 Python `_seq`）。

### 3.8 ⑧ `SubagentComposer` + 事件类型

```java
public final class SubagentRegisterEvent {
    /** 输入（只读）。 */
    public final String language;
    public final List<String> occupiedNames;        // 已被占用的名字（不可再注册）
    private final List<Object> contributed = new ArrayList<>();
    /** 订阅者声明贡献：重名由 composer 过滤。 */
    public void addSpec(Object spec);
    public List<Object> specs();                    // composer 读取
}

public final class SubagentDisposeEvent {
    public final String language;
    public final List<String> presetNames;          // 可被移除的预置名
    private final Set<String> removed = new LinkedHashSet<>();
    /** 订阅者只可移除 presetNames 内的名字（越界忽略并在 composer 侧告警）。 */
    public void remove(String name);
    public Set<String> removedNames();
}

public final class SubagentComposer {
    public static final String PRESET_ORIGIN = "preset";
    public static final String PACKAGE_ORIGIN_PREFIX = "package:";
    public static final String UNKNOWN_PACKAGE_ORIGIN = "extension";

    /** 无 bus 或无订阅者：原样返回；否则按 dispose → register 顺序合成（每个事件独立生效）。 */
    public static List<Object> composeSubagentSpecs(List<Object> specs, EventBus bus,
                                                    String language, Collection<String> reservedNames);
    /** 两个 SubAgentConfig 声明等价性（name + systemPrompt + tools + rails + mcps + subagents + model/backend/promptMode）。 */
    public static boolean sameSubagentDeclaration(Object left, Object right);
    /** 从目录读取 .subagent.json 并解析为 SubAgentConfig 列表（Jackson 单例，失败返回空列表并告警）。 */
    public static List<Object> loadManifest(java.nio.file.Path dir, String language);
}
```

**`composeSubagentSpecs` 语义**（对齐 `subagent_compose.py:113-183`，并适配 Java EventBus 无返回值）：

1. `bus == null` 或 `bus.getSubscribers(SubagentRegisterEvent.class).isEmpty() && bus.getSubscribers(SubagentDisposeEvent.class).isEmpty()` → 原样返回（注意：Java 无法探知“无订阅者时仍要触发”，故以“无订阅者”直接短路，等价于 Python 的无处理器结果）；
2. `roster`：入参 `specs` 中 `origin == null` 的补 `PRESET_ORIGIN`（`SubAgentConfig.setOrigin`）；
3. 名字校验：所有 `registeredSubagentName(spec)` 非空且互不重复，否则 `LOGGER.error` 并原样返回；
4. `presets = roster 中 origin==preset 的名字`；
5. `disposeEvent = new SubagentDisposeEvent(language, presets)` → `bus.publish(disposeEvent)` → `removed = disposeEvent.removedNames() ∩ presets`（订阅者异常由 `DefaultEventBus.dispatchTo` 捕获，事件仍可无贡献）；
6. `composed = roster 去掉 removed`；`occupied = composed 名字 + reservedNames`（去重保序）；
7. `registerEvent = new SubagentRegisterEvent(language, occupied)` → `bus.publish(registerEvent)`；
8. 遍历 `registerEvent.specs()`：名字已在 `retained` → `LOGGER.error("Cannot register duplicate sub-agent {} from {}", name, origin)` 并跳过；`origin == preset` → 改写为 `UNKNOWN_PACKAGE_ORIGIN`；加入 `composed` 与 `retained`；
9. 有增删则 `LOGGER.info("Sub-agent roster updated: added={} removed={}", added, removed)`；返回 `composed`。

**与 Python 的能力差异（必须写明）**：Python 的 `bus.trigger(Event)` 有返回值与 `EventHandlerOps`（sandbox 越界校验、`_package_origin`）；Java `EventBus.publish` 为 `void`（`EventBus.java`），因此事件对象同时承载输入与结果收集器；`resolve_extension_operation` 的 sandbox 校验在 Java 侧降级为“不校验”（§9 待确认 R7）。

### 3.9 类图（Mermaid `classDiagram`）

```mermaid
classDiagram
    direction LR

    class SubagentTypeResolver {
        +normalizeSubagentType(value) String
        +canonicalSubagentKey(value) String
        +registeredSubagentName(spec) String
        +legacyMatches(registeredName, requested) boolean
        +findCandidate(candidates, requested) Candidate
        +resolveSubagentTypeName(parentAgent, requested, allowed) String
    }

    class SubagentStatusKind {
        <<enumeration>>
        PENDING_INIT
        RUNNING
        COMPLETED
        INTERRUPTED
        ERRORED
        CLOSED
        NOT_FOUND
        +wireName() String
    }

    class SubagentStatus {
        <<record>>
        +kind SubagentStatusKind
        +message String
        +errorCode String
        +closeReason String
        +isFinal() boolean
        +pendingInit() SubagentStatus
        +running() SubagentStatus
        +completed(message) SubagentStatus
        +interrupted() SubagentStatus
        +errored(message, code) SubagentStatus
        +closed(reason) SubagentStatus
        +notFound() SubagentStatus
    }

    class StatusChannel {
        -status SubagentStatus
        -version int
        -closed boolean
        +current() SubagentStatus
        +version() int
        +isClosed() boolean
        +newReceiver() StatusReceiver
        +set(next) void
        +close() void
        +awaitChange(seen, timeoutMillis) boolean
    }

    class StatusReceiver {
        -seen int
        +current() SubagentStatus
        +awaitChange(timeoutMillis) boolean
        +waitForFinal(timeoutMillis) SubagentStatus
    }

    class SubagentOp {
        <<sealed interface>>
    }
    class UserInputOp {
        <<record>>
        +query String
        +taskId String
    }
    class ShutdownOp {
        <<record>>
        +reason String
    }

    class SubagentMetadata {
        +subagentId String
        +subagentType String
        +displayName String
        +role String
        +parentSessionId String
        +createdAtNanos long
        +lastUsedAtNanos long
        +currentTaskId String
        +taskDescription String
        +createdAtMs long
        +updatedAtMs long
        +closedAtMs Long
    }

    class SpawnReservation {
        -active boolean
        +commit(metadata) void
        +rollback() void
        +close() void
    }

    class SubagentRegistry {
        -table Map
        -pending int
        +count() int
        +reserveSlot() SpawnReservation
        +register(metadata) void
        +release(subagentId) void
        +touch(subagentId) void
        +findMetadata(subagentId) SubagentMetadata
        +listLive() List
        +lruCandidates() List
    }

    class SubagentInstance {
        +subagentId String
        +subagentType String
        +displayName String
        +role String
        +parentSessionId String
        +agentStatus() SubagentStatus
        +revision() int
        +subscribeStatus() StatusReceiver
        +startWorker() void
        +enqueue(op) void
        +interrupt() boolean
        +shutdown(reason) void
        +isEvictable() boolean
        +isClosed() boolean
        +hasPendingWork() boolean
        +hasActiveTurn() boolean
        +lastOutput() String
        +lastTaskId() String
        +currentTaskId() String
    }

    class SubagentInstanceHooks {
        <<interface>>
        +onChunk(chunk) void
        +onTurnStart(session) void
        +onTurnFinished(session, succeeded) void
        +onStatusChanged(status) void
        +onTurnStreamStart(op) void
        +onTurnStreamEnd(op, aggregator) void
    }

    class SubagentSessionManager {
        +create(params) SubagentInstance
        +find(subagentId) SubagentInstance
        +get(subagentId) SubagentInstance
        +remove(subagentId, reason) SubagentInstance
        +listIds() List
        +restore(params) SubagentInstance
    }

    class SubagentControl {
        -registry SubagentRegistry
        -runningSemaphore Semaphore
        -closedRecords Map
        -turns Map
        -activities Map
        -dispatcher SubagentEventDispatcher
        +spawn(type, query, sid, name, role) SpawnResult
        +waitFor(ids, timeoutMs) WaitResult
        +sendInput(sid, query, interrupt) String
        +close(sid, reason) SubagentStatus
        +resume(sid) ResumeResult
        +cancelAll(reason) List
        +getStatus(sid) SubagentStatus
        +describeOne(sid) Map
        +describeList() Map
        +emitStatusUpdate(sid, session) void
        +hydrate() void
        +flush() void
        +persist() void
        +snapshot(cursor, pageSize) SubagentSnapshot
        +close() void
    }

    class SubagentPersistence {
        <<utility>>
        +SUBAGENTS_KEY String
        +emptyBucket() Map
        +readBucket(session) Map
        +mergeBucket(session, partial) void
        +maxPersistedRecords(maxSubagents) int
        +trimBucket(records, turns, maxRecords, activities) Trimmed
    }

    class TurnOutputAggregator {
        +consume(chunk) void
        +output() String
        +reasoningText() String
        +isError() boolean
    }

    class ActivityProjector {
        +resetForTurn(taskId) void
        +phaseId() int
        +project(chunk, taskId) List
        +flushPending(taskId) List
    }

    class TranscriptProjector {
        +resetForTurn(taskId) void
        +phaseId() int
        +beginTurn(taskId, userQuery) SubagentMessage
        +project(chunk, taskId) Optional
        +endTurn(taskId, aggregator) SubagentMessage
    }

    class SubagentEventDispatcher {
        +offerStatus(projection) void
        +offerActivity(activity) void
        +offerTranscript(message) void
        +awaitIdle(timeoutMillis) boolean
        +close() void
    }

    class SubagentTools {
        <<utility>>
        +buildSubagentTools(parentAgent, language, availableAgents, agentId, allowed) List
    }

    class SubagentSpawnTool
    class SubagentWaitTool
    class SubagentListTool
    class SubagentSendInputTool
    class SubagentCloseTool
    class SubagentResumeTool

    class SubagentControlRegistry {
        <<utility>>
        +getControl(parentAgent, session) SubagentControl
        +releaseForSession(parentAgent, sessionId, reason) void
        +releaseAll(parentAgent, reason) void
    }

    class SubagentComposer {
        <<utility>>
        +composeSubagentSpecs(specs, bus, language, reservedNames) List
        +sameSubagentDeclaration(left, right) boolean
        +loadManifest(dir, language) List
    }

    class SubagentRegisterEvent {
        +language String
        +occupiedNames List
        +addSpec(spec) void
        +specs() List
    }

    class SubagentDisposeEvent {
        +language String
        +presetNames List
        +remove(name) void
        +removedNames() Set
    }

    SubagentStatus --> SubagentStatusKind
    StatusChannel "1" --> "1" SubagentStatus : holds
    StatusChannel "1" --> "0..*" StatusReceiver : creates
    StatusReceiver --> StatusChannel : observes

    SubagentOp <|.. UserInputOp
    SubagentOp <|.. ShutdownOp
    SubagentInstance "1" --> "0..*" SubagentOp : queues
    SubagentInstance "1" --> "1" StatusChannel : owns
    SubagentInstance "1" --> "1" SubagentInstanceHooks : calls
    SubagentInstance --> SubagentMetadata : referenced by

    SubagentRegistry "1" --> "0..*" SubagentMetadata : indexes
    SubagentRegistry "1" --> "0..*" SpawnReservation : issues
    SpawnReservation --> SubagentMetadata : commits

    SubagentSessionManager "1" --> "0..*" SubagentInstance : owns
    SubagentControl "1" --> "1" SubagentRegistry : uses
    SubagentControl "1" --> "1" SubagentSessionManager : uses
    SubagentControl "1" --> "1" SubagentEventDispatcher : emits through
    SubagentControl "1" --> "0..*" SubagentTurn : persists
    SubagentControl --> SubagentPersistence : reads/writes bucket
    SubagentControl --> SubagentInstance : lifecycle

    SubagentInstance --> TurnOutputAggregator : runs per turn
    ActivityProjector --> SubagentInstanceHooks : invoked via
    TranscriptProjector --> SubagentInstanceHooks : invoked via

    SubagentTools --> SubagentSpawnTool
    SubagentTools --> SubagentWaitTool
    SubagentTools --> SubagentListTool
    SubagentTools --> SubagentSendInputTool
    SubagentTools --> SubagentCloseTool
    SubagentTools --> SubagentResumeTool
    SubagentSpawnTool --> SubagentControlRegistry : resolves control
    SubagentWaitTool --> SubagentControlRegistry : resolves control
    SubagentListTool --> SubagentControlRegistry : resolves control
    SubagentSendInputTool --> SubagentControlRegistry : resolves control
    SubagentCloseTool --> SubagentControlRegistry : resolves control
    SubagentResumeTool --> SubagentControlRegistry : resolves control
    SubagentControlRegistry "1" --> "0..*" SubagentControl : caches

    SubagentComposer --> SubagentRegisterEvent : publishes
    SubagentComposer --> SubagentDisposeEvent : publishes
```

---

## 4. 程序调用流程（时序图）

> Mermaid `sequenceDiagram` 全图见 `documents/zh/subagent_runtime_sequence_diagram.mermaid`（包含本节 6 条链路）。

### 4.1 链路 1：`spawn`（父代理立即返回）

```mermaid
sequenceDiagram
    autonumber
    participant LLM as 父ReActAgent(模型调用)
    participant Tool as SubagentSpawnTool
    participant Reg as SubagentControlRegistry
    participant C as SubagentControl
    participant R as SubagentRegistry
    participant M as SubagentSessionManager
    participant I as SubagentInstance
    participant W as subagent-worker
    participant D as SubagentEventDispatcher
    participant PS as 父AgentSessionApi

    LLM->>Tool: invokeInternal({subagent_type, task_description, display_name, role}, {session})
    Tool->>Tool: 校验必填四字段；resolveSubagentTypeName(parentAgent, subagent_type, allowed)
    Tool->>Reg: getControl(parentAgent, session)
    Reg->>Reg: 命中缓存？setParentSession + mergePersistedRecords；否则 new SubagentControl + hydrate()
    Reg-->>Tool: control
    Tool->>C: spawn(type, query, null, displayName, role)
    C->>C: sid = SubagentIds.buildSubagentId(parentSessionId, type, sticky)
    C->>M: find(sid) → 存活则抛 runtimeError("already live")
    C->>C: taskId = newTaskId(); presentation = resolve(...); taskDescription = truncate(query,2000)
    C->>R: reserveSlot()
    alt count >= maxSubagents
        R-->>C: capacityExceeded(used,limit)
        C->>R: lruCandidates() → 逐个 instance.isEvictable()
        C->>C: close(evictedSid, "evicted") → storeClosedRecord + registry.release + persist
        C->>R: reserveSlot() (重试)
    end
    R-->>C: reservation
    C->>M: create(params) → SubagentInstance(workerPool, turnPool, semaphore)
    M->>I: 构造 + 装配 Hooks(onChunk/onTurn*/onStatusChanged) + startWorker()
    C->>R: reservation.commit(metadata)
    C->>I: enqueue(UserInputOp(query, taskId))
    I->>W: scheduleWorker() (CAS workerScheduled) → drainLoop
    C->>D: emitRunningForTurn → describeOne → offerStatus(projection)
    D->>PS: writeStream(OutputSchema("subagent_updated", 0, {subagent_updated:{...}}))
    C-->>Tool: SpawnResult(sid, taskId, PENDING_INIT/RUNNING)
    Tool-->>LLM: ToolOutput.success({subagent_id, sub_session_id, task_id, status})
```

要点：`spawn` 只在“建实例 + 入队”两步用时，**不等 turn**；父会话流已按 `subagent_updated` 发出 `status=running` 的投影（`emitRunningForTurn`）。

### 4.2 链路 2：单 turn 执行（worker → turn → chunk 聚合 → 终态）

```mermaid
sequenceDiagram
    autonumber
    participant W as subagent-worker
    participant I as SubagentInstance
    participant S as Semaphore(maxConcurrentRunning)
    participant T as subagent-turn
    participant Sub as 子Agent(DeepAgent)
    participant TS as turnSession(AgentSessionApi)
    participant AP as ActivityProjector
    participant TP as TranscriptProjector
    participant AGG as TurnOutputAggregator
    participant C as SubagentControl
    participant D as SubagentEventDispatcher
    participant PS as 父AgentSessionApi

    W->>I: drainLoop → poll() = UserInputOp
    I->>I: turnClaimed = true; currentTaskId = op.taskId
    I->>S: acquire()
    I->>I: interruptRequested = false; setStatus(RUNNING) → channel.set + hooks.onStatusChanged
    I->>T: submit(runOneTurn(op))
    I->>T: future.get(turnTimeoutMillis)

    T->>TS: sessionFactory.get() → preRun(Map.of("inputs", inputs))
    Note over TS: AgentSession.preRun → checkpointer.preAgentExecute（恢复历史）
    T->>I: hooks.onTurnStart(session) → KVCache prepareSubagent（亲和开启时）
    T->>TP: beginTurn(taskId, query) → onTurnStreamStart
    TP->>D: offerTranscript(SubagentMessage(role=user, event_type=""))
    D->>PS: writeStream(OutputSchema("subagent_message", ...))

    T->>Sub: stream({query, conversationId: subagentId}, session)
    loop 每个 chunk
        Sub-->>T: chunk (llm_output / llm_reasoning / tool_call / tool_output / answer / error)
        T->>AGG: consume(chunk)
        T->>AP: project(chunk, taskId) → activities
        AP->>D: offerActivity(activity)  (先经 activityReady gate)
        D->>PS: writeStream("subagent_activity", ...)
        T->>TP: project(chunk, taskId)
        TP->>D: offerTranscript(message)
        D->>PS: writeStream("subagent_message", ...)
    end

    T->>AP: flushPending(taskId)（thinking 尾部）
    T->>TP: endTurn(taskId, AGG) → chat.final | chat.error
    T->>I: settleTurn(op, AGG) → 非 error: lastOutput/lastTaskId + COMPLETED；error: ERRORED
    I->>D: onStatusChanged(status) → C.handleInstanceStatusChanged
    D-->>PS: emitStatusUpdate（subagent_updated）
    T->>TS: closeStream()（quiet）
    T->>I: hooks.onTurnFinished(session, succeeded) → KVCache finishSubagent
    T->>S: release()
    I->>I: currentTurn = null; turnClaimed = false
```

### 4.3 链路 3：`wait`（父代理阻塞等待终态）

```mermaid
sequenceDiagram
    autonumber
    participant LLM as 父ReActAgent
    participant Tool as SubagentWaitTool
    participant C as SubagentControl
    participant M as SubagentSessionManager
    participant I as SubagentInstance
    participant RX as StatusReceiver
    participant PS as 父AgentSessionApi

    LLM->>Tool: invokeInternal({subagent_ids:[...], timeout_ms})
    Tool->>Tool: 解析 subagent_ids（兼容 subagent_id 单数）；校验 timeout_ms 为整数（缺省 2400000）
    Tool->>C: waitFor(ids, timeoutMs)
    C->>C: timeoutMs = clamp([10000, 3600000]); deadline = now + timeoutMs
    loop 每个去重 sid
        C->>M: find(sid)
        alt 不存在
            C-->>C: statuses[sid] = NOT_FOUND
        else 存在
            C->>RX: instance.subscribeStatus()
            C->>I: hasPendingWork()?
            alt current.isFinal() && !hasPendingWork()
                C-->>C: statuses[sid] = current（短路）
            else
                C->>RX: waitForFinal(remainingMillis)
                RX->>RX: 循环: while !current.isFinal() → condition.awaitNanos
                RX-->>C: 终态（或超时返回当前状态）
            end
        end
    end
    C->>C: timedOut = any(!isFinal); results = COMPLETED 的 lastOutput; outputFiles = latestAnsweredTurn.outputFile
    C-->>Tool: WaitResult
    Tool->>C: emitStatusUpdate(sid, session) × N
    C->>PS: writeStream("subagent_updated", ...)
    Tool-->>LLM: ToolOutput.success({statuses, results, output_files, timed_out})
```

### 4.4 链路 4：`close`（释放配额 + 关闭实例）

```mermaid
sequenceDiagram
    autonumber
    participant LLM as 父ReActAgent
    participant Tool as SubagentCloseTool
    participant C as SubagentControl
    participant M as SubagentSessionManager
    participant I as SubagentInstance
    participant W as subagent-worker
    participant R as SubagentRegistry
    participant PS as 父AgentSessionApi

    LLM->>Tool: invokeInternal({subagent_id})
    Tool->>C: close(sid, "manual")
    C->>M: find(sid)（缺失 → notFound）
    C->>I: agentStatus() → previous
    alt previous.kind == RUNNING
        C-->>Tool: runtimeError("cannot close running subagent: sid")
    else
        C->>C: metadata.closedAtMs = now
        C->>M: remove(sid, "manual") → 从索引摘除（含 projectors）
        C->>I: shutdown("manual")
        I->>I: interrupt()（取消当前 turn）
        I->>W: enqueue(ShutdownOp("manual")) + scheduleWorker()
        W->>I: _handleShutdown → setStatus(CLOSED("manual")) → channel.close() → closed = true
        C->>C: storeClosedRecord(metadata) + trimClosedRecords(limit=max(maxSubagents*2,1))
        C->>R: release(sid)（配额 -1）
        C->>C: persist() → flush() + parentSession.commit()
        C->>PS: writeStream("subagent_updated", {status:"closed", closed_reason:"manual", lifecycle:"closed"})
        C-->>Tool: previous
    end
    Tool-->>LLM: ToolOutput.success({subagent_id, previous_status})
```

### 4.5 链路 5：`resume`（从 checkpointer 恢复已关闭/已淘汰实例）

```mermaid
sequenceDiagram
    autonumber
    participant LLM as 父ReActAgent
    participant Tool as SubagentResumeTool
    participant C as SubagentControl
    participant CP as Checkpointer
    participant R as SubagentRegistry
    participant M as SubagentSessionManager
    participant I as SubagentInstance
    participant PS as 父AgentSessionApi

    LLM->>Tool: invokeInternal({subagent_id})
    Tool->>C: resume(sid)
    C->>M: find(sid)
    alt 存活且未关闭
        C->>I: hasActiveTurn()? → 无则 setStatus(COMPLETED)（idle 化）
        C-->>Tool: {restored=false, message="Instance is already live; use subagent_send_input directly."}
    else 已关闭或已淘汰
        C->>C: record = closedRecords.get(sid)（miss → mergePersistedRecords() 重查）
        C->>PS: getState("subagents") → records[sid]
        alt 仍无 record 或 record.closed_at 为空
            C-->>Tool: notFound（DEEPAGENT_SUBAGENT_NOT_FOUND）
        end
        C->>CP: CheckpointerFactory.getCheckpointer().sessionExists(sid)
        CP-->>C: boolean
        alt false
            C-->>Tool: notFound
        end
        C->>R: reserveSlot()（含 LRU 淘汰分支）
        C->>M: restore(params) → 复用 create（新实例、新 worker、新 projectors）
        C->>R: reservation.commit(buildMetadataFromRecord(record, taskId=null))
        C->>C: closedRecords.remove(sid)
        C->>I: finalizeResumeIdle → 若 !hasActiveTurn 且状态 ∈ {PENDING_INIT, RUNNING} → setStatus(COMPLETED) → emitStatusUpdate → flush()
        C-->>Tool: ResumeResult{status=COMPLETED, restored=true}
    end
    Tool-->>LLM: ToolOutput.success({subagent_id, status, turn_outcome, restored[, message]})
```

### 4.6 链路 6：动态注册（事件总线 → `composeSubagentSpecs` → DeepAgent 构建）

```mermaid
sequenceDiagram
    autonumber
    participant Ext as 扩展包(订阅者)
    participant Bus as EventBus(EventBusHolder)
    participant HF as HarnessFactory.enrichConfig
    participant CC as SubagentComposer
    participant Dead as 父DeepAgent 构建
    participant T as subagents 列表

    Note over Ext,Bus: 启动期：扩展包 subscribe 两个事件并注册自己的处理逻辑
    Ext->>Bus: subscribe(SubagentDisposeEvent, e -> e.remove("my_preset"))
    Ext->>Bus: subscribe(SubagentRegisterEvent, e -> e.addSpec(mySpec))

    HF->>HF: subagents = new ArrayList<>(config.getSubagents())
    HF->>CC: composeSubagentSpecs(subagents, EventBusHolder.getInstance(), language, [general-purpose])
    CC->>CC: 补齐 origin=preset；校验名字非空且不重复（不通过则原样返回）
    CC->>Bus: publish(SubagentDisposeEvent(language, presetNames))
    Bus->>Ext: remove("my_preset")（订阅者异常由 dispatchTo 捕获）
    CC->>CC: removed = removedNames ∩ presets → composed 去 removed
    CC->>CC: occupied = composed.names + reservedNames
    CC->>Bus: publish(SubagentRegisterEvent(language, occupied))
    Bus->>Ext: addSpec(spec)
    CC->>CC: 遍历 specs：重名 → 跳过；origin=preset → 改 extension；加入 composed
    CC-->>HF: composed 列表
    HF->>HF: injectGeneralPurposeSubagent(subagents, ...)（若开）
    HF->>HF: populateDefaultRails(source, subagents) → runtime 分支: SubagentRail(false, true)
    HF-->>Dead: createDeepAgent → new DeepAgent(...) → ensureInitialized()
    Dead->>T: registerConfiguredRails → SubagentRail.init(agent)
    Note over Dead,T: SubagentRail.init 在 runtime 模式注册 6 个 subagent_* 工具
```

---

## 5. 与现有代码的集成改动点（精确到文件/方法/行号）

### 5.1 `DeepAgent.java`（4727 行，只做 4 处最小改动）

| # | 位置 | 现状 | 改动 |
|---|---|---|---|
| **A** | `findSubagentSpec(String)` `DeepAgent.java:2182-2207` | 三分支循环 + `matchesSubagentName(name, subagentType)` | 改为收集 `List<SubagentTypeResolver.Candidate>`（`SubAgentConfig→agentCard.name`、legacy `SubAgentConfig→getName()`、`DeepAgent→card.name`），一次 `SubagentTypeResolver.findCandidate(candidates, subagentType)` 返回命中的 `spec`（保序：先命中的优先）。`matchesSubagentName`（`:2209-2225`）**保留但内部委托** `SubagentTypeResolver.legacyMatches(name, requested)`；其对 `null` 的处理不变 |
| **B** | `destroy()` `DeepAgent.java:3292-3302` | 5 步销毁（`tmpFileCleaner/rails/tools/taskLoopRuntime/sessionState`） | 在 `runDestructiveStep("taskLoopRuntime", ...)` **之后**新增 `runDestructiveStep("subagentControls", this::releaseSubagentControls)`；新增私有方法 `private void releaseSubagentControls() { SubagentControlRegistry.releaseAll(this, "parent_ended"); }` |
| **C** | `finishStreamSession(DeepAgentSession, AgentSessionApi)` `DeepAgent.java:1973-1981` | `replaceSessionState` → `postRun` → `copyRunState` | 末尾追加 `SubagentControlRegistry.mergeFor(this, session)`（若该 `(agent, sessionId)` 有 control，调用 `mergePersistedRecords()`，幂等，异常吞掉并 debug 日志） |
| **D** | 默认 rail 组装 `DeepAgent.java:3644-3653` | `subagents` 非空时：async→`SessionRail`，否则 `SubagentRail` | 新增最优先判断：`if (config.isEnableSubagentRuntime()) { if (!containsRailType(rails, SubagentRail.class)) rails.add(new SubagentRail(false, true)); } else if (config.isEnableAsyncSubagent()) {...} else {...}`（顺序：runtime > async > sync） |

**`createSubagent`（`DeepAgent.java:2144-2161`）不改**：它先 `toLowerCase` 再 `findSubagentSpec`，而 `findCandidate` 的 `legacyMatches` 含 `equalsIgnoreCase`，结果等价；`instantiateConfiguredSubagent`（`:2227-2232`）的 `normalizedType` 仅用于 `applyParentRuntimeFallbacks` 的 `general-purpose` 判定，不变。

**`getSubagents()`（`DeepAgent.java:3809-3830`）不改**：`SubagentTypeResolver` 与 `SubagentComposer` 直接读取它。

### 5.2 `HarnessFactory.java`

| # | 位置 | 改动 |
|---|---|---|
| **E** | `enrichConfig` `HarnessFactory.java:212-230` | 在 `if (source.isAddGeneralPurposeAgent())` **之前**插入：`subagents = new ArrayList<>(SubagentComposer.composeSubagentSpecs(subagents, EventBusHolder.getInstance(), language, List.of(DeepAgentConfig.GENERAL_PURPOSE_AGENT_NAME)));`（`language` 已由 `:216` 解析） |
| **F** | `populateDefaultRails` `HarnessFactory.java:339-359` | `if (!subagents.isEmpty())` 内先判 `source.isSubagentRuntimeEnabled()` → `addDefaultRailIfAbsent(rails, SubagentRail.class, () -> new SubagentRail(false, true))`；再判 async → `SessionRail`；否则 `SubagentRail` |
| **G** | `buildEffectiveConfig` `HarnessFactory.java:284-324` | 追加 `.isSubagentRuntimeEnabled(source.isEnableSubagentRuntime())`（与 `.isAsyncSubagentEnabled(source.isEnableAsyncSubagent())` 同行风格，`:304`） |

> 注意 `addDefaultRailIfAbsent` 的第三个参数是 `Supplier`（`HarnessFactory.java:341` `SecurityRail::new`），因此新分支用 lambda `() -> new SubagentRail(false, true)`。

### 5.3 `SubagentRail.java`（199 行）—— 第三模式（runtime）

| 位置 | 现状 | 改动 |
|---|---|---|
| 字段 `:35-39` | `enableAsyncSubagent`、`registeredToolNames`、`toolkit`、`availableAgentsDescription`、`language` | 新增 `private final boolean enableSubagentRuntime;`、`private List<Tool> registeredTools = new ArrayList<>();` |
| 构造器 `:41-48` | 无参 → `this(false)`；`SubagentRail(boolean enableAsyncSubagent)` | 保留两个旧构造器；新增 `public SubagentRail(boolean enableAsyncSubagent, boolean enableSubagentRuntime)`，两个旧构造器分别转发 `this(false,false)` / `this(enableAsyncSubagent,false)`。`setPriority(95)` 不变 |
| `init(DeepAgent)` `:51-70` | `subagents.isEmpty()` 早退；async 模式 3 个 session 工具名；sync 模式 `task_tool` | 新增 **runtime 分支（最优先）**：`if (enableSubagentRuntime) { toolList = SubagentTools.buildSubagentTools(agent, language, availableAgentsDescription, agentId, null); for (Tool t : toolList) { agent.registerTool(t); } registeredToolNames = 6 个 name; registeredTools = toolList; return; }`。注意 `availableAgentsDescription` 复用现有 `buildAvailableAgentsDescription`（`:109-121`）以保证提示串一致 |
| `uninit(DeepAgent)` `:72-80` | 清空 `registeredToolNames`/`availableAgentsDescription`，async 清 `sessionToolkit` | runtime 分支追加：`for (Tool t : registeredTools) agent.unregisterTool(t.getCard().getName()); registeredTools.clear(); SubagentControlRegistry.releaseAll(agent, "rail_uninit");` |
| `beforeModelCall(CallbackContext)` `:82-95` | async→`session_tools_section`；sync→`task_tool_section`；都放 `available_agents`、`subagent_tool_names` | runtime 分支：`ctx.put("subagent_tools_section", SubagentToolsSection.buildSubagentToolsSection(lang))`；仍放 `available_agents` 与 `subagent_tool_names`（= 6 个 name，按 `registeredToolNames` 顺序） |
| `getRegisteredToolNames()` `:101-103` | 返回拷贝 | 不变（runtime 模式下返回 6 个名） |

**回归证明**：新增的 `enableSubagentRuntime` 默认 `false`（构造器与 `DeepAgentConfig` 默认值），因此 `SubagentRailPythonParityTest:93/183/204-206/240` 与 `SessionRail` 相关断言逐条不受影响。若 `enableSubagentRuntime==true` 且 `enableAsyncSubagent==true`，runtime 优先（与 Python `subagent_rail.py:82-102` 的 `_runtime_mode` 优先一致）。

### 5.4 `TaskTool.java`（729 行）—— 委托策略

| 位置 | 改动 |
|---|---|
| `invokeInternal` `TaskTool.java:154-175` 入口 | ① 在 `parentAgent == null` 早退之后、`requiredString` 之后：`subagentType = SubagentTypeResolver.resolveSubagentTypeName(parentAgent, subagentType, null);`（无 allowed 集合 → 只做“变体→已注册名”，不改写其他行为）；② 之后判断 `isRuntimeMode()`（`parentAgent != null && parentAgent.deepConfig() != null && parentAgent.deepConfig().isEnableSubagentRuntime()`）：为真 → `return runtimeDelegate(parentSession, subagentType, taskDescription, extraInputs, kwargs)`，否则走既有逻辑 |
| 新增 `runtimeDelegate(...)` | `control = SubagentControlRegistry.getControl(parentAgent, parentSession)`；`SpawnResult r = control.spawn(subagentType, taskDescription, null, null, null)`；`WaitResult w = control.waitFor(List.of(r.subagentId()), null)`；返回 `ToolOutput.success(Map.of("output", w.results().getOrDefault(sid, ""), "agent_id", r.subagentId()))`；`statuses` 非 `COMPLETED` 时按 `status.kind()` 转失败信息（`ToolOutput.failure(msg)`，对齐既有“error → failure”语义，`:267-271`）；不写 `pendingTasks`（runtime 模式不使用 interrupt/resume 的 pending 语义；该语义由 `subagent_send_input/interrupt` 承担） |
| 其余 | 全部不动：`withTaskTimeout`（`:77-89`）、`createTaskTool`（`:141-152`）、`buildSubSessionId`（`:91-118`）、`scopeSubSessionId`（`:134-138`）、`spawnSubagent/invokeSubagent/invokeSubagentWithStream/consumeStreamChunk/forwardChunkToParent/buildSubagentInputs/extractExtraInputs/buildSubSession/interruptResult*(:222-675)`、`PendingTask`/`PendingTaskKey`（`:695-728`） |

**说明**：`runtimeDelegate` 是**新增独立方法**，不修改既有方法体，因此 `TaskToolPythonParityTest` / `TaskToolInterruptResumeTest` / `SubagentIssueReproTest` 的断言路径完全保留（这些测试均不打开 `isSubagentRuntimeEnabled`）。`runtimeDelegate` 的 `{output, agent_id}` 形状对齐 `resultData`（`:632-637`）。

### 5.5 其余接入点

| 文件 | 位置 | 改动 |
|---|---|---|
| `StatusCode.java` | `:131-135` 之后 | 新增三码（见 §7.2） |
| `StatusMapping.java` | `MANUAL_OVERRIDES` 静态块 `:87-113` | **默认不改**。可选：追加 `putIfExists(overrides, "DEEPAGENT_SUBAGENT_NOT_FOUND", "AgentError");` 等三条（`putIfExists` 已存在，见 `:165-172`）使三码统一为 `AgentError`；理由与差异见 §7.2 |
| `DeepAgentConfig.java` | `:83-108` 附近 | 新增 `@Builder.Default private boolean isSubagentRuntimeEnabled = false;`；`DeepAgentConfigBuilder` 增加 `enableSubagentRuntime(boolean)`（对齐 `:231-232` 的 `enableAsyncSubagent`） |
| `SectionName.java` | `:21` 附近 | 新增 `public static final String SUBAGENT_TOOLS = "subagent_tools";` |
| `SubagentToolsSection.java`（新增） | `harness/prompts/sections/` | `public static PromptSection buildSubagentToolsSection(String language)`：返回 `new PromptSection(SectionName.SUBAGENT_TOOLS, Map.of(language, text), 85)`（对齐 `TaskToolSection.buildTaskSection` `:82-87`） |
| `ToolMetadataRegistry.java` | 静态块 `:27-67`（最后一条注册在 `:66`，其后是闭合 `}`） | 追加 6 行 `registerBuiltinProvider(new SubagentToolsPromptToolProviders.SubagentSpawnMetadataProvider());` …（**不注册 `task_tool`**，见 §7 约束 C2） |
| `SubagentToolsPromptToolProviders.java`（新增） | `harness/prompts/tools/` | 6 个 `ToolMetadataProvider` 实现；描述与 schema 移植 Python `prompts/tools/subagent_tools.py:1-300`（含 `{available_agents}` 占位、`required: [subagent_type, task_description, display_name, role]`） |
| `SubAgentConfig.java` | 字段区 `:130` 附近 | 新增 `private String origin;`（composer 的 `preset`/`package:*`/`extension` 标记） |

### 5.6 兼容开关（可回退）

| 开关 | 默认 | 作用 | 回退 |
|---|---|---|---|
| `DeepAgentConfig.isSubagentRuntimeEnabled` | `false` | 打开 runtime 模式：6 个 `subagent_*` 工具注册、`SubagentRail(false,true)`、`TaskTool` 走 `runtimeDelegate`、`HarnessFactory` 走 composer | 置回 `false`（或删 `enableSubagentRuntime()` 调用）即回到今日行为 |
| `SubagentRuntimeConfig.enableLruEviction` | `true` | 满额时是否 LRU 淘汰 | `false` → 满额直接抛 `capacityExceeded` |
| `SubagentRuntimeConfig.enableActivityStream` | `true` | 是否发 `subagent_activity` | `false` → 不建 `ActivityProjector`/不发事件（仍持久化） |
| `SubagentRuntimeConfig.enableTranscriptStream` | `true` | 是否发 `subagent_message` | `false` → 不建 `TranscriptProjector` |
| `SubagentRuntimeConfig.maxSubagents / maxConcurrentRunning / turnTimeoutMs` | `10 / 5 / 2_400_000` | 配额 / 并发 / 单 turn 超时 | 配置可调 |
| `SubagentRail` 构造器 | 旧构造器不变 | 三模式选择 | 回到旧构造器 |

### 5.7 改动面汇总（文件数 / 行数估算）

| 类型 | 数量 |
|---|---|
| 新增主代码文件 | **53** = `subagent_runtime` 包 51（顶层 16 / model 14 / status 4 / project 3 / events 4 / tools 7 / compose 3，与 §2.1 目录树逐条对应）+ 包外 2（`SubagentToolsSection`、`SubagentToolsPromptToolProviders`） |
| 新增测试文件 | 12（见 §2.3） |
| 修改现有文件 | **10**（默认改 9：`StatusCode`、`DeepAgentConfig`、`DeepAgent`、`HarnessFactory`、`SubagentRail`、`TaskTool`、`SectionName`、`ToolMetadataRegistry`、`SubAgentConfig`；`StatusMapping` 为**可选项**，见 §7.2。§2.4 表 12 行 = 10 修改 + 2 新增） |
| 修改行数估算 | `DeepAgent` ~35、`HarnessFactory` ~15、`SubagentRail` ~45、`TaskTool` ~30、其余 ~20 = **~145 行** |

---

## 6. 线程模型与并发安全

### 6.1 谁持有线程、谁不阻塞

- **父线程（调用 `spawn/sendInput/close/resume`）**：只做「建实例 + `ops.offer` + `scheduleWorker`」，耗时 ≈ 建 `SubagentInstance` 对象 + `registry` 同步操作，**不等 turn**。`spawn` 的返回时间与子代理执行时长无关（对应验收“spawn 后立即返回”）。
- **父线程（调用 `waitFor`）**：唯一阻塞点，阻塞形态是 `ReentrantLock.lockInterruptible` + `Condition.awaitNanos`，超时由 deadline 保证；不 busy-wait、不轮询。
- **`subagent-worker`（每 control 一份池，上限 `maxSubagents`）**：每个实例的串行 op 循环；等并发槽（`Semaphore.acquire()`）也发生在这里，所以“排队等槽”不会占用父线程或 `subagent-turn` 线程。
- **`subagent-turn`（每 control 一份池，上限 `maxConcurrentRunning=5`）**：真正跑 `DeepAgent.stream(inputs, turnSession)`。turn 内会用到 `DeepAgent` 的 `STREAM_EXECUTOR`/`INVOKE_EXECUTOR`（`DeepAgent.java:153-159` 有界模块池），不额外建池。
- **`subagent-events-<sid8>`（每 control 1 条）**：串行写父会话流。

**死锁/阻塞风险评估**：

| 风险 | 分析 | 措施 |
|---|---|---|
| worker 等 `Semaphore` 时父线程 `close` 该实例 | `close` 要求 `previous.kind != RUNNING`；等槽期间状态为 `PENDING_INIT`（`turnClaimed=true`，`currentTurn==null`）→ `close` 允许 → `shutdown` 向队列尾部投 `ShutdownOp`。worker 拿到槽后会先执行排在前面的 `UserInputOp` | **可接受**（与 Python 相同）。为防饿死，`shutdown()` 在 `interrupt()` 后会 `ops.clear()` 未开始的 `UserInputOp`，再 `offer(ShutdownOp)`（Python 不 clear，Java 侧加强，§9 R5） |
| `waitFor` 永久阻塞 | deadline 强制 `awaitNanos` 不超 `remainingMillis`；`remaining<=0` 直接读 `current()` | deadline 计算 + `waitForFinal(0)` 立即返回 |
| turn 内部再把子代理当工具调（嵌套） | 内层 `SubagentControl` 独立（不同 `parentAgent`/`sessionId`），池/信号量独立 | 嵌套深度受 `maxSubagents`/`maxConcurrentRunning` 与 turn 超时共同约束；超时由内层各自的 timer 触发 |
| `Semaphore` 泄漏 | `acquire()` 与 `release()` 在同一 `try/finally` | `handleUserInput` 的 finally 里 `release()` |
| `close()` 与 `evictable` 判定竞态 | `isEvictable()` 在 `registry` 锁内遍历，`close` 也走同一 control 锁 | `SubagentControl` 方法级 `synchronized`（见 6.5） |

### 6.2 父会话流并发写（唯一写入口）

- 所有 `subagent_updated`（`emitStatusUpdate`）、`subagent_activity`、`subagent_message` 均经 `SubagentEventDispatcher.offerXxx`；dispatcher 内部单线程消费，**串行**调用 `parentSession.writeStream(...)`。
- 队列语义：
  - `status` / `transcript`：`LinkedBlockingQueue`（容量 1024）—— 不丢弃；满时 `offer` 返回 false 则仅告警（极端背压，不变字节丢弃）。
  - `activity`：`ArrayDeque` 上限 `activityQueueSize`（默认 256），满则移除最旧并 `dropped++`；随后活动事件（若 `dropped > 0`）在 `truncated` 标记上带累计 `dropped`。
- 容错：每次 `writeStream` 用 `try/catch (Exception)`；`consecutiveFailures++`，`>= 3` 时置 `disabled=true` 并记 `warn`，之后该通道路由为空操作（对齐 Python `_MAX_CONSECUTIVE_FAILURES=3`）。
- 顺序保证：`subagent_updated(status=running)` 先于该 turn 的首个 `subagent_activity`。实现方式沿用 Python 的 **activity gate**：`(sid, taskId)` 未 `activityReady` 时，`handleActivity` 把活动放进 `pendingActivities`，`emitStatusUpdate` 成功写流后再 `markActivityReady` 并按序 `dispatchActivity` 重放。

### 6.3 跨线程 ThreadLocal 处理

Python 单事件循环无需处理；Java 必须显式处理。三个 ThreadLocal 会在 worker/turn 线程上读到空值：

| ThreadLocal | 位置 | 处理 |
|---|---|---|
| `SessionContextHolder.CURRENT_SESSION` | `core/session/SessionContextHolder.java:16-45` | turn 执行体进入时 `SessionContextHolder.setCurrentSession(turnSession)`，`finally` 里 `restoreCurrentSession(previous)`（`previous = getCurrentSession()` 先保存）；对齐 `LocalFunction.java:117-127` / `AbilityManager.java:745-769` 的 save/restore 模式 |
| `TenantContextHolder.CURRENT_TENANT` | `core/multitenant/TenantContextHolder.java:14-56` | 若 `parentSession.getTenantContext()` 非空（`AgentSessionApi.java:197`），turn 开始 `setCurrentTenant(ctx)`，`finally` `clearCurrentTenant()`（对齐 `DeepAgent.java:1755-1763` 的租户包裹写法） |
| `Config.WORKFLOW_SESSION_VARS` | `core/session/config/Config.java:22` | worker 线程（`drainLoop`）首次进入时 `WORKFLOW_SESSION_VARS.set(new HashMap<>())`，线程退出（池线程复用）时**不清理会污染下一个任务** → `finally` `WORKFLOW_SESSION_VARS.remove()` |
| `LoggingUtils` MDC | `AgentSession.preRun` 会 `LoggingUtils.setSessionId(getSessionId())`（`AgentSession.java:256`） | turn 已自然设置；worker 线程可额外 `LoggingUtils.setSessionId("subagent-worker:" + subagentId)` 便于日志归因（可选） |
| `RunBudgetContext` | `AbilityManager.java:1124` 用 `RunBudgetContext.currentRemainingSeconds()` | 若父调用线程已设 run budget，worker 线程读不到 → **不继承**（子代理是独立请求；见 §9 R6） |

**注意点（必写进实现注释）**：`SessionContextHolder` 存的是**对象**，务必放 `turnSession`（`AgentSessionApi`），不是 `DeepAgent`；`SessionContextHolder.resolveSessionId(Object)` 用 `getSessionId()`（`SessionContextHolder.java:44`），所以放 `AgentSessionApi` 是正确类型。

### 6.4 状态乱序防护

| 乱序场景 | 防护 |
|---|---|
| turn A 完成写 `COMPLETED`，同时 `sendInput` 已经把状态写回 `PENDING_INIT` | 状态只经 `StatusChannel.set`（锁内 `status=next; version++`），写顺序 = 调用顺序。`sendInput` 在 `enqueue` **之后**才 `set(PENDING_INIT)`；worker 取到 op 才置 `RUNNING`，因此“`COMPLETED`→`PENDING_INIT`→`RUNNING`”的可见顺序由锁串行化保证，不会出现 `PENDING_INIT` 晚于 `RUNNING` |
| 终态回调把已推进的状态覆盖 | `_handle_user_input` 的异常/超时分支都先判 `!status.current().isFinal()` 再 `setStatus(ERRORED)`；`_on_turn_cancelled` 同（对齐 `instance.py:210-228`） |
| `emitStatusUpdate` 的生命周期字段与终态不一致 | `describeOne` 每次从 `instance.agentStatus()` 现取，不缓存 |
| activity 抢先于 `subagent_updated(running)` 到达给客户端 | activity gate（§6.2）：`emitRunningForTurn` → `emitStatusUpdate` → 检查投影 `status=="running"` → `markActivityReady` → 重放 `pendingActivities` |
| `turns` / `activities` 的 `seq` 因为并发 `appendTurn` 重复 | `appendTurn` / `dispatchActivity` 都在 control 的锁内（同一 monitor），`turnSeq[sid]++` / `activitySeq[sid]` 单调；同时按 `taskId` 去重（`existing.stream().anyMatch(t -> t.taskId().equals(taskId))`） |
| `flush()` 与 `hydrate()`/`mergePersistedRecords()` 交错读到旧 bucket | `mergePersistedRecords` 的 `mergedRecordsMarker=(identityHashCode(session), revision)` 只在 revision 变化时才重读；`flush` 写 `revision=old+1` 且整个读改写在同一锁内 |
| worker 线程退出丢唤醒 | `drainLoop` 在 CAS 复位 `workerScheduled=false` 后**复查** `!ops.isEmpty() \|\| closed`，若非空则重新 CAS 并继续 |
| `interrupt()` 后 turn 线程仍写流 | `finalizeTurn` 在 `finally` 中执行；turn 线程被中断时 `writeStream` 仍可能发生，但 dispatcher 串行化，不会写坏父流 |

### 6.5 锁与同步约定（避免嵌套锁死锁）

| 锁 | 保护对象 | 规则 |
|---|---|---|
| `SubagentControl.monitor`（`synchronized` 方法或 `ReentrantLock`） | `closedRecords / turns / turnSeq / activities / activitySeq / activityReady / pendingActivities / hydrated / marker` | **不在持锁时调用** `instance.shutdown()`（可能等 30s）与 `parentSession.commit()`（I/O）→ `close()`/`persist()` 分段：锁内改状态、锁外做 I/O（模式：先算、再外调、再回锁） |
| `SubagentRegistry`（自身 `synchronized`） | `table / pending` | 只做内存操作，快进快出；**不**在锁内调 control 方法 |
| `StatusChannel`（`ReentrantLock`） | `status / version / closed` | `awaitChange` 用 `awaitNanos`；`set/close` 只 `signalAll`，不做回调（回调在锁外，由调用方 `_setStatus` 在 `set` 之后调 `onStatusChanged`） |
| `SubagentInstance`（`synchronized` 小段） | `closed / currentTurn / turnClaimed / workerScheduled / ops` | 临界区只做字段读写与 `ops.offer` |
| `SubagentEventDispatcher`（自身锁 + 队列） | 两个队列 + `disabled/dropped` | 消费者线程唯一；`awaitIdle` 用 `Condition`（供测试） |

**避免锁顺序倒置**：全仓固定顺序 = `Control → Registry → Instance → Instance.ops`（`StatusChannel` 内部锁只在 `Instance` 内被调用，且不回调外部）。`StatusReceiver.awaitChange` 只持 `StatusChannel` 锁，不持其他锁。

### 6.6 取消与超时的精确行为

| 动作 | 实现 | 结果 |
|---|---|---|
| turn 超时 | `future.get(turnTimeoutMillis)` 抛 `TimeoutException` | `setStatus(errored("turn timeout", "TIMEOUT"))`；`ReActAgent.requestCancel(turnSession)`（`ReActAgent.java:3193`，协作：清模型迭代器 + 置 `StreamCancellation`）；`future.cancel(true)`（硬中断） |
| `sendInput(..., interrupt=true)` | `instance.interrupt()`：`interruptRequested = true` + `requestCancel(turnSession)` + `future.cancel(true)` | turn 线程在中断点抛出 → `_handle_user_input` 捕获取消 → `INTERRUPTED()`（不重抛）；然后新 op 从队首继续 |
| `instance.interrupt()` 返回 false | 无 `currentTurn` 或已 done | `sendInput` 忽略返回值继续入队 |
| `shutdown(reason)` | `interrupt()` → `ops.clear()`（清未开始的 `UserInputOp`）→ `offer(ShutdownOp)` → 等 `workerDone`（最长 30s） | `CLOSED(reason)` → `channel.close()` → `closed=true`；`workerDone` 超时告警不抛 |
| `cancelAll(reason)` | 遍历 `listIds()`：`evictFromMemory(sid, reason, persist=false)`，失败仅告警 | 全部关闭后一次 `persist()` |
| 父代理中止（`DeepAgent.requestAbort`，`DeepAgent.java:1986-1997`） | **不做联动**（Java `requestAbort` 只对 task loop 与 inner streaming session 生效） | 见 §9 R3 待确认 |

### 6.7 资源回收

- `SubagentControl.close()`（`AutoCloseable`）：`cancelAll("parent_ended")` → `persist()` → `dispatcher.close()`（等排空，最长 5s）→ `workerPool.shutdown()` / `turnPool.shutdown()`（`OpenJiuwenExecutors.shutdown`）→ 等终止最长 5s，超时 `shutdownNow`。
- `DeepAgent.destroy()`：`releaseSubagentControls()` → `SubagentControlRegistry.releaseAll(this, "parent_ended")`（内部 `control.close()`，`IsolatedActions` 隔离，单实例失败不影响其他步骤，对齐 `DeepAgent.java:3315-3320` 的 `runDestructiveStep` 语义）。
- `SubagentSessionManager.remove` → `instance.shutdown` → worker 线程退出（池线程归还，不泄漏）。

### 6.8 并发安全的可测试性约定

为让 §8 的单测不依赖 `Thread.sleep`，下列行为必须有**可观测锚点**：

| 锚点 | 形式 | 用途 |
|---|---|---|
| `StatusChannel.awaitChange(seenVersion, timeoutMs)` | 返回最新 `SubagentStatus` | 测试等待状态跃迁（不轮询 sleep） |
| `SubagentEventDispatcher.awaitEventsIdle(timeoutMs)` | 增加 `Condition` 唤醒 | 测试断言“父流已写完” |
| `SubagentControl.awaitQuiescent(timeoutMs)`（`@VisibleForTesting` 语义，仅测试用 public） | 所有 worker 空闲且队列空 | 测试断言 turn 已结算 |
| `SubagentInstance.turnCount()` / `lastOutput()` | 只读快照 | 断言 turn 次数与输出 |
| `SubagentRegistry.snapshot()` | 不可变视图 | 断言配额回收 |

---

## 7. 约束与规范

### 7.1 硬性约束（实现必须遵守）

| 编号 | 约束 | 说明 |
|---|---|---|
| **C1** | **禁止 `rm -rf`**；禁止 `git push` | 任何清理动作使用受控路径删除（`Files.deleteIfExists`）或 `mvn clean`；提交只在本地 |
| **C2** | **不向 `ToolMetadataRegistry` 注册 `task_tool`**（也不新增 `sessions_*` 元数据） | 现状：`ToolMetadataRegistry` 静态块（`:27-67`）没有 `task_tool`/`sessions_*`；`TaskToolPromptToolProviders`/`SessionToolsPromptToolProviders` 存在但**未被引用**。若此时补上 `task_tool` 元数据，`AbstractHarnessTool.toolCard(...)`（`:38-60`）查表成功后会用 registry 的 schema 覆盖现有空 schema，导致 `AgentModeRail.PlanModeTaskTool`（`:341-365`）与正式 `TaskTool` 的 tool 声明不一致（回归红线 §0.2 第 5 条）。因此**只注册 6 个新的 `subagent_*` provider** |
| **C3** | 不改动无关文件 | 只允许改 §2.4 列出的 10 个既有文件 + §2.2 新增文件；`.trae/`、`.workbuddy/`、`examples/**/args/` 等未跟踪目录不得触碰（`git status` 已有脏项，保留） |
| **C4** | 测试类名/方法名不得含 issue 编号 | 不用 `Issue123`/`repro_456` 之类命名；用行为描述名（如 `spawnReturnsImmediately`） |
| **C5** | 代码注释简洁，不得引用 issue | 注释只写“为什么/约束”，不写 `see #123`；不写大段 Javadoc 复述代码 |
| **C6** | 最小改动 `DeepAgent.java` | 只允许 §5.1 的 A/B/C/D 四处；不搬移、不重构现有方法；新增方法放在类尾部 |
| **C7** | 不得伪造结论 | 所有对现有代码的判断必须给出 `文件:行号`；实现期间若发现行号漂移，以实际为准并在 PR 描述中说明 |
| **C8** | 新增文件不用 Lombok | 依仓库 `AGENTS.md`：显式手写 getter/setter/builder（`SubagentRuntimeConfig`、`SubagentInstanceParams` 用静态 `Builder` 内部类） |
| **C9** | 线程池只用 `OpenJiuwenExecutors` | 禁止 `Executors.newCachedThreadPool/newFixedThreadPool`（`AGENTS.md`）；用 `newBoundedModulePool(prefix, max, queue, isDaemon)`（`:162-176`）/`newSingleThreadExecutor`（`:228`） |
| **C10** | UTF-8 + 4 空格缩进；不重新格式化既有文件 | 改动区块外不得有格式 diff（避免 review 噪音） |
| **C11** | 不引入新第三方依赖 | 只用现有栈：JDK 17、Jackson（单例 `JsonUtils`）、JUnit Jupiter 6.0.3（`core/pom.xml:54, 339-347`）、Mockito 5.14.2（`:55, 351-362`）、AssertJ 3.27.7（`:57, 368-372`） |
| **C12** | 日志 | `private static final Logger LOG = LoggerFactory.getLogger(X.class);` 风格；高频 chunk 路径**不**打 info；只在状态终态/异常/淘汰时打 |
| **C13** | 默认关闭 | `isSubagentRuntimeEnabled` 默认 `false`；凡不打开该开关的既有测试必须维持既有行为 |
| **C14** | 明确报告实际运行过的检查 | 实现完成后报告实际执行的 `mvn -pl core test` 结果与失败条目，不只说“应该没问题” |

### 7.2 新增错误码（复用 Python 同名同号，`StatusCode.java:148` 之后）

**核实结论（重要）**：

| 事实 | 出处 |
|---|---|
| Java `StatusCode` **完全没有** `DEEPAGENT_*` 段（`grep -c DEEPAGENT StatusCode.java` = 0）；`Agent Orchestration 120000–129999` 段实际只用到 `120004`（`StatusCode.java:131-135`）与 `123000–123010`（`:138-148`），中间 `123011–123999` 全空 | `StatusCode.java:128-148` |
| Python 参考实现已有现成三码，位于 `# DeepAgent 123020 - 123039` 段 | `openjiuwen/core/common/exception/codes.py:223-235` |
| Python 名与文案：`DEEPAGENT_SUBAGENT_NOT_FOUND=(123029,"subagent instance not found, reason: {error_msg}")`、`DEEPAGENT_SUBAGENT_CAPACITY_INVALID=(123030,"subagent capacity invalid, reason: {error_msg}")`、`DEEPAGENT_SUBAGENT_RUNTIME_ERROR=(123031,"subagent runtime error, reason: {error_msg}")` | `codes.py:233-235` |
| Python 未对这三码写 `_MANUAL_OVERRIDES`（`_MANUAL_OVERRIDES_RAW` 只有 `DEEPAGENT_LOAD_AGENT_TEMPLATE_ERROR`）。按 `KEYWORD_RULES` 逐条模拟（keyword 优先于 range，`status_mapping.py:105-113`）：`DEEPAGENT_SUBAGENT_NOT_FOUND` 无关键词命中 → 落 `RANGE_RULES 120000-129999` → **`AgentError`**；`DEEPAGENT_SUBAGENT_CAPACITY_INVALID` 含 `INVALID`（第 1 组）→ **`ValidationError`**；`DEEPAGENT_SUBAGENT_RUNTIME_ERROR` 含 `RUNTIME`（第 5 组）→ **`ExecutionError`**。即 **Python 三码分别是 `AgentError` / `ValidationError` / `ExecutionError`，不统一** | `status_mapping.py:44-56, 62-77, 105-113`（已用脚本按同一规则实测确认） |
| Java `StatusMapping.KEYWORD_RULES`（`:18-26`）与 Python 同构（第 1 组含 `INVALID`、第 5 组含 `RUNTIME`），故**不加 override 时 Java 结果与 Python 完全一致**（`AgentError` / `ValidationError` / `ExecutionError`） | `StatusMapping.java:18-26, 145-163` |

**决策**：**新增三码，编号与名字逐字照搬 Python（123029/123030/123031）**，插在 `StatusCode.java:148`（`AGENT_CONTROLLER_EVENT_QUEUE_ERROR`）之后的空档里，并加段注释 `// DeepAgent 123020 - 123031`（与 Python 段注释一致，便于双向对照）：

```java
// DeepAgent 123020 - 123031（与 Python codes.py:223-235 对齐；120000–129999 属 AgentError 区间）
DEEPAGENT_SUBAGENT_NOT_FOUND(123029, "subagent instance not found, reason: {error_msg}"),
DEEPAGENT_SUBAGENT_CAPACITY_INVALID(123030, "subagent capacity invalid, reason: {error_msg}"),
DEEPAGENT_SUBAGENT_RUNTIME_ERROR(123031, "subagent runtime error, reason: {error_msg}"),
```

- 编号理由：① 与 Python **同号同名**，跨语言日志/告警可直接对齐；② `120005–120009` 虽空闲，但属于 `Agent Orchestration - ReAct Agent` 子段（`120000-120999`），塞 subagent 码会造成语义混淆；③ `123029-123031` 在 Java 侧确认未被占用（已 grep `1230xx`/`1231xx`）。

- `StatusMapping`：本期**不写 override**（保持与 Python 的隐式结果一致：`AgentError` / `ValidationError` / `ExecutionError`）。备选方案（若评审要求三码统一为 `AgentError`）：在 `MANUAL_OVERRIDES` 静态块（`:87-113`）追加 3 行 `putIfExists(overrides, "DEEPAGENT_SUBAGENT_NOT_FOUND", "AgentError");` 等；这样与 Python 的隐式结果出现差异（见 §9 R10 / Q11），**默认不做**。
- 遍历 `StatusCode.values()` 的三个既有测试已逐一核实，**均不会被新增码破坏**：
  - `ErrorInfrastructureTest.java:100-106`（`buildStatusExceptionMapCoversAllCodes`）只断言 `map.containsKey(status)` → 新增码自动纳入 → 仍绿。
  - `ErrorTest.java:302-308`（`testBuildStatusExceptionMap`）同上，只查 containsKey → 仍绿。
  - `StatusCodeMissingTest.java:78-83` 是 `@Disabled`（对应 Python 跳过写文档），且只断言 `codes[0] == SUCCESS`；新增码插在 `:148` 之后、不改变枚举首位 → 无影响。
  - 依赖枚举序号或全量文本快照的测试：已 grep `ordinal()`（仅 `ProgressContractTest`/`SeverityTest`，与本枚举无关）→ **不需要改任何既有测试**。
- 错误码使用约定：`SubagentErrors.notFound(sid)` → `ErrorHelper.buildError(StatusCode.DEEPAGENT_SUBAGENT_NOT_FOUND, "subagent_id", sid)`（`ErrorHelper.buildError(status, String... kvPairs)` 见 `ErrorHelper.java:23-33`，键 `{error_msg}` 由模板注入）；`capacityExceeded(used, limit)` → `CAPACITY_INVALID` + `"used"/"limit"`；`runtimeError(reason, cause)` → `buildError(status, reason, null, cause, Map.of("error_msg", reason))`（5 参重载 `:34-36`）。
- 参数校验失败的“非 200 业务错误”在 Python 侧用 `TOOL_SESSION_TOOL_INVOKED`（Java 无对应码，见 §9 R8）→ Java 侧统一用 `DEEPAGENT_SUBAGENT_RUNTIME_ERROR`，由 `SubagentTools` 参数校验 helper 抛出。

### 7.3 命名与包约定

- 包前缀 `com.openjiuwen.harness.subagent_runtime`（与 Python 模块名一致，便于双向对照）；子包 `model / status / project / events / tools / compose`。
- 工具类名沿用 Python 名（`SubagentSpawnTool` 等），与既有 `TaskTool`/`SessionsSpawnTool` 风格一致。
- 事件类型名沿用 Python `subagent.register` / `subagent.dispose` 常量值（与 `core/events/builtins/event_types` 的命名法一致），Java 类名 `SubagentRegisterEvent` / `SubagentDisposeEvent`。
- 新增常量集中在 `SubagentRuntimeConfig`（默认值全部标注 Python 出处），禁止在业务代码里散落魔数。

---

## 8. 测试策略

### 8.1 测试栈核查

| 项 | 事实 | 出处 |
|---|---|---|
| JUnit | Jupiter **6.0.3** | `core/pom.xml:54`（属性）/ `:339-347`（`junit-jupiter`） |
| Mockito | 5.14.2 | `core/pom.xml:55`（属性）/ `:351-362`（`mockito-core` / `mockito-junit-jupiter`） |
| AssertJ | 3.27.7 | `core/pom.xml:57`（属性）/ `:368-372`（`assertj-core`） |
| 既有可复用 Fake | `TaskToolPythonParityTest` 的 `FakeParentAgent`（`:208-226`）、`FakeSubagent`（`:243-265`）、`TestSession` record（`:267-290`）、`DummyTool`（`:292-301`） | 建议复用其思路（新建测试内的私有 Fake，不跨测试类共享，避免耦合） |
| 需要 `@EnabledOnOs`/超时 | 尽量不用 `sleep`；用 `awaitXxx(timeoutMs)` 锚点（§6.8）；必须等待时用 `org.junit.jupiter.api.Assertions.assertTimeoutPreemptively` 包裹 | — |

### 8.2 分组件单测要点

详见 §2.3 的 12 个测试文件表（每文件 6–13 条断言点）。补充几条**容易漏**的：

| 组件 | 必测的边界 |
|---|---|
| `SubagentTypeResolver` | `null`/空串/纯分隔符（`canonicalSubagentKey(" -_ ")` 应为 `""` → 解析失败返回 `""` 而不是 NPE → 调用方走 `legacyMatches` 兜底）；`registeredName==null` 的 Candidate 不进 allowed 集合 |
| `StatusChannel` | `close()` 后 `set()` 仍生效（不抛）；`awaitChange` 传入过期 `seenVersion` 立即返回当前值（不阻塞） |
| `SubagentRegistry` | `reserveSlot` 在 `count==max` 抛 `capacityExceeded`；`count` = 已 commit + pending（并发 12 抢 10 只成功 10） |
| `SubagentInstance` | worker 线程名可预测（`subagent-worker-<sid8>`）便于断言；`shutdown` 后 `enqueue` 返回 `false` 且不抛；turn 内 `ReActAgent.stream` 抛异常 → `ERRORED(exceptionClassName + ": " + msg)` |
| `SubagentControl` | `snapshot` 游标在两页之间被 `trimPersistedBucket` 截断时**不重复不漏**；`mergePersistedRecords` 幂等（调用两次 revision 只加一次） |
| `ActivityProjector` | `activityTextMaxLen` 恰好边界（长度 == max 不截断；max+1 截断并置 `truncated=true`）；节流窗口内多次 `llm_reasoning` 只发一次 |
| `TranscriptProjector` | 一个 turn 内无任何 tool 调用时 `chat.final` 仍带完整 `content`；`ERRORED` 时 `chat.error` 先于 `endTurn` |
| `SubagentComposer` | `composeSubagentSpecs` 传 `specs == null` 返回空表不抛；守卫 `reservedNames` 里含 `general-purpose` 时扩展不能覆盖它 |
| `SubagentRail` | 旧构造器（无参、单参）的 `registeredToolNames` 与 `beforeModelCall` 输出与今日**逐字符相同**（复用 `SubagentRailPythonParityTest` 的断言字符串） |

### 8.3 失败注入点（必须覆盖）

| 注入 | 手段 | 期望 |
|---|---|---|
| **turn 超时** | `SubagentRuntimeConfig.turnTimeoutMs = 200` + Fake subagent `stream` 内 `Thread.sleep(2_000)` | 状态 `ERRORED`，`lastError.code == "TIMEOUT"`，`ReActAgent.requestCancel` 被调用（用 `Mockito.verify` 或 Fake 的 `cancelled` 计数），`future.cancel(true)` 后 worker 线程仍能处理下一个 op |
| **子代理执行抛异常** | Fake `stream` 直接 `throw new IllegalStateException("boom")` | `ERRORED`，`lastError.message` 含 `boom`；`StatusReceiver` 立即返回；父流收到 `subagent_updated`（`error`） |
| **配额满** | `maxSubagents = 2`，`enableLruEviction=false`，spawn 第 3 个 | 抛 `BaseError`（`StatusCode.DEEPAGENT_SUBAGENT_CAPACITY_INVALID`，实际类 `ValidationError`，见 §7.2/R10）；断言用 `BaseError` + `getCode()` 而非 `AgentError`；前 2 个不受影响；`list_live` 仍为 2 |
| **LRU 淘汰** | `maxSubagents = 2`，`enableLruEviction=true`；spawn A→B→（A 完成）→spawn C | A 被 `close("evicted")`；`list_closed` 含 A；C 成功；A 在 bucket 里 `closed_at_ms != null` |
| **resume 恢复** | 先 spawn→wait 完成→close；再 `resume(sid)` | `turn_outcome.restored == true`（checkpointer `sessionExists` 为真）；随后 `sendInput` 能完成新 turn；`transcript` 接着旧 turn 序号追加（无覆盖） |
| **resume 不存在** | `resume("not-exist")` | 抛 `BaseError`（`StatusCode.DEEPAGENT_SUBAGENT_NOT_FOUND`，实际类 `AgentError`）；不产生 bucket 垃圾条目 |
| **父会话流写失败** | Mock `AgentSessionApi.writeStream` 连续抛 3 次 | 该 instance 的 event 通道被禁用；**不影响** turn 执行与 `wait` 结果（投影器旁路不改主流程） |
| **checkpoint 写失败** | Mock `AgentSessionApi.updateState` 抛异常 | turn 结果仍返回；仅 warn 日志（`SubagentPersistence.flush` 吞异常） |
| **`wait` 超时** | `waitFor(ids, 150ms)` 对 RUNNING 实例 | `timedOut == true`，`statuses` 反映当前 `RUNNING`，不抛异常 |
| **并发 spawn 竞态** | 8 线程同时 `spawn` 不同类型，`maxSubagents=10` | 全部成功且 `id` 唯一、`registry.count` 单调正确（无超发） |

### 8.4 回归保护（这些必须保持全绿）

| 测试 | 保护的行为 |
|---|---|
| `SubagentRailPythonParityTest:93,183,204-206,240` | 工具名集合（sync=`task_tool`，async=3 个 `sessions_*`）与告警文案 |
| `SessionToolsPythonParityTest` | `SessionRail` 4 个工具与提示文本 |
| `TaskToolPythonParityTest` | `spawnSubagent`/`resumeSubagent`/`PendingTask`/`{output, agent_id}` 形状 |
| `TaskToolInterruptResumeTest` | `interruptResult` 与 resume 语义 |
| `SubagentIssueReproTest` | 参数错误文案 |
| `AgentModeRailPythonParityTest:217/223/242-249/276` | PlanMode 下 `task_tool` 声明与 `DEFAULT_PLAN_MODE_ALLOWED_TOOLS` |
| `DeepAgentPythonParityTest:438` | 默认 rail 组装顺序 |
| `HarnessCompatibilityTest` / `HarnessToolsCompatibilityTest:70` | 工厂与工具装配 |
| `DeepAgentSubagentMissingTest` | 子代理缺失时的错误 |
| `ErrorInfrastructureTest` / `ErrorTest` / `StatusCodeMissingTest` | 状态码遍历 |

**关键点**：以上测试**都不打开** `isSubagentRuntimeEnabled`，因此理论零影响；实现后必须实跑并贴结果（C14）。

### 8.5 集成测试（`SubagentRuntimeIntegrationTest`）骨架

```
FakeSonAgent（DeepAgent 子类或 Mock）：
  stream(inputs, session) → 依次 emit: llm_reasoning("think")、tool_call(search)、
       tool_output(completed)、llm_output("answer")、answer{output:"done"}，随后 closeStream
断言：
  1. spawn 立即返回（< 1s），status == PENDING_INIT
  2. waitFor 返回 COMPLETED，results.get(sid) == "done"
  3. 父 session 收到的 chunk 顺序：subagent_updated(running) → subagent_activity(thinking/tool)
       → subagent_message(chat.tool_call/chat.tool_result/chat.final) → subagent_updated(completed)
  4. 父 session state 的 subagents bucket：records 有 1 条、turns 有 1 条、activities > 0、revision >= 1
  5. sendInput 第二 turn → transcript 含 2 个 user 条目（不覆盖第一个）
```

### 8.6 实现阶段必跑命令

```bash
mvn -pl core -am test -Dtest='Subagent*Test,StatusChannelTest,SubagentTypeResolverTest,SubagentRegistryTest,TaskTool*Test,SessionToolsPythonParityTest,AgentModeRailPythonParityTest,Harness*Test,DeepAgent*Test,Error*Test,StatusCodeMissingTest'
mvn -pl core test        # 全量回归
```
（构建产物/临时文件不入库；不改 `pom.xml`。）

---

## 9. 风险与待确认事项

### 9.1 风险（R1–R10）

| 编号 | 风险 | 影响 | 缓解 |
|---|---|---|---|
| **R1** | `SubagentInstance` 用阻塞 `future.get(timeout)` 等 turn，worker 是**阻塞线程**而非协程 | 并发上限即线程上限；`maxConcurrentRunning` 调大时线程数线性增长 | 默认 5（Python 默认值）足够；`OpenJiuwenExecutors.newBoundedModulePool` 在 JDK 21+ 返回虚拟线程池（`:162-176`），不暴涨。若真实压力大，后续可换“worker 只做调度、turn 在 `turnPool` 跑”的两段式（本次不做，避免复杂度） |
| **R2** | `ReActAgent.requestCancel(AgentSessionApi)` 是**协作式**取消（`ReActAgent.java:3193-3201` 清模型迭代器 + 置 `StreamCancellation`），不保证立即返回 | turn 超时后 turn 线程可能仍在跑 `stream`，直到下一个 chunk 边界 | 超时后同样 `future.cancel(true)`（硬中断）；`SubagentInstance` 用 `turnTimeoutMillis + 30s` 作为 `workerDone` 上界；文档写明“超时是尽力取消” |
| **R3** | 父代理 `requestAbort()`（`DeepAgent.java:1986-1997`）**未**联动到 subagent 控制面 | 用户请求中止后，后台子代理仍在消耗 token | 本期不做（保持最小改动）；用户/上层可调 `SubagentControl.cancelAll("aborted")`。记为待确认 Q3 |
| **R4** | 父 session 流被多个 `subagent-events-<sid8>` 线程并发写 | 若 `AgentSessionApi.writeStream` 非幂等/非线程安全 → chunk 交错或异常 | §6.2：所有子代理事件走 `SubagentEventDispatcher`（**每实例单线程**）写父流；`StreamWriterManager.writers` 是 `ConcurrentHashMap`（`:39`），条目级别安全；若出现并发问题，`SubagentEventDispatcher` 已预留 `disabled` 降级通道（写失败 3 次即禁用该实例的事件流，不影响 turn） |
| **R5** | `shutdown()` 会 `ops.clear()` 未开始的 `UserInputOp`（**比 Python 激进**，Python 只投 `ShutdownOp`） | Python 行为是“先执行完排队 turn 再关”；Java 是“丢弃未开始 turn 立即关” | 这是**有意的**：避免 worker 等槽期间 `close` 后 turn 仍执行（浪费 token 且状态已被置 `CLOSED`）。已写入 §6.1 风险表；若有用户依赖“close 前 turn 必须跑完”，改为不 clear（一行改动）。记为待确认 Q5 |
| **R6** | `RunBudgetContext`（`AbilityManager.java:1124` 的 run budget 夹紧）在 worker 线程**读不到**父调用的预算 | 子代理工具调用不受父 run budget 约束，超时可能超过父预算 | 本期不继承（子代理是独立 LLM 请求，语义上应自立预算）。记为待确认 Q6 |
| **R7** | Python `resolve_extension_operation` 的 **sandbox 越界校验**未移植（Java 侧降级为不校验） | 恶意/错误扩展可声明越界路径；但 Java `SubagentComposer` 只做“名字校验 + 载荷搬运”，真正的 `.subagent.json` 加载由上层 `ExtensionLoader` 负责（其自身路径校验保持原样） | 本期不新增校验；若需要，在 `SubagentComposer.resolveExtensionOperation` 处加 `Path.normalize().startsWith(workspace)` 判断（~10 行）。记为待确认 Q7 |
| **R8** | `TOOL_SESSION_TOOL_INVOKED` 在 Java 无对应状态码 | 参数校验错误的异常类型/错误码与 Python 不同 | 本期用 `DEEPAGENT_SUBAGENT_RUNTIME_ERROR`（实际异常类 `ExecutionError`，见 §7.2/R10；断言请用 `getStatus()`）；错误文案对齐 Python 文本。记为待确认 Q8 |
| **R9** | `wait` 工具声明 `timeout_s = 3610` 超过 `MAX_TOOL_CALL_TIMEOUT_HARD_LIMIT = 3600.0`（`AbilityManager.java:85-86`） | `resolveCallTimeout`（`:1370-1397`）会夹到 3600，`wait(timeout_ms=3_600_000)` 理论上只能等 3600s，与 Python `get_call_timeout = clamp(timeout)+10s` 的意图有 10s 差距 | 默认 `WAIT_TIMEOUT_MS_DEFAULT = 2_400_000`（2400s）**远小于** 3600，正常路径无影响；只在用户显式传 3_600_000 时差 10s。记录为已知偏差，不改 `AbilityManager` 常量（改它影响全仓工具） |
| **R10** | 三个新错误码的异常类在 Python 里**彼此不一致**：`NOT_FOUND`→`AgentError`（range 兜底）、`CAPACITY_INVALID`→`ValidationError`（含 `INVALID` 命中 keyword）、`RUNTIME_ERROR`→`ExecutionError`（含 `RUNTIME` 命中 keyword）。Java 不加 override 时同构（`StatusMapping.java:18-26, 145-163` 与 Python 规则等价） | 调用方若用 `catch (AgentError e)` 或 `catch (ExecutionError e)` 捕获“配额满”，捕获不到（实际 `ValidationError`）——**继承自 Python 的坑**，不是本次引入。继承关系（已核实）：`AgentError extends ExecutionError extends BaseError`（`AgentError.java:13`、`ExecutionError.java:13`）、`ValidationError extends BaseError`（`ValidationError.java:13`），因此 `catch (ExecutionError)` 能覆盖 `NOT_FOUND` 与 `RUNTIME_ERROR`，覆盖不到 `CAPACITY_INVALID` | 本期**不加 override**（与 Python 一致，避免“Java 静默改语义”）；§7.2 列出三码各自异常类；测试断言统一用 `BaseError` + `getStatus()`/`getCode()`（`BaseError.java:127-133`）而非具体类；若评审要求统一 `AgentError`，加 3 行 `putIfExists`（§9.2 Q11） |

### 9.2 待确认事项（Q1–Q11，需产品/架构拍板）

| 编号 | 待确认 | 默认决策（本期按此实现） |
|---|---|---|
| **Q1** | 6 个 `subagent_*` 工具的中文/英文描述与 schema 是否需要与 Python **逐字符一致**？ | 采用 Python `prompts/tools/subagent_tools.py` 的文本（`en` 用英文、`cn` 用中文）；只需语义一致即可，不必逐字符 |
| **Q2** | `SubagentRuntimeConfig` 是否需要从 `DeepAgentConfig` 暴露（如 `subagentRuntimeConfig(...)` builder）？ | 本期只在 `SubagentControl` 内部构造（从 `DeepAgentConfig` 的既有字段 + 默认值），**不**在 `DeepAgentConfig` 加第二组字段（少改 config） |
| **Q3** | 父 `requestAbort()` 是否联动子代理？ | 不联动（R3） |
| **Q4** | 子代理 bucket 的 `max_persisted_records = max(max_subagents*4, 40)` 中的 `max_subagents` 取哪个值？ | 取 `SubagentRuntimeConfig.maxSubagents`（默认 10 → 40 条） |
| **Q5** | `shutdown` 是否丢弃未开始的 turn？ | 丢弃（R5），比 Python 激进 |
| **Q6** | 是否继承父 `RunBudgetContext`？ | 不继承（R6） |
| **Q7** | `SubagentComposer` 是否补 sandbox 路径校验？ | 本期不做（R7） |
| **Q8** | 参数校验错误码是否新增 `TOOL_SESSION_TOOL_INVOKED` 等价码？ | 复用 `DEEPAGENT_SUBAGENT_RUNTIME_ERROR`（R8） |
| **Q9** | 是否需要 `SubagentControl` 的**跨进程**（分布式）支持？ | 不需要。`SubagentControlRegistry` 是进程内 `ConcurrentHashMap<AgentId, SubagentControl>`；跨进程恢复依赖 checkpointer 读 bucket（`resume`） |
| **Q10** | `origin` 字段加在 `SubAgentConfig` 是否会影响其 `@Builder` 的既有调用点（构建器参数新增）？ | 字段加 `@Builder.Default private String origin = null;`，新增参数有默认值，既有 builder 调用不受影响；`equals/hashCode` 若 Lombok `@Data` 生成，需确认既有测试未依赖（已核实无） |
| **Q11** | 三个新错误码的异常类：保持“与 Python 一致”（`AgentError`/`ValidationError`/`ExecutionError` 混合，不加 override）还是统一成 `AgentError`（加 override）？ | 保持与 Python 一致（**默认不加 override**，见 R10）。若评审要求统一 `AgentError`，加 §7.2 那 3 行即可，**一行切换** |

---

## 10. 任务分解（按实现顺序）

> 约束：≤ 5 个任务、每任务 ≥ 3 个文件、按功能模块/层分组、第一个任务必须是“基础设施”。

### 10.1 任务总览

| Task | 名称 | 依赖 | 优先级 | 涉及文件数 | 说明 |
|---|---|---|---|---|---|
| **T01** | 工程骨架 + 配置 + 错误码（基础设施） | — | P0 | 20 | `SubagentRuntimeConfig`、`SubagentIds`、`SubagentErrors`、`SubagentExecutors`、`ChunkViews`、`SubagentTypeResolver`、`status/*`（4 个）、`model/{SubagentOp,UserInputOp,ShutdownOp}`、`StatusCode`/`StatusMapping` 错误码、`DeepAgentConfig` 开关、`SectionName` + `SubagentToolsSection` 骨架、2 个单测 |
| **T02** | 运行时核心（Instance + Registry + Control 骨架） | T01 | P0 | 23 | `SubagentInstance`(+`Params`+`Hooks`)、`SubagentRegistry`、`SpawnReservation`、`SubagentControl`、`SubagentSessionManager`、`SubagentControlRegistry`、`SubagentSessions`、`SubagentTurnOutputStore`、`model/{SubagentMetadata,SubagentMetadataBuildParams,SubagentPresentation,SpawnResult,WaitResult,ResumeResult,SubagentRecord,SubagentTurn,SubagentActivity,SubagentMessage,SubagentSnapshot}`、3 个单测 |
| **T03** | 持久化 + 投影器 + 事件分发（旁路层） | T01 | P0 | 13 | `SubagentPersistence`、`project/{TurnOutputAggregator,ActivityProjector,TranscriptProjector}`、`events/{SubagentStatusEvents,SubagentEventDispatcher,ActivityEmitter,TranscriptEmitter}`、`compose/{SubagentComposer,SubagentRegisterEvent,SubagentDisposeEvent}`、2 个单测 |
| **T04** | LLM 工具 + 提示段 + 元数据（对外接口层） | T01, T02 | P1 | 11 | `tools/{SubagentTools,SubagentSpawnTool,SubagentWaitTool,SubagentListTool,SubagentSendInputTool,SubagentCloseTool,SubagentResumeTool}`、`SubagentToolsPromptToolProviders`、`SubagentToolsSection` 文本、`ToolMetadataRegistry` 注册、`SubAgentConfig.origin`、1 个单测 |
| **T05** | 接入现有代码 + Rail 第三模式 + 测试收口 | T02, T03, T04 | P0 | 8 | 修改 4 处（`DeepAgent`、`HarnessFactory`、`SubagentRail`、`TaskTool`）+ 4 个测试类（`SubagentComposerTest`、`SubagentRailRuntimeModeTest`、`TaskToolRuntimeDelegateTest`、`SubagentRuntimeIntegrationTest`）+ 全量回归 |

> 说明：`T01 → T02 → T04 → T05` 与 `T01 → T03 → T05` 两条链；**T02 与 T03 可并行**（T03 只依赖 T01），T04 依赖 T02（工具直接调 `SubagentControl`）。
>
> 文件数小计：T01 20 + T02 23 + T03 13 + T04 11 + T05 8 = **75** = 新增主代码 53 + 新增测试 12 + 修改既有 10（其中 `StatusMapping` 默认只读不改，实际改动 9 个；每个文件只归属一个任务，不重复计数）。

### 10.2 各任务明细与验收要点

#### T01 工程骨架 + 配置 + 错误码（P0，依赖：无）

- **文件**（新增 14 + 修改 4 + 新建测试 2，共 20）：
  - 新增（`harness/subagent_runtime/` 下）：`SubagentRuntimeConfig.java`、`SubagentIds.java`、`SubagentErrors.java`、`SubagentExecutors.java`、`ChunkViews.java`、`SubagentTypeResolver.java`、`model/SubagentOp.java`、`model/UserInputOp.java`、`model/ShutdownOp.java`、`status/SubagentStatusKind.java`、`status/SubagentStatus.java`、`status/StatusChannel.java`、`status/StatusReceiver.java`；以及（`harness/prompts/sections/` 下）`SubagentToolsSection.java`（骨架 + 占位文本，文本在 T04 补全）
  - 修改（默认 3 个 + 1 个可选）：`core/common/exception/StatusCode.java`（3 行）、`harness/schema/config/DeepAgentConfig.java`（~8 行）、`harness/prompts/sections/SectionName.java`（1 行）；可选 `core/common/exception/StatusMapping.java`（默认 0 行，见 §7.2）
  - 测试：`subagent_runtime/SubagentTypeResolverTest.java`、`subagent_runtime/StatusChannelTest.java`
- **验收**：
  1. `StatusChannel` 单测全绿（含 §8.2 的过期 version、`close()` 后 `set`、`INTERRUPTED` 非终态）
  2. `SubagentTypeResolver` 单测全绿（8 类 Unicode、6 条 legacy 别名、唯一 canonical、**已解析不重映射**）
  3. `mvn -pl core -am -DskipTests compile` 通过；`Error*Test`、`StatusCodeMissingTest` 仍绿（新增码落 `AgentError`/`ValidationError`/`ExecutionError`，map 覆盖齐全，见 §7.2）
  4. 既有文件 diff 只含新增行（`DeepAgentConfig` ~8 行、`StatusCode` 3 行、`StatusMapping` 0 或 3 行）

#### T02 运行时核心（P0，依赖：T01）

- **文件**（新增 20 + 测试 3 = 23）：
  - 新增：`SubagentInstance.java`、`SubagentInstanceParams.java`、`SubagentRegistry.java`、`SpawnReservation.java`、`SubagentControl.java`、`SubagentSessionManager.java`、`SubagentControlRegistry.java`、`SubagentSessions.java`、`SubagentTurnOutputStore.java`；`model/`：`SubagentMetadata.java`、`SubagentMetadataBuildParams.java`、`SubagentPresentation.java`、`SpawnResult.java`、`WaitResult.java`、`ResumeResult.java`、`SubagentRecord.java`、`SubagentTurn.java`、`SubagentActivity.java`、`SubagentMessage.java`、`SubagentSnapshot.java`
  - 测试（`core/src/test/java/com/openjiuwen/harness/subagent_runtime/`）：`SubagentInstanceTest.java`、`SubagentRegistryTest.java`、`SubagentControlTest.java`（`SubagentControlTest` 的完整断言放 T05 收口，此处先盖 spawn/wait/close/sendInput/resume 主路径）
- **验收**：
  1. `SubagentInstanceTest` 全绿（含超时 `TIMEOUT`、`interrupt()` → `INTERRUPTED` 不重抛、`shutdown` → `CLOSED`、队列串行、`isEvictable` 矩阵、并发槽）
  2. `SubagentRegistryTest` 全绿（12 线程抢 10 槽不超发、commit/rollback 幂等、LRU 顺序）
  3. `SubagentControlTest` 全绿（spawn 不阻塞、wait 超时、close RUNNING 抛、LRU 淘汰、resume 存在/不存在、cancelAll、snapshot 游标）
  4. 状态机无 `CLOSED → RUNNING` 等非法跃迁（断言在 `setStatus` 内做防御性检查并 warn）

#### T03 持久化 + 投影器 + 事件分发（P0，依赖：T01；与 T02 并行）

- **文件**（新增 11 + 测试 2 = 13）：
  - 新增（`harness/subagent_runtime/` 下）：`SubagentPersistence.java`；`project/`：`TurnOutputAggregator.java`、`ActivityProjector.java`、`TranscriptProjector.java`；`events/`：`SubagentStatusEvents.java`、`SubagentEventDispatcher.java`、`ActivityEmitter.java`、`TranscriptEmitter.java`；`compose/`：`SubagentComposer.java`、`SubagentRegisterEvent.java`、`SubagentDisposeEvent.java`
  - 测试：`SubagentProjectorTest.java`、`SubagentEventDispatcherTest.java`（`SubagentComposerTest` 归 T05 收口）
- **验收**：
  1. `SubagentProjectorTest` 全绿（含 `activityTextMaxLen` 边界、节流、`truncated`/`dropped`、`tool_result` 别名）
  2. `SubagentEventDispatcherTest` 全绿（保序、丢最旧、3 次写失败禁用、`awaitEventsIdle`）
  3. `SubagentComposerTest` 全绿（bus null / 无订阅者短路、dispose 只删 preset、register 重名跳过、订阅者抛异常独立）
  4. `SubagentPersistence` 的 `mergeBucket`/`trimBucket` 与 Python `persistence.py` **语义逐条对齐**（用表驱动测试固化：records/turns/activities 浅合并、其余覆盖、`max_persisted_records`、尾部 50 条）

#### T04 LLM 工具 + 提示段 + 元数据（P1，依赖：T01, T02）

- **文件**（新增 8 + 修改 2 + 测试 1 = 11；`SubagentToolsSection` 正文补写不新增文件）：
  - 新增（`tools/`）：`SubagentTools.java`、`SubagentSpawnTool.java`、`SubagentWaitTool.java`、`SubagentListTool.java`、`SubagentSendInputTool.java`、`SubagentCloseTool.java`、`SubagentResumeTool.java`；`harness/prompts/tools/SubagentToolsPromptToolProviders.java`
  - 修改：`harness/prompts/tools/ToolMetadataRegistry.java`（注册 6 个 provider，**不加 `task_tool`**）、`harness/subagents/SubAgentConfig.java`（`origin` 字段）
  - 补文本：`harness/prompts/sections/SubagentToolsSection.java`（T01 已建骨架，此处写入 cn/en 正文）
  - 测试：`SubagentToolsTest.java`（计入 T05 收口的 5 个测试之一）
- **验收**：
  1. `SubagentToolsTest` 全绿（6 个工具 `data` 形状与 §3 一致；参数校验错误抛 `BaseError` 且 `getCode() == DEEPAGENT_SUBAGENT_RUNTIME_ERROR`）
  2. `ToolMetadataRegistry` **未**注册 `task_tool`（C2；加一条断言测试固化）
  3. 6 个工具 `toolCard(id, name, desc, lang)` 返回非空 `inputParams`（元数据查表成功）
  4. `SubagentTools.buildSubagentTools(...)` 返回顺序固定（spawn, wait, list, send_input, close, resume）

#### T05 接入 + 回归收口（P0，依赖：T02, T03, T04）

- **文件**（修改 4 + 测试 4 = 8）：修改 `DeepAgent.java`、`HarnessFactory.java`、`SubagentRail.java`、`TaskTool.java`；新增测试 `SubagentComposerTest.java`、`SubagentRailRuntimeModeTest.java`、`TaskToolRuntimeDelegateTest.java`、`SubagentRuntimeIntegrationTest.java`
- **验收**：
  1. §8.4 表中的 10 行既有测试**全绿**（逐条贴结果）
  2. `SubagentRailRuntimeModeTest`：runtime 模式注册 6 工具；旧构造器断言逐字符不变
  3. `TaskToolRuntimeDelegateTest`：开关开走 control（`{output, agent_id}` 形状保留）；开关关走旧路径（`PendingTask`/`interruptResult` 不变）
  4. `SubagentRuntimeIntegrationTest`：§8.5 的 5 条断言全绿
  5. `mvn -pl core test` 全量绿
  6. `DeepAgent.java` diff ≤ 40 行、且只在 4 个位置（C6）

### 10.3 任务依赖图

```mermaid
graph TD
    T01["T01 工程骨架 + 配置 + 错误码"] --> T02["T02 运行时核心 (Instance/Registry/Control)"]
    T01 --> T03["T03 持久化 + 投影器 + 事件分发"]
    T02 --> T04["T04 LLM 工具 + 提示段 + 元数据"]
    T02 --> T05["T05 接入 + 回归收口"]
    T03 --> T05
    T04 --> T05
```

### 10.4 建议实现顺序（含并行）

```
Day 1:  T01
Day 2:  T02  ‖  T03        （两条链可并行，无共享文件）
Day 3:  T04                （依赖 T02 的 Control）
Day 4:  T05                （接入 + 全量回归）
```

### 10.5 交付给 Engineer 的关键说明（Do / Don't）

**Do**
- 先读 §0（事实基线）与 §7.1（约束），再动手；写代码时对着 §3 的签名逐条实现（签名即契约）。
- 每个类实现完后立刻补它对应的单测（§2.3 已指明文件名与断言点），不要等 T05 再批量补。
- 状态迁移、`isEvictable` 公式、`hasPendingWork` 公式**逐字符照抄 §3.3**，这些是与 Python 对齐的关键判据。
- 改 `DeepAgent.java` 前先 `git diff` 确认只有 4 处；若发现第 5 处必要，先回问架构师。
- 报告实际跑过的命令与结果（C14）。

**Don't**
- 不要给 `ToolMetadataRegistry` 加 `task_tool`（C2，会让 PlanMode 卡不一致）。
- 不要在 `DeepAgent` 里新增字段/方法之外的改造（不搬方法、不改既有方法签名）。
- 不要在新文件里用 Lombok（C8）、不要用 `Executors.newFixedThreadPool`（C9）。
- 不要在 chunk 热路径写 info 日志（C12）。
- 不要用 `Thread.sleep` 写测试（用 §6.8 锚点）。
- 不要在注释里写 issue 号（C5）、不要在测试名里写 issue 号（C4）。

---

## 附：文档维护

- 本文档与配套图：
  - `documents/zh/subagent_runtime_design.md`（本文）
  - `documents/zh/subagent_runtime_class_diagram.mermaid`（§3.9 类图）
  - `documents/zh/subagent_runtime_sequence_diagram.mermaid`（§4.1–4.6 六条链时序图）
- 后续如调整签名，请同步 §3 与 .mermaid 文件，保持“签名即契约”。


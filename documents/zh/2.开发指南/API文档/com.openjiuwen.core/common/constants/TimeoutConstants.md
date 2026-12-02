# com.openjiuwen.core.common.constants.TimeoutConstants

## 类 TimeoutConstants

```java
public final class TimeoutConstants
```

框架统一的阻塞操作超时配置。Issue #70 维度 IV（热路径阻塞与异步化治理）引入。

所有阻塞调用点（`take` / `get` / `await` / `join`）在调用方未显式指定超时时，均应回退到本类的默认值，避免因上游 producer / worker / 子进程异常导致整个 agent 轮次无限挂起。

## 系统属性覆盖

每个默认值都支持通过 JVM 系统属性覆盖，无需改代码即可调优：

```bash
-Dopenjiuwen.timeout.blocking-queue-ms=120000
-Dopenjiuwen.timeout.future-ms=600000
-Dopenjiuwen.timeout.latch-ms=60000
-Dopenjiuwen.timeout.process-join-ms=1200000
```

有效值在对应访问方法每次调用时通过 `resolveLong` 解析。非法值（非数字 / 非正数）会回退到内置默认值，并向 `Loggers.PERFORMANCE` 输出一条警告日志。

## 常量字段

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PROP_BLOCKING_QUEUE_MS` | `String` | `"openjiuwen.timeout.blocking-queue-ms"` | 阻塞队列超时的系统属性键名。 |
| `PROP_FUTURE_MS` | `String` | `"openjiuwen.timeout.future-ms"` | Future 超时的系统属性键名。 |
| `PROP_LATCH_MS` | `String` | `"openjiuwen.timeout.latch-ms"` | Latch 超时的系统属性键名。 |
| `PROP_PROCESS_JOIN_MS` | `String` | `"openjiuwen.timeout.process-join-ms"` | 子进程 join 超时的系统属性键名。 |
| `DEFAULT_BLOCKING_QUEUE_MS` | `long` | `60_000L` | 阻塞队列内置默认超时（60 秒）。 |
| `DEFAULT_FUTURE_MS` | `long` | `300_000L` | Future 内置默认超时（5 分钟）。 |
| `DEFAULT_LATCH_MS` | `long` | `30_000L` | Latch 内置默认超时（30 秒）。 |
| `DEFAULT_PROCESS_JOIN_MS` | `long` | `600_000L` | 子进程 join 内置默认超时（10 分钟）。 |

## 方法

| 签名 | 覆盖系统属性 | 生效位置 | 说明 |
| --- | --- | --- | --- |
| `public static long blockingQueueMs()` | `openjiuwen.timeout.blocking-queue-ms` | `StreamProcessor` poll；`TaskManager` 队列 poll；`AsyncStreamQueue.receive` 非正超时兜底；`StreamWriterManager` 默认帧超时；`Workflow` 无执行截止时间且未配置帧超时的 receive 兜底 | 阻塞队列空闲超时。默认 60s。 |
| `public static long futureMs()` | `openjiuwen.timeout.future-ms` | `Vertex.awaitStreamInAbilities` / `runExecutable`；`Task.waitFor`；`Workflow` 执行 future 等待 | Future / CountDownLatch 总等待超时。默认 300s。 |
| `public static long latchMs()` | `openjiuwen.timeout.latch-ms` | `Vertex` 的 `abilityLatch.await()` | 流启动阶段等待 ability 就绪。默认 30s。 |
| `public static long processJoinMs()` | `openjiuwen.timeout.process-join-ms` | `BashTool`、`CodeTool`、`PowerShellTool` 子进程等待 | 子进程 join 超时。默认 600s。 |
| `public static long resolveCallerMs(Double callerTimeoutSeconds, long defaultMs)` | — | — | 将调用方超时秒数解析为毫秒；未指定时回退到 `defaultMs`。 |
| `public static long resolveCallerMs(Long callerTimeoutMs, long defaultMs)` | — | — | 同上，入参为毫秒。 |
| `public static long futureMs(Double callerTimeoutSeconds)` | — | `future.get(timeout, unit)` 调用点 | 调用方超时秒数转毫秒；未指定时回退到 `futureMs()`。 |

## 与 SessionConstants 超时 key 的关系

`SessionConstants` 中的 session 级超时键默认值为 `-1.0`，表示"调用方未显式指定超时"。不同 key 在 -1 时的回退行为不同，需按调用点区分：

| Session 超时键 | 默认值 | 为 -1 时的行为 |
| --- | --- | --- |
| `_stream_input_generator_timeout` | `-1.0` | `StreamProcessor` 构造时 `timeoutSeconds = 0`，迭代器走 `blockingQueueMs()`（默认 60s）兜底 poll。 |
| `_comp_stream_call_timeout` | `-1.0` | `Vertex.streamCalledTimeout` 置 0，`streamDone.get()` 走 `futureMs()`（默认 300s）兜底。 |
| `_stream_frame_timeout` | `-1.0` | `Workflow` 帧间超时置 -1：若工作流执行截止时间有效则用其剩余时间，否则回退到 `blockingQueueMs()`（默认 60s）。 |
| `_stream_first_frame_timeout` | `-1.0` | 同上，首帧超时置 -1：执行截止时间剩余时间或 `blockingQueueMs()` 兜底。 |
| `_execute_timeout` | `60.0`（正数） | 工作流执行总超时，默认 60 秒；为正数时直接生效。 |

即：上述为 -1 的超时键都会回退到 `TimeoutConstants` 访问方法解析出的框架默认值，不存在无限等待路径。

## 说明

- 该类为工具类，私有构造器阻止实例化。
- 四个有效超时均通过访问方法在每次调用时解析系统属性，因此启动后设置的 `-D` / `System.setProperty` 也可生效。
- 非法系统属性值（空串、非数字、非正数）会回退到内置默认值，并通过 `Loggers.PERFORMANCE` 输出一条警告。

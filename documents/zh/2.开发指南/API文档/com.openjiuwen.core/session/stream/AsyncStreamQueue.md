# com.openjiuwen.core.session.stream.AsyncStreamQueue

## 类 AsyncStreamQueue

```java
public class AsyncStreamQueue
```

基于 `BlockingQueue` 的线程安全阻塞流队列。

## 字段

| 签名 | 说明 |
| --- | --- |
| `public static final int DEFAULT_MAX_SIZE = 1024` | 无参构造时的队列容量。 |
| `public static final long DEFAULT_SEND_ATTEMPT_TIMEOUT_MS = 200` | 单次发送尝试的默认等待时间，单位为毫秒。 |
| `public static final int DEFAULT_MAX_SEND_RETRIES = 5` | 普通发送的默认尝试总次数，包含首次尝试。 |
| `public static final long DEFAULT_CRITICAL_SEND_TOTAL_TIMEOUT_MS = 60000` | 关键帧发送进入强制入队流程前的等待预算，单位为毫秒。 |
| `public static final long DEFAULT_RECEIVE_TIMEOUT_MS = TimeoutConstants.BLOCKING_QUEUE_MS` | 默认接收超时，内置值为 600000 毫秒。可在 JVM 启动时通过 `-Dopenjiuwen.timeout.blocking-queue-ms=60000` 将其设为 60 秒。 |
| `public static final long DEFAULT_CLOSE_TIMEOUT_MS = 5000` | 默认关闭超时，单位为毫秒。 |

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public AsyncStreamQueue(int maxSize)` | 正数指定队列容量，零创建无界队列，负数抛出 `IllegalArgumentException`。 |
| `public AsyncStreamQueue()` | 创建容量为 1024 的有界队列。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public boolean isClosed()` | 返回队列是否已经关闭。 |
| `public void send(Object data, long attemptTimeoutMs, int maxRetries)` | 每次最多等待 `attemptTimeoutMs` 毫秒，最多尝试 `maxRetries` 次。次数耗尽仍未入队时记录错误并返回。 |
| `public void send(Object data)` | 使用默认等待时间和尝试次数发送普通帧。 |
| `public void sendCritical(Object data)` | 发送结束标记等关键帧。若队列持续满载，等待预算耗尽后会尝试移除最旧的帧以腾出空间。并发写入持续抢占空位时，可能清空积压帧再尝试入队。 |
| `public Object tryReceive()` | 立即取出一帧，队列为空时返回 `null`。 |
| `public Object receive(long timeoutMs)` | 正数指定等待毫秒数，零或负数使用默认接收超时。超时返回 `null`。 |
| `public Object receive()` | 按默认接收超时等待一帧，超时返回 `null`。 |
| `public void close(long timeoutMs)` | 标记队列已关闭，再等待未完成的任务。正数指定等待毫秒数，超时后强制清空。零或负数不设等待上限，仍有积压且无人消费时可能一直阻塞。 |
| `public void close()` | 使用默认关闭超时。 |

## 说明

- 需要立即轮询时使用 `tryReceive()`。`receive(0)` 仍会等待，`close(0)` 也不保证立即返回。
- 在已关闭的队列上调用 `send(...)`、`receive(...)` 或 `tryReceive()` 会抛出 `RuntimeException`，调用 `sendCritical(...)` 会抛出 `IllegalStateException`。重复调用 `close(...)` 直接返回。
- 相关测试包括 `AsyncStreamQueueTimeoutTest` 和 `StreamOutputFullTest`。

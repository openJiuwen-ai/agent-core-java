# com.openjiuwen.core.sysop.sandbox.ContainerManager

## 类 ContainerManager

```java
public class ContainerManager
```

按隔离键缓存沙箱客户端、容器信息和生命周期记录的兼容管理器。该类已标记 `@Deprecated(since = "0.1.14", forRemoval = false)`，新代码应使用 `com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway`。

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public ContainerManager()` | 使用默认的内存记录存储 `InMemorySandboxStore`。 |
| `public ContainerManager(AbstractSandboxStore store)` | 使用指定记录存储；传入 `null` 时回退到 `InMemorySandboxStore`。构造时确保内置 launcher/provider 已完成注册。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxClient acquire(String key, SandboxGatewayConfig config)` | 按隔离键创建或复用客户端。 |
| `public SandboxClient get(String key)` | 返回已缓存的客户端。 |
| `public Container getContainer(String key)` | 返回已缓存的容器描述符。 |
| `public boolean release(String key)` | 按默认策略释放。 |
| `public boolean release(String key, String onStop)` | 按 `delete`、`pause` 或 `keep` 释放并返回是否成功。 |
| `public Set<String> keys()` | 返回当前缓存的隔离键集合。 |
| `public int size()` | 返回当前缓存数量。 |
| `public AbstractSandboxStore store()` | 返回底层记录存储。 |
| `public List<SandboxRecord> evictExpired(SandboxGatewayConfig config, double now)` | 清理过期记录及对应隔离键的客户端、容器缓存。 |

## 说明

- AIO / JiuwenBox 的 `pre_deploy` 配置未显式指定 `extra_params.sandbox_id` 时，容器和 endpoint 的 `sandboxId` 可以为空，表示尚无已知物理 ID。不会用隔离键伪造物理 ID，也不会向 launcher 传入空 ID 执行删除或暂停。动态物理 ID 的跟踪和释放请使用新版 `SandboxGateway`。
- `SandboxLifecycleCompatibilityTest` 覆盖生命周期缓存、过期清理及空物理 ID 的兼容行为。

# com.openjiuwen.core.sysop.sandbox.Container

## 类 Container

```java
public class Container
```

Java fallback 沙箱实例的可持久化描述符，作为高层可保存和传递的稳定句柄，用于 pause/resume/delete 等流程。对应 Python 侧 launched-sandbox 描述符的角色。

## 字段

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `key` | `String` | - | 容器缓存的隔离键。 |
| `baseUrl` | `String` | - | 沙箱根地址或基础 URL，含义取决于具体运行时模型。 |
| `sandboxId` | `String` | - | 运行时不透明标识；fallback 模式下与缓存键一致。 |
| `hostPort` | `Integer` | - | 宿主机映射端口（如适用）。 |

## Lombok 说明

- 该类型使用 `Data`、`Builder`、`NoArgsConstructor`、`AllArgsConstructor` 生成访问器、构建器和构造辅助方法。

## 说明

- `Container` 由已弃用的 `ContainerManager` 使用；新代码应通过 `com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway` 和 `SandboxRecord` 管理沙箱生命周期。

## 相关测试

- `SandboxLifecycleCompatibilityTest`
- `SandboxClientIsolationTest`

# com.openjiuwen.core.sysop.sandbox.SandboxClient

## 类 SandboxClient

```java
public class SandboxClient
```

旧版 Java 沙箱客户端门面，基于网关路由的沙箱操作封装 `fs`、`shell`、`code` 三个操作实例。该类已标记 `@Deprecated(since = "0.1.14", forRemoval = false)`，新代码应优先使用 `com.openjiuwen.core.sysop.sandbox.gateway.SandboxGatewayClient` 或 `SysOperation` 的沙箱操作。

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxClient(SandboxGatewayConfig config)` | 使用配置构造。内部按与 `SysOperation` 相同的规则（`SysOperation.generateIsolationKeyTemplate`）推导隔离键模板；配置非法时记录告警并回退到共享隔离键行为，而不是在构造时失败。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxGatewayConfig getConfig()` | 返回构造时使用的配置。 |
| `public SandboxFsOperation fs()` | 返回绑定到同一 `SandboxRunConfig` 的文件系统操作。 |
| `public SandboxShellOperation shell()` | 返回绑定到同一 `SandboxRunConfig` 的命令执行操作。 |
| `public SandboxCodeOperation code()` | 返回绑定到同一 `SandboxRunConfig` 的代码执行操作。 |

## 说明

- 三个操作共享同一 `SandboxRunConfig`，通过隔离键模板路由到网关。
- 该类仅为兼容旧调用方保留；认证、生命周期、后台任务和策略管理等能力请使用新版网关客户端与操作类。

## 相关测试

- `SandboxClientIsolationTest`
- `SandboxGatewayClientCompatibilityTest`
- `SandboxSessionIsolationTest`

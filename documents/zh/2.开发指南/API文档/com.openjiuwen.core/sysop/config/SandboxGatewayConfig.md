# com.openjiuwen.core.sysop.config.SandboxGatewayConfig

## 类 SandboxGatewayConfig

```java
public class SandboxGatewayConfig
```

`SandboxGatewayConfig` 是沙箱网关与沙箱运行模式的统一配置对象，描述隔离粒度、launcher 选择、请求超时、鉴权信息以及兼容用的网关地址和通用参数。

## 字段

| 字段 | JSON 名 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `isolation` | `isolation` | `SandboxIsolationConfig` | `new SandboxIsolationConfig()` | 隔离键命名策略，包括 `containerScope`（默认 `SESSION`）、`customId`、`prefix`。 |
| `launcherConfig` | `launcher_config` | `SandboxLauncherConfig` | `null` | 沙箱启动器配置。沙箱模式下由它决定 `launcher_type`（如 `pre_deploy`）、`sandbox_type`（如 `aio`、`jiuwenbox`）、`on_stop`、`idle_ttl_seconds`、`extra_params` 和 `base_url`。 |
| `timeoutSeconds` | `timeout_seconds` | `int` | `30` | 默认请求超时时间（秒），用于 HTTP 调用及 JiuwenBox 创建/等待等操作的实际超时计算。 |
| `authHeaders` | `auth_headers` | `Map<String, String>` | 空 `LinkedHashMap` | 发往沙箱网关/后端时附带的鉴权 HTTP 头。 |
| `authQueryParams` | `auth_query_params` | `Map<String, String>` | 空 `LinkedHashMap` | 发往沙箱网关/后端时附带的鉴权查询参数。 |
| `gatewayUrl` | `gateway_url` | `String` | `""` | 兼容字段：profile 与客户端使用的网关基础地址。 |
| `params` | `params` | `Map<String, Object>` | 空 `LinkedHashMap` | 兼容字段：自由扩展参数，如 `root_path`、`shell_allowlist` 等；JiuwenBox 的运行时注入头通过 `params["_ojw_auth_headers"]` 传入。 |

## JSON 序列化与脱敏

- `@JsonInclude(JsonInclude.Include.NON_NULL)`：值为 `null` 的字段不会输出。
- `launcherConfig`、`timeoutSeconds`、`authHeaders`、`authQueryParams`、`gatewayUrl`、`params` 通过 `@JsonProperty` 映射为 snake_case 字段名。
- `toString()` 会对 `authHeaders`、`authQueryParams` 以及 `params["_ojw_auth_headers"]` 的值做脱敏（统一输出 `***`），避免日志泄露凭据。

## Lombok 说明

- 该类型使用 `Data`、`Builder`、`NoArgsConstructor`、`AllArgsConstructor` 生成访问器、构建器和构造辅助方法。
- `isolation`、`timeoutSeconds`、`authHeaders`、`authQueryParams`、`gatewayUrl`、`params` 通过 `@Builder.Default` 提供默认值。

## 典型配置

```java
PreDeployLauncherConfig launcher = new PreDeployLauncherConfig("http://127.0.0.1:8321");
launcher.setSandboxType("jiuwenbox");

SandboxGatewayConfig config = SandboxGatewayConfig.builder()
        .isolation(SandboxIsolationConfig.builder()
                .containerScope(ContainerScope.SESSION)
                .prefix("ojw-")
                .build())
        .launcherConfig(launcher)
        .timeoutSeconds(30)
        .build();
```

## 相关测试

- `SandboxGatewayConfigCompatibilityTest`
- `SandboxGatewayCompatibilityTest`
- `SandboxGatewayClientCompatibilityTest`
- `SandboxLifecycleCompatibilityTest`
- `JiuwenBoxAuthTest`

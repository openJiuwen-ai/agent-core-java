# com.openjiuwen.core.foundation.llm.schema.ProviderType

## 枚举 ProviderType

```java
public enum ProviderType
```

声明内置模型 provider 类型枚举。

## 字段

| 声明 | 说明 |
| --- | --- |
| `private final String value` | 保存 `value` 相关状态或配置。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public String getValue() {` | 返回 `value` 属性。 |
| `public static ProviderType fromValue(String value) {` | 执行 `fromValue` 公开能力。 |

## 枚举值

| 名称 | 说明 |
| --- | --- |
| `OpenAI` | 枚举项 `OpenAI` 。 |
| `OpenRouter` | 枚举项 `OpenRouter` 。 |
| `AIMLAPI` | 枚举项 `AIMLAPI`（AI/ML API，OpenAI 兼容，`https://api.aimlapi.com/v1`）。 |
| `SiliconFlow` | 枚举项 `SiliconFlow` 。 |
| `DashScope` | 枚举项 `DashScope` 。 |

## 说明

- 所有签名均以当前 Java 源码为准。

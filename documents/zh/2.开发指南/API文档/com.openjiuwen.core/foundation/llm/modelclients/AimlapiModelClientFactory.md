# com.openjiuwen.core.foundation.llm.modelclients.AimlapiModelClientFactory

## 类 AimlapiModelClientFactory

```java
public class AimlapiModelClientFactory implements Model.ModelClientFactory
```

创建 AI/ML API（`AIMLAPI`）provider alias 对应客户端的工厂。AI/ML API 提供 OpenAI 兼容接口，复用 `OpenAiCompatibleModelClient`。

## 字段

| 声明 | 说明 |
| --- | --- |
| `public static final String DEFAULT_API_BASE = "https://api.aimlapi.com/v1"` | AI/ML API 的 OpenAI 兼容根地址，可作为 `apiBase` 使用。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public String providerName() {` | 返回当前工厂支持的 provider 名称（`AIMLAPI`）。 |
| `public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {` | 创建对应的模型客户端实例。 |

## 说明

- 所有签名均以当前 Java 源码为准。
- `apiKey` 以 `Authorization: Bearer <key>` 发送；模型名使用 `https://api.aimlapi.com/v1/models` 中的 id，例如 `openai/gpt-4o-mini`。

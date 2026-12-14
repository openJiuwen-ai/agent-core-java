# com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway

## 类 SandboxGateway

```java
public class SandboxGateway
```

异步网关按隔离键管理沙箱记录，同一隔离键下的 `code`、`shell` 和 `fs` 分别缓存 Provider。
JiuwenBox 默认共享 HTTP/1.1 客户端，各 Provider 独立管理认证头和沙箱 ID。
通过 `_ojw_http_client` 注入的客户端仍由调用方管理。

## 释放会话沙箱

默认网关使用 `pre_deploy`、`jiuwenbox` 和 `SESSION` 时，标准会话隔离键按租户区分。
在会话最后一轮结束后，使用与执行时相同的租户和会话 ID 等待释放完成。

```java
Runner.release(sessionId).toCompletableFuture().join();
```

- `Runner.release` 同时清理 Checkpointer 和匹配的沙箱。只需释放沙箱时可用
  `SandboxGateway.releaseSession(sessionId).join()`。中断后需要恢复的会话应保留到恢复流程结束。
- 会话归属依据首次调用时的 `LoggingUtils.getSessionId()` 和 `SysOperation` 生成的完整隔离键确定。
  释放父会话不影响子会话。自定义键、`SYSTEM`、`CUSTOM` 或独立网关应显式调用
  `releaseSandbox(isolationKey, onStop)` 并检查响应。
- 默认 `delete` 删除动态沙箱，`keep` 保留物理沙箱，`pause` 保存可恢复记录。
  会话释放和空闲淘汰对 `extra_params.sandbox_id` 或 `JIUWENBOX_SANDBOX_ID` 指定的固定沙箱使用
  `keep`。显式释放使用传入的策略。
- 配置 `idleTtlSeconds` 后，创建新沙箱时按各自的 TTL 和最近使用时间检查空闲记录。停载不会触发定时清理。
- 释放等待在途操作及内置流式生产者结束。物理释放期间，同键新请求等待，其他键可继续使用。
  取消返回的 future 不会中断清理。删除失败时保留原记录和 Provider，允许重试。

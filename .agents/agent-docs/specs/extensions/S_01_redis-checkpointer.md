---
title: "Redis checkpoint configuration and ownership"
author: antonjli
id: S_01_redis-checkpointer
type: S
modules:
  - extensions
files:
  - core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointer.java
  - core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerConfig.java
  - core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisConnectionConfig.java
  - core/src/main/java/com/openjiuwen/extensions/store/kv/JedisClusterRedisStore.java
  - core/src/test/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerProviderTest.java
---

# Redis checkpoint configuration and ownership

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointer.java), GitCode, 2026 (code repository).

`RedisCheckpointer.Provider` builds a checkpoint backend from connection settings or an existing client. The construction path determines who closes the client.

## Resource lifetime

| Input | Observation |
| --- | --- |
| Standalone URL and TTL | The provider builds the standalone client and propagates expiry to the store. |
| Serializable cluster nodes | The provider builds an owned cluster with the supplied node and connection settings. Closing the checkpointer closes it. |
| Externally supplied cluster | The store wraps the client. Closing the checkpointer leaves that client available to its owner. |

## Serialization

Validate `dump_type` before writing. The JSON test checks the stored format marker, and an unsupported value raises a configuration error. These provider tests check wiring and ownership with controlled clients. They make no availability claim about a deployed Redis cluster.

See [Runner configuration and resource ownership](../core_runtime/S_03_runner-lifecycle.md) for how the backend reaches the process.

## Implementation and regression checks

[`RedisCheckpointer`](../../../../core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointer.java) · [`RedisCheckpointerConfig`](../../../../core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerConfig.java) · [`RedisConnectionConfig`](../../../../core/src/main/java/com/openjiuwen/extensions/checkpointer/redis/RedisConnectionConfig.java) · [`JedisClusterRedisStore`](../../../../core/src/main/java/com/openjiuwen/extensions/store/kv/JedisClusterRedisStore.java)

- [`RedisCheckpointerProviderTest`](../../../../core/src/test/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerProviderTest.java) · `providerBuildsOwnedJedisClusterFromSerializableNodes`
- [`RedisCheckpointerProviderTest`](../../../../core/src/test/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerProviderTest.java) · `closeClosesOwnedJedisClusterAndLeavesExternalClusterOpen`
- [`RedisCheckpointerProviderTest`](../../../../core/src/test/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerProviderTest.java) · `providerRejectsUnsupportedDumpType`
- [`RedisCheckpointerProviderTest`](../../../../core/src/test/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerProviderTest.java) · `providerBuildsStandaloneClientFromUrlAndPropagatesTtl`
- [`RedisCheckpointerProviderTest`](../../../../core/src/test/java/com/openjiuwen/extensions/checkpointer/redis/RedisCheckpointerProviderTest.java) · `providerPropagatesJsonDumpTypeToStorages`
